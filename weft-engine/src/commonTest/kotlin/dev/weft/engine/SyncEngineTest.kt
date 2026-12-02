package dev.weft.engine

import dev.weft.core.EntityKey
import dev.weft.core.NodeId
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushRequest
import dev.weft.core.protocol.PushResponse
import dev.weft.testing.SyncHarness
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** The continuous engine, run on virtual time so backoff and polling are tested exactly. */
@OptIn(ExperimentalCoroutinesApi::class)
class SyncEngineTest {
    private val card = EntityKey("cards", "card-1")
    private val quick = SyncConfig(backoff = Backoff(initial = 1.seconds, max = 8.seconds, jitter = 0.0), pollInterval = 10.seconds)

    @Test
    fun liveModeDeliversAWriteToTheOtherReplicaWithoutPolling() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2, config = quick)
        harness.replicas.forEach { it.engine.start(backgroundScope) }
        runCurrent()
        assertEquals(SyncStatus.Idle, harness[0].engine.state.value.status)
        assertTrue(harness[0].engine.state.value.live)

        harness[0].store.write { set(card, "title", "hello") }
        advanceTimeBy(200.milliseconds)
        assertEquals("hello", harness[1].store.get(card)?.text("title"))
        assertEquals(0, harness[0].engine.state.value.pending)
        assertTrue(harness[0].engine.state.value.isFullySynced)
        assertNotNull(harness[0].engine.state.value.lastSyncedAt)
    }

    @Test
    fun withoutALiveChannelTheEnginePollsOnTheConfiguredInterval() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2, config = quick, liveEnabled = false)
        harness.replicas.forEach { it.engine.start(backgroundScope) }
        runCurrent()
        harness[0].store.write { set(card, "title", "polled") }
        advanceTimeBy(1.seconds)
        assertEquals(null, harness[1].store.get(card), "replica 1 has not polled yet")
        advanceTimeBy(10.seconds)
        assertEquals("polled", harness[1].store.get(card)?.text("title"))
        assertTrue(!harness[1].engine.state.value.live)
    }

    @Test
    fun failuresBackOffExponentiallyAndRecoverWhenTheNetworkReturns() = runTest {
        val harness = SyncHarness.inMemory(replicas = 1, config = quick)
        val replica = harness[0]
        replica.link.partitioned = true
        replica.engine.start(backgroundScope)
        runCurrent()
        assertEquals(SyncStatus.Retrying, replica.engine.state.value.status)
        assertEquals(1, replica.engine.state.value.failedAttempts)
        // Backoff with no jitter: retries at 1 s, then 2 s later, then 4 s later, then every 8 s.
        advanceTimeBy(1.seconds + 1.milliseconds); assertEquals(2, replica.engine.state.value.failedAttempts)
        advanceTimeBy(2.seconds); assertEquals(3, replica.engine.state.value.failedAttempts)
        advanceTimeBy(4.seconds); assertEquals(4, replica.engine.state.value.failedAttempts)
        advanceTimeBy(8.seconds); assertEquals(5, replica.engine.state.value.failedAttempts)
        advanceTimeBy(8.seconds); assertEquals(6, replica.engine.state.value.failedAttempts)
        assertNotNull(replica.engine.state.value.lastError)

        replica.store.write { set(card, "title", "queued while down") }
        replica.link.partitioned = false
        advanceTimeBy(9.seconds)
        assertEquals(SyncStatus.Idle, replica.engine.state.value.status)
        assertEquals(0, replica.engine.state.value.failedAttempts)
        assertEquals(null, replica.engine.state.value.lastError)
        assertEquals(1, harness.server.ops().size)
    }

    @Test
    fun aDroppedLiveConnectionIsReestablishedAndNothingIsMissed() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2, config = quick)
        harness.replicas.forEach { it.engine.start(backgroundScope) }
        runCurrent()
        harness[1].link.partitioned = true
        runCurrent()
        assertEquals(SyncStatus.Retrying, harness[1].engine.state.value.status)
        harness[0].store.write { set(card, "title", "written during the outage") }
        advanceTimeBy(500.milliseconds)
        harness[1].link.partitioned = false
        advanceTimeBy(10.seconds)
        assertEquals("written during the outage", harness[1].store.get(card)?.text("title"))
        assertTrue(harness[1].engine.state.value.live)
    }

    @Test
    fun whileOfflineTheEngineWaitsWithoutRetryingAndResumesAtOnce() = runTest {
        val connectivity = ManualConnectivity(initiallyOnline = false)
        val harness = SyncHarness.inMemory(replicas = 1)
        val engine = SyncEngine(harness[0].store, harness[0].transport, quick, connectivity)
        engine.start(backgroundScope)
        harness[0].store.write { set(card, "title", "offline edit") }
        advanceTimeBy(60.seconds)
        assertEquals(SyncStatus.Offline, engine.state.value.status)
        assertEquals(1, engine.state.value.pending)
        assertEquals(0, harness.server.pushRequests, "no request is attempted while offline")

        connectivity.setOnline(true)
        runCurrent()
        assertEquals(SyncStatus.Idle, engine.state.value.status)
        assertEquals(1, harness.server.ops().size)

        connectivity.setOnline(false)
        runCurrent()
        assertEquals(SyncStatus.Offline, engine.state.value.status)
        assertTrue(!engine.state.value.live)
    }

    @Test
    fun aNonRetryableFailureStopsRetryingUntilAskedAgain() = runTest {
        var authorized = false
        var calls = 0
        val harness = SyncHarness.inMemory(replicas = 1)
        val inner = harness[0].transport
        val guarded = object : Transport {
            override suspend fun push(request: PushRequest): PushResponse = inner.push(request)
            override suspend fun pull(cursor: Long, limit: Int, exclude: NodeId?): PullResponse {
                calls++
                if (!authorized) throw TransportException("401 Unauthorized", retryable = false)
                return inner.pull(cursor, limit, exclude)
            }
        }
        val engine = SyncEngine(harness[0].store, guarded, quick)
        engine.start(backgroundScope)
        advanceTimeBy(120.seconds)
        assertEquals(SyncStatus.Failed, engine.state.value.status)
        assertEquals("401 Unauthorized", engine.state.value.lastError)
        assertEquals(1, calls, "a rejected token is not hammered")

        authorized = true
        engine.requestSync()
        runCurrent()
        assertEquals(SyncStatus.Idle, engine.state.value.status)
    }

    @Test
    fun stopReportsStoppedAndStartIsIdempotent() = runTest {
        val harness = SyncHarness.inMemory(replicas = 1, config = quick)
        val engine = harness[0].engine
        val job = engine.start(backgroundScope)
        assertEquals(job, engine.start(backgroundScope))
        runCurrent()
        engine.stop()
        assertEquals(SyncStatus.Stopped, engine.state.value.status)
        // Writes still work while stopped and go out on the next start.
        harness[0].store.write { set(card, "title", "while stopped") }
        engine.start(backgroundScope)
        advanceTimeBy(1.seconds)
        assertEquals(1, harness.server.ops().size)
    }

    @Test
    fun aBurstOfWritesIsPushedInFewRequests() = runTest {
        val harness = SyncHarness.inMemory(replicas = 1, config = quick)
        harness[0].engine.start(backgroundScope)
        runCurrent()
        repeat(50) { i -> harness[0].store.write { set(card, "title", "keystroke $i") } }
        advanceTimeBy(1.seconds)
        assertEquals(50, harness.server.ops().size)
        assertTrue(harness.server.pushRequests <= 3, "debounced into ${harness.server.pushRequests} pushes")
    }

    @Test
    fun syncOncePropagatesTransportFailures() = runTest {
        val harness = SyncHarness.inMemory(replicas = 1)
        harness[0].link.partitioned = true
        assertFailsWith<TransportException> { harness[0].engine.syncOnce() }
    }

    @Test
    fun backoffGrowsIsCappedAndJitterOnlyShortens() {
        val backoff = Backoff(initial = 500.milliseconds, max = 30.seconds, factor = 2.0, jitter = 0.5)
        val random = Random(1)
        var previousCeiling = 0L
        for (attempt in 0..12) {
            val ceiling = minOf(500L shl attempt, 30_000L)
            repeat(50) {
                val delay = backoff.delayFor(attempt, random).inWholeMilliseconds
                assertTrue(delay in (ceiling / 2)..ceiling, "attempt $attempt delay $delay")
            }
            assertTrue(ceiling >= previousCeiling)
            previousCeiling = ceiling
        }
        assertEquals(30.seconds, Backoff(jitter = 0.0).delayFor(1_000))
        assertFailsWith<IllegalArgumentException> { Backoff(jitter = 1.5) }
        assertFailsWith<IllegalArgumentException> { SyncConfig(pushBatchSize = 0) }
    }

    @Test
    fun pendingEntitiesAndTheOpLogReflectUploadState() = runTest {
        // Replaying the log, rather than starting from a snapshot, is what shows single ops arriving.
        val harness = SyncHarness.inMemory(replicas = 2, config = SyncConfig(snapshotBootstrap = false))
        val store = harness[0].store
        store.write { set(card, "title", "a") }
        assertEquals(setOf(card), store.pendingEntities.first())
        assertEquals(OpStatus.Pending, store.recentOps.first().single().status)
        harness.settle()
        assertTrue(store.pendingEntities.first().isEmpty())
        assertEquals(OpStatus.Synced, store.recentOps.first().single().status)
        val received = harness[1].store.recentOps.first().single()
        assertEquals(OpSource.Remote, received.source)
        assertEquals(OpStatus.Received, received.status)
    }
}
