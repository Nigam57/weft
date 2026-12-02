package dev.weft.engine

import dev.weft.core.protocol.EntitySnapshot
import dev.weft.core.EntityKey
import dev.weft.core.Hlc
import dev.weft.core.MergeDecision
import dev.weft.core.NodeId
import dev.weft.core.Op
import dev.weft.core.protocol.RejectedOp
import kotlinx.coroutines.flow.Flow

/**
 * The durable state a [SyncEngine] works against: the queue of local ops that still have to be
 * uploaded, the cursor into the server's log, and the merged data itself.
 *
 * Every method must be atomic and must survive a crash at any point: the engine relies on
 * "applied and cursor advanced" and "acknowledged and dequeued" each happening completely or not
 * at all. Implementations: [MemoryStore] here, and the Room store in `weft-room`.
 */
public interface SyncStore {
    /** This replica's stable id. */
    public suspend fun node(): NodeId

    /** The server sequence number up to which remote ops have been applied. */
    public suspend fun cursor(): Long

    /**
     * Gives the store a chance to turn not-yet-recorded local changes into ops before a sync.
     * The Room store uses this to drain the rows its triggers captured.
     */
    public suspend fun prepareSync() {}

    /** Up to [limit] local ops that have not been acknowledged, oldest first. */
    public suspend fun pending(limit: Int): List<Op>

    /**
     * Records the server's answer to a push: [acked] ops leave the pending queue; [rejected] ops
     * leave it too and are kept aside, because retrying them unchanged can never succeed.
     */
    public suspend fun acknowledge(acked: Collection<Hlc>, rejected: Collection<RejectedOp>)

    /**
     * Merges ops from other replicas and moves the cursor to [cursor], in one atomic step.
     * Must be idempotent: applying the same ops again, or an older cursor, changes nothing.
     */
    public suspend fun applyRemote(ops: List<Op>, cursor: Long)

    /**
     * Merges entity states from a server snapshot, in one atomic step. The states count as
     * confirmed by the server. Must be idempotent, and must keep local ops that are still
     * pending: a snapshot is merged into what the replica has, it does not replace it.
     */
    public suspend fun applySnapshot(entities: List<EntitySnapshot>)

    /** Number of local ops waiting to be uploaded. Emits the current value first. */
    public val pendingCount: Flow<Int>

    /** Number of ops the server refused. Emits the current value first. */
    public val rejectedCount: Flow<Int>
}

/** Where an op in the log came from. */
public enum class OpSource {
    /** Written on this replica. */
    Local,

    /** Received from the server. */
    Remote,
}

/** Upload state of an op in the log. */
public enum class OpStatus {
    /** Local op not yet acknowledged by the server. */
    Pending,

    /** Local op the server has stored. */
    Synced,

    /** Local op the server refused. */
    Rejected,

    /** Op that came from another replica. */
    Received,
}

/** One line of a store's recent history, for debugging tools and the demo's inspector. */
public data class OpLogEntry(
    /** The op. */
    public val op: Op,
    /** Where it came from. */
    public val source: OpSource,
    /** Its upload state. */
    public val status: OpStatus,
    /** What merging it into the entity decided. */
    public val decision: MergeDecision,
    /** For a superseded op, the timestamp of the write that beat it. */
    public val winner: Hlc? = null,
)

/** Optional view into a store's recent activity. Stores that support debugging implement it. */
public interface OpLogInspector {
    /** The most recent ops, newest last. Bounded; older entries are dropped. */
    public val recentOps: Flow<List<OpLogEntry>>

    /** Entities that have at least one op waiting to be uploaded. */
    public val pendingEntities: Flow<Set<EntityKey>>
}
