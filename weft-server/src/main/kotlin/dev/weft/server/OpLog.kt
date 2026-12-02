package dev.weft.server

import dev.weft.core.EntityKey
import dev.weft.core.EntityState
import dev.weft.core.NodeId
import dev.weft.core.protocol.EntitySnapshot
import dev.weft.core.protocol.SnapshotResponse
import dev.weft.core.Op
import dev.weft.core.codec.WeftCodec
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushResponse
import dev.weft.core.protocol.RejectReason
import dev.weft.core.protocol.RejectedOp
import dev.weft.core.protocol.SequencedOp
import java.sql.Connection
import java.sql.DriverManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * The server's durable store, in SQLite: a sequence-numbered log of ops, and the merged state of
 * every entity.
 *
 * The log is what replicas pull from to stay up to date. The state is what all those ops add up
 * to, kept current in the same transaction that appends them. Because the state already contains
 * everything old ops did, old ops can be dropped ([trim]): a replica that needs them gets the
 * state instead ([snapshot]). That keeps both the database and a new replica's first sync
 * proportional to the amount of data, not to its history.
 *
 * Every accepted op gets the next sequence number. `id` is unique, which is what makes a push
 * idempotent: sending an op again is a no-op that is reported as a duplicate. SQLite allows one
 * writer, so appends are serialized, and sequence order is commit order.
 *
 * @param path a database file path, or `:memory:` for a log that lives as long as this object.
 */
