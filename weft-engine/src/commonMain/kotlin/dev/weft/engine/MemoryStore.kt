package dev.weft.engine

import dev.weft.core.protocol.EntitySnapshot
import dev.weft.core.CrdtTable
import dev.weft.core.DeletePolicy
import dev.weft.core.EntityKey
import dev.weft.core.EntityState
import dev.weft.core.Hlc
import dev.weft.core.HlcClock
import dev.weft.core.MergeDecision
import dev.weft.core.NodeId
import dev.weft.core.Op
import dev.weft.core.Ops
import dev.weft.core.Value
import dev.weft.core.WallClock
import dev.weft.core.codec.WeftCodec
import dev.weft.core.codec.WeftFormatException
import dev.weft.core.codec.WireFormat
import dev.weft.core.protocol.RejectedOp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Where a [MemoryStore] keeps a copy of itself so it survives a restart: a file, browser storage,
 * or nothing. The store writes its whole state after every change, so this suits small and
 * medium data sets; use the Room store for large ones.
 */
public interface SnapshotPersistence {
    /** Returns the bytes given to the last successful [save], or null if there is none. */
    public suspend fun load(): ByteArray?

    /** Durably replaces the stored bytes. Must either fully succeed or leave the old bytes intact. */
    public suspend fun save(bytes: ByteArray)
}

/**
 * A [SyncStore] that keeps everything in memory, with a small document-style API for reading and
 * writing: collections of entities, each with last-writer-wins fields, counters and sets.
 *
 * It runs on every Kotlin target, which makes it the store for browsers, for tests, and for apps
 * that do not use Room. Give it a [SnapshotPersistence] to keep data across restarts.
 *
 * Local writes are optimistic. The store keeps the state the server has confirmed apart from the
 * local ops still waiting for an answer, and shows the two merged. When the server acknowledges
 * an op it joins the confirmed state; if the server refuses one, it drops out and the affected
 * entity falls back to what every other replica sees, so a refused write cannot cause divergence.
 *
 * @param node the id to use for a brand-new replica. Ignored when [persistence] already holds a
 *   saved replica, whose id is kept.
 * @param wallClock physical time source for timestamps.
 * @param persistence where to save state, or null to keep it in memory only.
 * @param deletePolicy how deletes and edits of the same entity are reconciled, per collection.
 * @param maxDriftMillis see [HlcClock.maxDriftMillis].
 * @param logCapacity how many recent ops [recentOps] remembers.
 */
