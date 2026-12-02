package dev.weft.testing

import dev.weft.core.EntityKey
import dev.weft.core.protocol.SnapshotResponse
import dev.weft.core.NodeId
import dev.weft.core.protocol.LiveFrame
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushRequest
import dev.weft.core.protocol.PushResponse
import dev.weft.engine.Transport
import dev.weft.engine.TransportException
import kotlin.random.Random
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The simulated network between one replica and the [FakeServer]. Every fault is driven by
 * [random], so a failing run can be replayed from its seed.
 *
 * @property dropRate probability that a request is lost before it reaches the server.
 * @property lostReplyRate probability that the server handles a request but the reply is lost.
 *   This is the nastiest real-world failure: the client must retry something that already
 *   happened, which is only safe because the protocol is idempotent.
 * @property duplicateRate probability that a push is delivered to the server twice.
 * @property latencyMillis delay added to every request.
 */
public class NetworkLink(
    private val random: Random = Random(0),
    public var dropRate: Double = 0.0,
    public var lostReplyRate: Double = 0.0,
    public var duplicateRate: Double = 0.0,
    public var latencyMillis: Long = 0L,
) {
    private val partitionedState = MutableStateFlow(false)

    /** True while the replica is cut off from the server. */
    public var partitioned: Boolean
        get() = partitionedState.value
        set(value) { partitionedState.value = value }

    /** Requests that reached the server. */
    public var delivered: Int = 0
        private set

    /** Requests that failed, for any reason. */
    public var failed: Int = 0
        private set

    internal suspend fun awaitPartition() {
        partitionedState.first { it }
    }

    internal suspend fun <R> exchange(isPush: Boolean, call: suspend () -> R): R {
        if (latencyMillis > 0) delay(latencyMillis)
        if (partitioned) fail("Network partitioned")
        if (random.nextDouble() < dropRate) fail("Request dropped")
        val result = call()
        delivered++
        if (isPush && random.nextDouble() < duplicateRate) call()
        if (partitioned) fail("Network partitioned before the reply arrived")
        if (random.nextDouble() < lostReplyRate) fail("Reply lost")
        return result
    }

    private fun fail(reason: String): Nothing {
        failed++
        throw TransportException(reason, retryable = true)
    }
}

/**
 * A [Transport] that talks to a [FakeServer] through a [NetworkLink].
 *
 * @param liveEnabled false makes [live] return null, so the engine falls back to polling.
 */
public class FakeTransport(
    private val server: FakeServer,
    public val link: NetworkLink = NetworkLink(),
    private val liveEnabled: Boolean = true,
    /** False imitates a server without snapshots: [snapshot] returns null. */
    public var snapshotsEnabled: Boolean = true,
) : Transport {

    override suspend fun push(request: PushRequest): PushResponse = link.exchange(isPush = true) { server.push(request) }

    override suspend fun pull(cursor: Long, limit: Int, exclude: NodeId?): PullResponse =
        link.exchange(isPush = false) { server.pull(cursor, limit, exclude) }

    override suspend fun snapshot(after: EntityKey?, limit: Int): SnapshotResponse? =
        if (snapshotsEnabled) link.exchange(isPush = false) { server.snapshotPage(after, limit) } else null

    override fun live(node: NodeId, cursor: Long): Flow<LiveFrame.Ops>? {
        if (!liveEnabled) return null
        return channelFlow {
            if (link.partitioned) throw TransportException("Network partitioned")
            launch {
                link.awaitPartition()
                close(TransportException("Network partitioned"))
            }
            server.live(node, cursor).collect { send(it) }
        }
    }
}
