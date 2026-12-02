package dev.weft.engine

import dev.weft.core.EntityKey
import dev.weft.core.protocol.SnapshotResponse
import dev.weft.core.NodeId
import dev.weft.core.protocol.LiveFrame
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushRequest
import dev.weft.core.protocol.PushResponse
import kotlinx.coroutines.flow.Flow

/**
 * How a [SyncEngine] reaches the server. Implement it to sync over anything: the Ktor transport
 * in `weft-transport-ktor`, an in-process fake in tests, Bluetooth, a message queue.
 *
 * Implementations report failures by throwing [TransportException]. The engine retries
 * retryable failures with backoff and stops on the others.
 */
public interface Transport {
    /** Uploads a batch of ops. Must be safe to repeat with the same ops. */
    public suspend fun push(request: PushRequest): PushResponse

    /**
     * Downloads up to [limit] ops after [cursor].
     * @param exclude a replica whose own ops should be left out (the caller already has them).
     */
    public suspend fun pull(cursor: Long, limit: Int, exclude: NodeId?): PullResponse

    /**
     * A stream of ops written by other replicas after [cursor], delivered as they happen, or
     * null if this transport has no live channel and the engine should poll instead.
     *
     * The flow ends or throws [TransportException] when the connection drops; the engine then
     * falls back to pull and reconnects.
     */
    public fun live(node: NodeId, cursor: Long): Flow<LiveFrame.Ops>? = null

    /**
     * Downloads up to [limit] entities of the server's merged state, in key order, starting
     * after the key [after] (null for the first page). Returns null if this transport or its
     * server has no snapshots; the engine then replays the log from the start instead.
     */
    public suspend fun snapshot(after: EntityKey?, limit: Int): SnapshotResponse? = null
}

/**
 * A failed exchange with the server.
 *
 * @property retryable true for failures that may go away on their own (no network, timeout,
 *   5xx). False for failures that need intervention (bad token, incompatible protocol).
 */
public class TransportException(
    message: String,
    public val retryable: Boolean = true,
    cause: Throwable? = null,
    /** The HTTP status the server answered with, if it answered at all. */
    public val status: Int? = null,
) : Exception(message, cause)