public class OpLog(path: String) : AutoCloseable {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite:$path")
    private val lock = Any()
    private val headState: MutableStateFlow<Long>
    private var floorSeq: Long
    private var headSeq: Long
    init {
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA journal_mode = WAL")
            statement.execute("PRAGMA synchronous = NORMAL")
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS ops (
                    seq INTEGER PRIMARY KEY AUTOINCREMENT,
                    id TEXT NOT NULL UNIQUE,
                    node TEXT NOT NULL,
                    collection TEXT NOT NULL,
                    entity TEXT NOT NULL,
                    op BLOB NOT NULL,
                    received_at INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            statement.execute("CREATE INDEX IF NOT EXISTS ops_collection ON ops (collection, seq)")
            statement.execute(
                """
                CREATE TABLE IF NOT EXISTS state (
                    collection TEXT NOT NULL,
                    entity TEXT NOT NULL,
                    state BLOB NOT NULL,
                    PRIMARY KEY (collection, entity)
                ) WITHOUT ROWID
                """.trimIndent(),
            )
            statement.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value INTEGER NOT NULL) WITHOUT ROWID")
        }
        floorSeq = readMeta(META_FLOOR)
        headSeq = maxOf(readMeta(META_HEAD), queryLong("SELECT COALESCE(MAX(seq), 0) FROM ops"))
        rebuildStateIfMissing()
        headState = MutableStateFlow(headSeq)
    }

    /** The latest sequence number; changes whenever ops are appended. */
    public val head: StateFlow<Long> = headState.asStateFlow()

    /** The sequence number up to which ops have been dropped from the log. Zero if none have. */
    public val floor: Long get() = synchronized(lock) { floorSeq }
    /**
     * Stores the ops of one push in a single transaction.
     *
     * @param nowMillis the server's wall clock, used to refuse timestamps too far in the future.
     * @param maxDriftMillis how far ahead of [nowMillis] an op's timestamp may be.
     */
    public suspend fun append(ops: List<Op>, nowMillis: Long, maxDriftMillis: Long): PushResponse = withContext(Dispatchers.IO) {
        synchronized(lock) {
            var accepted = 0
            var duplicates = 0
            val rejected = ArrayList<RejectedOp>()
            connection.autoCommit = false
            try {
                val touched = LinkedHashMap<EntityKey, EntityState>()
                val exists = connection.prepareStatement("SELECT 1 FROM ops WHERE id = ?")
                val insert = connection.prepareStatement(
                    "INSERT INTO ops (id, node, collection, entity, op, received_at) VALUES (?, ?, ?, ?, ?, ?)",
                )
                exists.use { insert.use {
                    for (op in ops) {
                        val problem = validate(op)
                        when {
                            problem != null -> rejected += RejectedOp(op.id, RejectReason.Invalid, problem)
                            op.id.wallMillis - nowMillis > maxDriftMillis -> rejected += RejectedOp(
                                op.id, RejectReason.ClockDrift,
                                "Timestamp is ${op.id.wallMillis - nowMillis} ms ahead of the server; the limit is $maxDriftMillis ms",
                            )
                            // Checked first, rather than INSERT OR IGNORE, so duplicates do not use up sequence numbers.
                            isStored(exists, op.id.toString()) -> duplicates++
                            else -> {
                                insert.setString(1, op.id.toString())
                                insert.setString(2, op.origin.value)
                                insert.setString(3, op.collection)
                                insert.setString(4, op.entity)
                                insert.setBytes(5, WeftCodec.encodeOp(op))
                                insert.setLong(6, nowMillis)
                                insert.executeUpdate()
                                touched[op.key] = (touched[op.key] ?: loadState(op.key) ?: EntityState.Empty).apply(op)
                                accepted++
                            }
                        }
                    }
                } }
                saveStates(touched)
                if (accepted > 0) writeMeta(META_HEAD, headSeq + accepted)
                connection.commit()
            } catch (e: Throwable) {
                connection.rollback()
                throw e
            } finally {
                connection.autoCommit = true
            }
            headSeq += accepted
            headState.value = headSeq
            PushResponse(accepted, duplicates, rejected, headSeq)
        }
    }

    /**
     * Reads up to [limit] ops after [cursor], in log order.
     *
     * @param exclude leave out ops written by this replica.
     * @param collection only return ops of this collection.
     */
    public suspend fun read(cursor: Long, limit: Int, exclude: NodeId? = null, collection: String? = null): PullResponse =
        withContext(Dispatchers.IO) {
            synchronized(lock) {
                val head = headSeq
                if (cursor < floorSeq) return@synchronized PullResponse(emptyList(), cursor, hasMore = false, snapshotRequired = true)
                val sql = buildString {
                    append("SELECT seq, op FROM ops WHERE seq > ?")
                    if (exclude != null) append(" AND node <> ?")
                    if (collection != null) append(" AND collection = ?")
                    append(" ORDER BY seq LIMIT ?")
                }
                val ops = ArrayList<SequencedOp>()
                connection.prepareStatement(sql).use { query ->
                    var index = 1
                    query.setLong(index++, cursor.coerceAtLeast(0))
                    if (exclude != null) query.setString(index++, exclude.value)
                    if (collection != null) query.setString(index++, collection)
                    query.setInt(index, limit)
                    query.executeQuery().use { rows ->
                        while (rows.next()) ops += SequencedOp(rows.getLong(1), WeftCodec.decodeOp(rows.getBytes(2)))
                    }
                }
                // A full page may have more behind it. A short page means everything up to the head
                // was scanned, so the cursor can jump there even past rows the filters skipped.
                val full = ops.size == limit
                val next = if (full) ops.last().seq else maxOf(head, cursor)
                PullResponse(ops, next, hasMore = full && next < head)
            }
        }

    /**
     * Reads up to [limit] entities of the merged state, in key order, after the key [after].
     * See [SnapshotResponse] for how a client pages through it consistently.
     */
    public suspend fun snapshot(after: EntityKey?, limit: Int): SnapshotResponse = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val entities = ArrayList<EntitySnapshot>()
            val sql = "SELECT collection, entity, state FROM state" +
                (if (after != null) " WHERE (collection, entity) > (?, ?)" else "") + " ORDER BY collection, entity LIMIT ?"
            connection.prepareStatement(sql).use { query ->
                var index = 1
                if (after != null) {
                    query.setString(index++, after.collection)
                    query.setString(index++, after.entity)
                }
                // One extra row tells whether there is another page.
                query.setInt(index, limit + 1)
                query.executeQuery().use { rows ->
                    while (rows.next()) entities += EntitySnapshot(EntityKey(rows.getString(1), rows.getString(2)), WeftCodec.decodeState(rows.getBytes(3)))
                }
            }
            val more = entities.size > limit
            val page = if (more) entities.subList(0, limit).toList() else entities
            SnapshotResponse(page, headSeq, next = if (more) page.last().key else null)
        }
    }

    /**
     * Drops every op up to and including sequence number [through] from the log. The merged
     * state keeps what they did. Replicas whose cursor is older are told to fetch a snapshot.
     *
     * A dropped op is no longer recognised as a duplicate if a replica pushes it again; it is
     * then stored and merged a second time, which changes nothing because merging is idempotent.
     *
     * @return the number of ops dropped.
     */
    public suspend fun trim(through: Long): Int = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val target = minOf(through, headSeq)
            if (target <= floorSeq) return@synchronized 0
            connection.autoCommit = false
            try {
                val dropped = connection.prepareStatement("DELETE FROM ops WHERE seq <= ?").use { it.setLong(1, target); it.executeUpdate() }
                writeMeta(META_FLOOR, target)
                writeMeta(META_HEAD, headSeq)
                connection.commit()
                floorSeq = target
                dropped
            } catch (e: Throwable) {
                connection.rollback()
                throw e
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /** Drops the ops received before [cutoffMillis] (server wall clock). Returns how many. */
    public suspend fun trimOlderThan(cutoffMillis: Long): Int {
        val through = withContext(Dispatchers.IO) {
            synchronized(lock) {
                connection.prepareStatement("SELECT COALESCE(MAX(seq), 0) FROM ops WHERE received_at < ?").use { query ->
                    query.setLong(1, cutoffMillis)
                    query.executeQuery().use { rows -> rows.next(); rows.getLong(1) }
                }
            }
        }
        return if (through > 0) trim(through) else 0
    }

    /** Number of entities in the merged state, deleted ones included. */
    public fun entityCount(): Long = synchronized(lock) { queryLong("SELECT COUNT(*) FROM state") }

    /** Number of ops stored. */
    public fun size(): Long = synchronized(lock) { queryLong("SELECT COUNT(*) FROM ops") }

    override fun close() {
        synchronized(lock) { connection.close() }
    }

    private fun isStored(statement: java.sql.PreparedStatement, id: String): Boolean {
        statement.setString(1, id)
        return statement.executeQuery().use { it.next() }
    }

    private fun queryLong(sql: String): Long =
        connection.createStatement().use { it.executeQuery(sql).use { rows -> rows.next(); rows.getLong(1) } }

    private fun readMeta(key: String): Long = connection.prepareStatement("SELECT value FROM meta WHERE key = ?").use { query ->
        query.setString(1, key)
        query.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else 0L }
    }

    private fun writeMeta(key: String, value: Long) {
        connection.prepareStatement("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)").use { statement ->
            statement.setString(1, key)
            statement.setLong(2, value)
            statement.executeUpdate()
        }
    }

    private fun loadState(key: EntityKey): EntityState? =
        connection.prepareStatement("SELECT state FROM state WHERE collection = ? AND entity = ?").use { query ->
            query.setString(1, key.collection)
            query.setString(2, key.entity)
            query.executeQuery().use { rows -> if (rows.next()) WeftCodec.decodeState(rows.getBytes(1)) else null }
        }

    private fun saveStates(states: Map<EntityKey, EntityState>) {
        if (states.isEmpty()) return
        connection.prepareStatement("INSERT OR REPLACE INTO state (collection, entity, state) VALUES (?, ?, ?)").use { statement ->
            for ((key, state) in states) {
                statement.setString(1, key.collection)
                statement.setString(2, key.entity)
                statement.setBytes(3, WeftCodec.encodeState(state))
                statement.addBatch()
            }
            statement.executeBatch()
        }
    }

    /** A database written before the server kept state has a log and no state: replay the log once. */
    private fun rebuildStateIfMissing() {
        if (floorSeq != 0L || queryLong("SELECT COUNT(*) FROM state") != 0L || queryLong("SELECT COUNT(*) FROM ops") == 0L) return
        connection.autoCommit = false
        try {
            var after = 0L
            while (true) {
                val batch = LinkedHashMap<EntityKey, EntityState>()
                var read = 0
                connection.prepareStatement("SELECT seq, op FROM ops WHERE seq > ? ORDER BY seq LIMIT 5000").use { query ->
                    query.setLong(1, after)
                    query.executeQuery().use { rows ->
                        while (rows.next()) {
                            after = rows.getLong(1)
                            val op = WeftCodec.decodeOp(rows.getBytes(2))
                            batch[op.key] = (batch[op.key] ?: loadState(op.key) ?: EntityState.Empty).apply(op)
                            read++
                        }
                    }
                }
                saveStates(batch)
                if (read < 5000) break
            }
            writeMeta(META_HEAD, headSeq)
            connection.commit()
        } catch (e: Throwable) {
            connection.rollback()
            throw e
        } finally {
            connection.autoCommit = true
        }
    }
    private fun validate(op: Op): String? = when {
        op.collection.isEmpty() || op.collection.length > MAX_NAME -> "collection must be 1..$MAX_NAME characters"
        op.entity.isEmpty() || op.entity.length > MAX_NAME -> "entity id must be 1..$MAX_NAME characters"
        else -> null
    }

    private companion object {
        const val MAX_NAME = 256
        const val META_FLOOR = "floor"
        const val META_HEAD = "head"
    }
}
