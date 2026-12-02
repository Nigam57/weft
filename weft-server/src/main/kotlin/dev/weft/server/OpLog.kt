package dev.weft.server

import dev.weft.core.NodeId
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
 * The server's durable, append-only log of ops, stored in SQLite.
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
        }
        headState = MutableStateFlow(readHead())
    }

    /** The latest sequence number; changes whenever ops are appended. */
    public val head: StateFlow<Long> = headState.asStateFlow()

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
                                accepted++
                            }
                        }
                    }
                } }
                connection.commit()
            } catch (e: Throwable) {
                connection.rollback()
                throw e
            } finally {
                connection.autoCommit = true
            }
            val head = readHead()
            headState.value = head
            PushResponse(accepted, duplicates, rejected, head)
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
                val head = readHead()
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

    /** Number of ops stored. */
    public fun size(): Long = synchronized(lock) {
        connection.createStatement().use { it.executeQuery("SELECT COUNT(*) FROM ops").use { rows -> rows.next(); rows.getLong(1) } }
    }

    override fun close() {
        synchronized(lock) { connection.close() }
    }

    private fun isStored(statement: java.sql.PreparedStatement, id: String): Boolean {
        statement.setString(1, id)
        return statement.executeQuery().use { it.next() }
    }

    private fun readHead(): Long =
        connection.createStatement().use { it.executeQuery("SELECT COALESCE(MAX(seq), 0) FROM ops").use { rows -> rows.next(); rows.getLong(1) } }

    private fun validate(op: Op): String? = when {
        op.collection.isEmpty() || op.collection.length > MAX_NAME -> "collection must be 1..$MAX_NAME characters"
        op.entity.isEmpty() || op.entity.length > MAX_NAME -> "entity id must be 1..$MAX_NAME characters"
        else -> null
    }

    private companion object {
        const val MAX_NAME = 256
    }
}
