package dev.weft.testing

import dev.weft.core.CrdtTable
import dev.weft.core.EntityKey
import dev.weft.core.EntityState
import dev.weft.core.Hlc
import dev.weft.core.HlcClock
import dev.weft.core.NodeId
import dev.weft.core.Op
import dev.weft.core.WallClock
import dev.weft.core.protocol.LiveFrame
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushRequest
import dev.weft.core.protocol.PushResponse
import dev.weft.core.protocol.RejectReason
import dev.weft.core.protocol.RejectedOp
import dev.weft.core.protocol.SequencedOp
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * An in-memory sync server with the same observable behaviour as the reference server in
 * `weft-server`: an append-only, sequence-numbered op log, idempotent push, cursor-paged pull,
 * rejection of far-future timestamps, and a live feed.
 */
public class FakeServer(
    private val wallClock: WallClock = WallClock.System,
    private val maxDriftMillis: Long = HlcClock.DEFAULT_MAX_DRIFT_MILLIS,
) {
    private val mutex = Mutex()
    private val log = ArrayList<SequencedOp>()
    private val known = HashSet<Hlc>()
    private val head = MutableStateFlow(0L)

    /** Number of push requests received, including duplicates and retries. */
    public var pushRequests: Int = 0
        private set

    /** Number of pull requests received. */
    public var pullRequests: Int = 0
        private set

    /** The latest sequence number. */
    public val seq: Long get() = head.value

    /** Handles a push exactly as the real server does. */
    public suspend fun push(request: PushRequest): PushResponse = mutex.withLock {
        pushRequests++
        var accepted = 0
        var duplicates = 0
        val rejected = ArrayList<RejectedOp>()
        val now = wallClock.nowMillis()
        for (op in request.ops) {
            when {
                op.id in known -> duplicates++
                op.id.wallMillis - now > maxDriftMillis ->
                    rejected += RejectedOp(op.id, RejectReason.ClockDrift, "Timestamp is ${op.id.wallMillis - now} ms ahead of the server")
                else -> {
                    known += op.id
                    log += SequencedOp(log.size + 1L, op)
                    accepted++
                }
            }
        }
        head.value = log.size.toLong()
        PushResponse(accepted, duplicates, rejected, log.size.toLong())
    }

    /** Handles a pull exactly as the real server does. */
    public suspend fun pull(cursor: Long, limit: Int, exclude: NodeId?): PullResponse = mutex.withLock {
        pullRequests++
        page(cursor, limit, exclude)
    }

    /** A feed of ops after [cursor] that were not written by [node], including any backlog. */
    public fun live(node: NodeId, cursor: Long): Flow<LiveFrame.Ops> = flow {
        var position = cursor
        head.collect { latest ->
            while (position < latest) {
                val page = mutex.withLock { page(position, LIVE_PAGE, node) }
                position = page.nextCursor
                if (page.ops.isNotEmpty()) emit(LiveFrame.Ops(page.ops, page.nextCursor))
            }
        }
    }

    /** Every op the server has stored, in log order. */
    public suspend fun ops(): List<Op> = mutex.withLock { log.map { it.op } }

    /** The state every replica must reach once it has synced everything. */
    public suspend fun snapshot(): Map<EntityKey, EntityState> = mutex.withLock {
        CrdtTable().apply { applyAll(log.map { it.op }) }.snapshot()
    }

    private fun page(cursor: Long, limit: Int, exclude: NodeId?): PullResponse {
        val start = cursor.coerceIn(0L, log.size.toLong()).toInt()
        val end = minOf(log.size, start + limit.coerceAtLeast(1))
        val ops = log.subList(start, end).filter { it.op.origin != exclude }
        return PullResponse(ops, end.toLong(), hasMore = end < log.size)
    }

    private companion object {
        const val LIVE_PAGE = 500
    }
}
