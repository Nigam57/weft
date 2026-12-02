package dev.weft.core.protocol

import dev.weft.core.EntityKey
import dev.weft.core.EntityState
import dev.weft.core.Hlc
import dev.weft.core.NodeId
import dev.weft.core.Op
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * The Weft sync protocol, version 1.
 *
 * The server keeps an append-only log of every op it has accepted and numbers them with a
 * strictly increasing sequence. A client remembers the last sequence number it has applied (its
 * *cursor*) and asks for everything after it. Pushing is idempotent: an op the server already has
 * is acknowledged again and not stored twice.
 *
 * The server also keeps the merged state of every entity and may drop old ops from its log. A new
 * replica, or one whose cursor is older than the log, starts from a snapshot of that state.
 */
public object WeftProtocol {
    /** Current protocol version, sent in every request. */
    public const val VERSION: Int = 1

    /** Largest number of ops a client should put in one push or ask for in one pull. */
    public const val MAX_BATCH: Int = 1000

    /** Cursor of a client that has never pulled. */
    public const val START_CURSOR: Long = 0L
}

/** An op together with the position the server gave it in its log. */
@Serializable
public data class SequencedOp(
    @SerialName("s") public val seq: Long,
    @SerialName("o") public val op: Op,
)

/** Uploads a batch of local ops. */
@Serializable
public data class PushRequest(
    @SerialName("v") public val version: Int = WeftProtocol.VERSION,
    /** The pushing replica. */
    @SerialName("n") public val node: NodeId,
    @SerialName("o") public val ops: List<Op>,
)

/** Why the server refused an op. Refused ops must not be retried unchanged. */
@Serializable
public enum class RejectReason {
    /** The op's timestamp is further in the future than the server tolerates. */
    @SerialName("drift")
    ClockDrift,

    /** The op is malformed or exceeds a server limit. */
    @SerialName("invalid")
    Invalid,
}

/** An op the server refused. */
@Serializable
public data class RejectedOp(
    @SerialName("id") public val id: Hlc,
    @SerialName("r") public val reason: RejectReason,
    @SerialName("m") public val message: String = "",
)

/**
 * Result of a push. Every op in the request that is not listed in [rejected] is durably stored
 * (now or by an earlier push) and can be dropped from the client's pending queue.
 */
@Serializable
public data class PushResponse(
    /** Ops stored by this request. */
    @SerialName("a") public val accepted: Int,
    /** Ops the server already had. */
    @SerialName("d") public val duplicates: Int,
    @SerialName("r") public val rejected: List<RejectedOp> = emptyList(),
    /** The server's latest sequence number after the push. */
    @SerialName("s") public val serverSeq: Long,
)

/** A page of the server's log. */
@Serializable
public data class PullResponse(
    @SerialName("o") public val ops: List<SequencedOp>,
    /** The cursor to use for the next pull. */
    @SerialName("c") public val nextCursor: Long,
    /** True if more ops were available than fit in this page. */
    @SerialName("m") public val hasMore: Boolean,
    /**
     * True if the server no longer keeps the ops after the requested cursor. The page is empty;
     * the client must merge a snapshot (see [SnapshotResponse]) and continue from its cursor.
     */
    @SerialName("r") public val snapshotRequired: Boolean = false,
)

/** The merged state of one entity, as the server holds it. */
@Serializable
public data class EntitySnapshot(
    @SerialName("k") public val key: EntityKey,
    @SerialName("s") public val state: EntityState,
)

/**
 * A page of the server's merged state, in key order.
 *
 * A snapshot is state, not history: merging it has the same effect as applying every op the
 * server has ever accepted, however many that was. Merging is idempotent, so it is safe to merge
 * a snapshot into a replica that already has data, and to do it again after a failure.
 */
@Serializable
public data class SnapshotResponse(
    @SerialName("e") public val entities: List<EntitySnapshot>,
    /**
     * The server's sequence number when this page was read. Everything up to it is contained in
     * the snapshot. A client that reads several pages continues pulling from the cursor of the
     * *first* page: later pages can only contain more, never less.
     */
    @SerialName("c") public val cursor: Long,
    /** The key to pass as `after` for the next page, or null if this was the last page. */
    @SerialName("n") public val next: EntityKey? = null,
)

/** An error body returned with a non-2xx HTTP status. */
@Serializable
public data class ErrorResponse(
    @SerialName("code") public val code: String,
    @SerialName("message") public val message: String,
)

/** Frames exchanged on the live WebSocket connection. */
@Serializable
public sealed interface LiveFrame {

    /** First frame from the client: who it is and where its cursor stands. */
    @Serializable
    @SerialName("hello")
    public data class Hello(
        @SerialName("v") public val version: Int = WeftProtocol.VERSION,
        @SerialName("n") public val node: NodeId,
        @SerialName("c") public val cursor: Long,
    ) : LiveFrame

    /** Client to server: push a batch. The server answers with [Ack] carrying the same [batch]. */
    @Serializable
    @SerialName("push")
    public data class Push(
        @SerialName("b") public val batch: Long,
        @SerialName("o") public val ops: List<Op>,
    ) : LiveFrame

    /** Server to client: the outcome of a [Push]. */
    @Serializable
    @SerialName("ack")
    public data class Ack(
        @SerialName("b") public val batch: Long,
        @SerialName("r") public val response: PushResponse,
    ) : LiveFrame

    /** Server to client: ops from other replicas, in log order. */
    @Serializable
    @SerialName("ops")
    public data class Ops(
        @SerialName("o") public val ops: List<SequencedOp>,
        /** The cursor after applying this frame. */
        @SerialName("c") public val cursor: Long,
    ) : LiveFrame

    /** Server to client: the connection is being closed because of an error. */
    @Serializable
    @SerialName("err")
    public data class Error(
        @SerialName("code") public val code: String,
        @SerialName("message") public val message: String,
    ) : LiveFrame
}