public class MemoryStore(
    node: NodeId = NodeId.random(),
    private val wallClock: WallClock = WallClock.System,
    private val persistence: SnapshotPersistence? = null,
    private val deletePolicy: (collection: String) -> DeletePolicy = { DeletePolicy.DeleteWins },
    private val maxDriftMillis: Long = HlcClock.DEFAULT_MAX_DRIFT_MILLIS,
    private val logCapacity: Int = 500,
) : SyncStore, OpLogInspector {

    private val mutex = Mutex()
    private var loaded = false
    private var nodeId = node
    private var clock = HlcClock(node, wallClock, maxDriftMillis)
    /** What readers see: confirmed state merged with pending local ops. */
    private var table = CrdtTable()

    /** State built only from ops the server has stored. */
    private var confirmed = CrdtTable()
    private var pendingOps = LinkedHashMap<Hlc, Op>()

    /** The newest pending op, which a following op may be combined with. */
    private var lastPending: Op? = null

    /** The newest op ever handed out for upload. Ops up to here may be on the wire and must not change. */
    private var sentThrough: Hlc? = null
    private var rejectedOps = ArrayList<RejectedOp>()
    private var serverCursor = 0L

    private val log = ArrayDeque<OpLogEntry>()
    private val version = MutableStateFlow(0L)
    private val pendingCountState = MutableStateFlow(0)
    private val rejectedCountState = MutableStateFlow(0)
    private val recentOpsState = MutableStateFlow<List<OpLogEntry>>(emptyList())
    private val pendingEntitiesState = MutableStateFlow<Set<EntityKey>>(emptySet())

    override val pendingCount: Flow<Int> = pendingCountState.asStateFlow()
    override val rejectedCount: Flow<Int> = rejectedCountState.asStateFlow()
    override val recentOps: Flow<List<OpLogEntry>> = recentOpsState.asStateFlow()
    override val pendingEntities: Flow<Set<EntityKey>> = pendingEntitiesState.asStateFlow()

    // --- Document API -----------------------------------------------------------------------

    /**
     * Runs [block] as one atomic local transaction and returns the ops it produced.
     * Nothing is applied if [block] throws. The writes are visible to readers immediately and
     * are queued for upload.
     */
    public suspend fun write(block: WriteScope.() -> Unit): List<Op> = locked {
        val scope = Transaction()
        scope.block()
        if (scope.ops.isEmpty()) return@locked emptyList()
        for (op in scope.ops) {
            val result = table.apply(op)
            // A keystroke that continues the previous one joins it, unless that one may be in flight.
            val tail = lastPending?.takeIf { pendingOps.containsKey(it.id) && sentThrough.let { sent -> sent == null || it.id > sent } }
            val queued = tail?.let { Ops.squash(it, op) }?.also { combined ->
                pendingOps.remove(tail.id)
                log.removeAll { it.source == OpSource.Local && it.op.id == tail.id }
                pendingOps[combined.id] = combined
            } ?: op.also { pendingOps[op.id] = op }
            lastPending = queued
            record(OpLogEntry(queued, OpSource.Local, OpStatus.Pending, result.decision, result.winner))
        }
        commit()
        scope.ops.toList()
    }

    /** The entity at [key], or null if it does not exist or is deleted. */
    public suspend fun get(key: EntityKey): Entity? = locked {
        table[key]?.takeUnless { it.isDeleted(deletePolicy(key.collection)) }?.let { Entity(key, it) }
    }

    /** The visible entities of [collection], sorted by id. */
    public suspend fun list(collection: String): List<Entity> = locked { visible(collection) }

    /** Emits the visible entities of [collection] now and after every change to them. */
    public fun observe(collection: String): Flow<List<Entity>> = version.map { list(collection) }.distinctUntilChanged()

    /** The full CRDT state of every entity, deleted ones included. Equal on converged replicas. */
    public suspend fun snapshot(): Map<EntityKey, EntityState> = locked { table.snapshot() }

    /** The ops the server refused, with the reason for each. */
    public suspend fun rejected(): List<RejectedOp> = locked { rejectedOps.toList() }

    // --- SyncStore --------------------------------------------------------------------------

    override suspend fun node(): NodeId = locked { nodeId }

    override suspend fun cursor(): Long = locked { serverCursor }

    override suspend fun pending(limit: Int): List<Op> = locked {
        pendingOps.values.take(limit).also { batch ->
            val newest = batch.lastOrNull()?.id
            if (newest != null && sentThrough.let { it == null || newest > it }) sentThrough = newest
        }
    }

    override suspend fun acknowledge(acked: Collection<Hlc>, rejected: Collection<RejectedOp>): Unit = locked {
        var changed = false
        for (id in acked) {
            val op = pendingOps.remove(id) ?: continue
            confirmed.apply(op)
            changed = true
            relabel(id, OpStatus.Synced)
        }
        val reverted = HashSet<EntityKey>()
        for (refusal in rejected) {
            val op = pendingOps.remove(refusal.id) ?: continue
            rejectedOps += refusal
            reverted += op.key
            changed = true
            relabel(refusal.id, OpStatus.Rejected)
        }
        // Rebuild each entity that lost an op: confirmed state plus whatever is still pending.
        for (key in reverted) {
            var state = confirmed[key] ?: EntityState.Empty
            for (op in pendingOps.values) if (op.key == key) state = state.apply(op)
            table.replace(key, state)
        }
        if (changed) commit()
    }

    override suspend fun applyRemote(ops: List<Op>, cursor: Long): Unit = locked {
        if (ops.isEmpty() && cursor <= serverCursor) return@locked
        for (op in ops) {
            // The server has already vetted the timestamp. Merge regardless, but never let a
            // far-future timestamp drag this replica's own clock forward.
            if (clock.accepts(op.id)) clock.observe(op.id)
            confirmed.apply(op)
            val result = table.apply(op)
            if (result.decision != MergeDecision.NoChange || op.id !in pendingOps) {
                record(OpLogEntry(op, OpSource.Remote, OpStatus.Received, result.decision, result.winner))
            }
        }
        if (cursor > serverCursor) serverCursor = cursor
        commit()
    }

    override suspend fun applySnapshot(entities: List<EntitySnapshot>): Unit = locked {
        if (entities.isEmpty()) return@locked
        for ((key, state) in entities) {
            for (stamp in listOfNotNull(state.updatedAt, state.deletion?.stamp)) if (clock.accepts(stamp)) clock.observe(stamp)
            confirmed.merge(key, state)
            table.merge(key, state)
        }
        commit()
    }

    // --- Internals --------------------------------------------------------------------------

    private suspend inline fun <R> locked(block: () -> R): R = mutex.withLock {
        if (!loaded) load()
        block()
    }

    private suspend fun load() {
        val bytes = persistence?.load()
        if (bytes != null) {
            val saved = try {
                WeftCodec.decode(Snapshot.serializer(), bytes, WireFormat.Cbor)
            } catch (e: WeftFormatException) {
                throw IllegalStateException("Saved Weft store is unreadable: ${e.message}", e)
            }
            check(saved.version == SNAPSHOT_VERSION) { "Saved Weft store has version ${saved.version}; this library reads $SNAPSHOT_VERSION" }
            nodeId = saved.node
            clock = HlcClock(saved.node, wallClock, maxDriftMillis, initial = saved.lastHlc)
            confirmed = CrdtTable(saved.entities.associate { it.key to it.state })
            pendingOps = saved.pending.associateByTo(LinkedHashMap()) { it.id }
            // Anything pending before a restart may already have been sent.
            sentThrough = saved.pending.maxOfOrNull { it.id }
            table = CrdtTable(confirmed.snapshot()).apply { applyAll(saved.pending) }
            rejectedOps = ArrayList(saved.rejected)
            serverCursor = saved.cursor
            log.clear()
            for (op in saved.pending) log.addLast(OpLogEntry(op, OpSource.Local, OpStatus.Pending, MergeDecision.Applied))
        }
        loaded = true
        publish()
    }

    /** Persists, then announces the change. If saving fails, memory is rolled back to the last save. */
    private suspend fun commit() {
        if (persistence != null) {
            val snapshot = Snapshot(
                version = SNAPSHOT_VERSION,
                node = nodeId,
                cursor = serverCursor,
                lastHlc = clock.last.takeIf { it.wallMillis > 0 },
                entities = confirmed.snapshot().map { EntityRecord(it.key, it.value) },
                pending = pendingOps.values.toList(),
                rejected = rejectedOps,
            )
            try {
                persistence.save(WeftCodec.encode(Snapshot.serializer(), snapshot, WireFormat.Cbor))
            } catch (e: Throwable) {
                loaded = false
                table = CrdtTable()
                confirmed = CrdtTable()
                pendingOps = LinkedHashMap()
                rejectedOps = ArrayList()
                serverCursor = 0L
                throw e
            }
        }
        publish()
    }

    private fun publish() {
        pendingCountState.value = pendingOps.size
        rejectedCountState.value = rejectedOps.size
        pendingEntitiesState.value = pendingOps.values.mapTo(HashSet()) { it.key }
        recentOpsState.value = log.toList()
        version.value++
    }

    private fun record(entry: OpLogEntry) {
        log.addLast(entry)
        while (log.size > logCapacity) log.removeFirst()
    }

    private fun relabel(id: Hlc, status: OpStatus) {
        val index = log.indexOfLast { it.op.id == id && it.source == OpSource.Local }
        if (index >= 0) log[index] = log[index].copy(status = status)
    }

    private fun visible(collection: String): List<Entity> =
        table.visible(collection, deletePolicy(collection)).map { (key, state) -> Entity(key, state) }

    private inner class Transaction : WriteScope {
        val ops = ArrayList<Op>()
        private val staged = HashMap<EntityKey, EntityState>()

        private fun current(key: EntityKey): EntityState? = staged[key] ?: table[key]

        private fun emit(op: Op) {
            staged[op.key] = (current(op.key) ?: EntityState.Empty).apply(op)
            ops += op
        }

        override fun set(key: EntityKey, field: String, value: Value) = emit(Ops.assign(clock.now(), key, field, value))

        override fun delete(key: EntityKey) = emit(Ops.delete(clock.now(), key))

        override fun restore(key: EntityKey) = emit(Ops.restore(clock.now(), key))

        override fun increment(key: EntityKey, field: String, delta: Long) {
            if (delta != 0L) emit(Ops.increment(clock.now(), key, field, delta, current(key)))
        }

        override fun add(key: EntityKey, field: String, element: Value) = emit(Ops.add(clock.now(), key, field, element))

        override fun remove(key: EntityKey, field: String, element: Value) {
            val state = current(key) ?: return
            if (state.sets[field]?.contains(element) != true) return
            Ops.remove(clock.now(), key, field, element, state)?.let(::emit)
        }

        override fun setKeepingConflicts(key: EntityKey, field: String, value: Value) =
            emit(Ops.assignKeepingConflicts(clock.now(), key, field, value, current(key)))

        override fun editText(key: EntityKey, field: String, newText: String) {
            Ops.editText(key, field, newText, current(key)) { clock.now() }.forEach(::emit)
        }

        override fun insertText(key: EntityKey, field: String, index: Int, text: String) {
            if (text.isNotEmpty()) emit(Ops.insertText(clock.now(), key, field, index, text, current(key)))
        }

        override fun deleteText(key: EntityKey, field: String, index: Int, count: Int) {
            Ops.deleteText(clock.now(), key, field, index, count, current(key))?.let(::emit)
        }

        override fun read(key: EntityKey): Entity? = current(key)?.let { Entity(key, it) }
    }

    @Serializable
    private class EntityRecord(
        @SerialName("k") val key: EntityKey,
        @SerialName("s") val state: EntityState,
    )

    @Serializable
    private class Snapshot(
        @SerialName("v") val version: Int,
        @SerialName("n") val node: NodeId,
        @SerialName("c") val cursor: Long,
        @SerialName("h") val lastHlc: Hlc? = null,
        @SerialName("e") val entities: List<EntityRecord> = emptyList(),
        @SerialName("p") val pending: List<Op> = emptyList(),
        @SerialName("r") val rejected: List<RejectedOp> = emptyList(),
    )

    private companion object {
        const val SNAPSHOT_VERSION = 1
    }
}
