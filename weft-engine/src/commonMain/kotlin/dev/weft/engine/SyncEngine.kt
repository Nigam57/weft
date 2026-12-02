package dev.weft.engine

import dev.weft.core.NodeId
import dev.weft.core.WallClock
import dev.weft.core.protocol.PushRequest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps a [SyncStore] in step with a server through a [Transport].
 *
 * One round of sync ([syncOnce]) uploads every pending local op in batches and then downloads
 * and merges everything after the store's cursor. Both halves are safe to repeat: the server
 * ignores ops it already has, and the store ignores ops it has already merged. That is what lets
 * the engine simply start the round again after any failure, at any point, without bookkeeping.
 *
 * [start] runs rounds for as long as its scope lives: when local writes appear, when the
 * transport's live channel delivers remote ops, on a poll timer if there is no live channel, and
 * after failures with exponential backoff and jitter. While [Connectivity] reports offline it
 * waits without retrying.
 */
public class SyncEngine(
    private val store: SyncStore,
    private val transport: Transport,
    private val config: SyncConfig = SyncConfig(),
    private val connectivity: Connectivity = Connectivity.AlwaysOnline,
    private val wallClock: WallClock = WallClock.System,
    private val random: Random = Random.Default,
) {
    private val mutableState = MutableStateFlow(SyncState())
    private val roundMutex = Mutex()
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    /** Live sync progress. */
    public val state: StateFlow<SyncState> = mutableState.asStateFlow()

    /**
     * Runs one full round now: push everything pending, then pull to the head of the log.
     *
     * @throws TransportException if the server could not be reached or refused the exchange.
     */
    public suspend fun syncOnce(): SyncResult = roundMutex.withLock {
        store.prepareSync()
        val node = store.node()
        val (pushed, rejected) = pushAll(node)
        val pulled = pullAll(node)
        mutableState.update { it.copy(lastSyncedAt = wallClock.nowMillis(), lastError = null, failedAttempts = 0) }
        SyncResult(pushed, rejected, pulled)
    }

    /**
     * Starts continuous sync in [scope] and returns its job. Calling it again while running
     * returns the existing job.
     */
    public fun start(scope: CoroutineScope): Job {
        job?.takeIf { it.isActive }?.let { return it }
        return scope.launch {
            try {
                run()
            } finally {
                mutableState.update { it.copy(status = SyncStatus.Stopped, live = false) }
            }
        }.also { job = it }
    }

    /** Stops continuous sync and waits for the current exchange to wind down. */
    public suspend fun stop() {
        job?.cancelAndJoin()
        job = null
    }

    /**
     * Asks a running engine to sync soon. Not needed after local writes, which the engine
     * notices by itself; useful for "pull to refresh" and to leave [SyncStatus.Failed].
     */
    public fun requestSync() {
        nudges.trySend(Unit)
    }

    private suspend fun run(): Unit = coroutineScope {
        launch {
            store.pendingCount.collect { count ->
                mutableState.update { it.copy(pending = count) }
                if (count > 0) nudges.trySend(Unit)
            }
        }
        launch { store.rejectedCount.collect { count -> mutableState.update { it.copy(rejected = count) } } }

        var attempt = 0
        while (isActive) {
            if (!connectivity.online.value) {
                mutableState.update { it.copy(status = SyncStatus.Offline, live = false) }
                connectivity.online.first { it }
            }
            try {
                mutableState.update { it.copy(status = SyncStatus.Syncing) }
                syncOnce()
                attempt = 0
                mutableState.update { it.copy(status = SyncStatus.Idle) }
                session()
            } catch (e: CancellationException) {
                throw e
            } catch (_: WentOffline) {
                // Loop round: the top of the loop waits for the network to return.
            } catch (e: Exception) {
                val retryable = (e as? TransportException)?.retryable ?: true
                attempt++
                mutableState.update {
                    it.copy(
                        status = if (retryable) SyncStatus.Retrying else SyncStatus.Failed,
                        lastError = e.message ?: e::class.simpleName ?: "Unknown error",
                        failedAttempts = attempt,
                        live = false,
                    )
                }
                if (retryable) {
                    // Sleep the backoff, but wake early if the network drops so the status is right.
                    withTimeoutOrNull(config.backoff.delayFor(attempt - 1, random)) { connectivity.online.first { !it } }
                } else {
                    nudges.receive()
                }
            }
        }
    }

    /** Stays connected after a successful round: live ops in, local writes out. Ends by throwing. */
    private suspend fun session(): Nothing = coroutineScope {
        launch {
            connectivity.online.first { !it }
            throw WentOffline()
        }
        val live = if (config.useLive) transport.live(store.node(), store.cursor()) else null
        if (live != null) {
            launch {
                mutableState.update { it.copy(live = true) }
                try {
                    live.collect { frame ->
                        roundMutex.withLock { store.applyRemote(frame.ops.map { it.op }, frame.cursor) }
                        mutableState.update { it.copy(lastSyncedAt = wallClock.nowMillis()) }
                    }
                } finally {
                    mutableState.update { it.copy(live = false) }
                }
                throw TransportException("Live connection closed")
            }
        }
        while (true) {
            if (live != null) nudges.receive() else withTimeoutOrNull(config.pollInterval) { nudges.receive() }
            delay(config.pushDebounce)
            mutableState.update { it.copy(status = SyncStatus.Syncing) }
            syncOnce()
            mutableState.update { it.copy(status = SyncStatus.Idle) }
        }
        @Suppress("UNREACHABLE_CODE")
        throw IllegalStateException()
    }

    private suspend fun pushAll(node: NodeId): Pair<Int, Int> {
        var pushed = 0
        var rejected = 0
        while (true) {
            val batch = store.pending(config.pushBatchSize)
            if (batch.isEmpty()) break
            val response = transport.push(PushRequest(node = node, ops = batch))
            val refused = response.rejected.mapTo(HashSet()) { it.id }
            val acked = batch.map { it.id }.filterNot { it in refused }
            // Only ops that were in this batch can be refused by it; ignore anything else.
            val batchIds = batch.mapTo(HashSet()) { it.id }
            store.acknowledge(acked, response.rejected.filter { it.id in batchIds })
            pushed += acked.size
            rejected += batch.size - acked.size
        }
        return pushed to rejected
    }

    private suspend fun pullAll(node: NodeId): Int {
        var pulled = 0
        while (true) {
            val cursor = store.cursor()
            val page = transport.pull(cursor, config.pullBatchSize, exclude = node)
            if (page.nextCursor < cursor) throw TransportException("Server cursor went backwards: ${page.nextCursor} < $cursor", retryable = false)
            store.applyRemote(page.ops.map { it.op }, page.nextCursor)
            pulled += page.ops.size
            if (!page.hasMore) break
            if (page.ops.isEmpty() && page.nextCursor == cursor) throw TransportException("Server reported more ops but sent none", retryable = false)
        }
        return pulled
    }

    private class WentOffline : Exception()
}
