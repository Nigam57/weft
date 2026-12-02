package dev.weft.engine

import dev.weft.core.EntityKey
import dev.weft.core.NodeId
import dev.weft.testing.FakeServer
import dev.weft.testing.FakeTransport
import dev.weft.testing.NetworkLink
import dev.weft.testing.VirtualClock
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

/** A "disk" that survives the store object, and can be told to fail. */
private class FakeDisk : SnapshotPersistence {
    var bytes: ByteArray? = null
    var failNextSave = false
    var saves = 0

    override suspend fun load(): ByteArray? = bytes

    override suspend fun save(bytes: ByteArray) {
        if (failNextSave) { failNextSave = false; throw IllegalStateException("disk full") }
        this.bytes = bytes
        saves++
    }
}

class PersistenceTest {
    private val card = EntityKey("cards", "card-1")

    @Test
    fun stateNodeIdCursorAndPendingOpsSurviveARestart() = runTest {
        val disk = FakeDisk()
        val clock = VirtualClock()
        val server = FakeServer(clock)
        val first = MemoryStore(NodeId("phone"), clock, disk)
        first.write { set(card, "title", "persisted"); increment(card, "votes", 4) }
        SyncEngine(first, FakeTransport(server)).syncOnce()
        first.write { set(card, "title", "still pending") }

        // "Restart": a new store object over the same disk. The constructor's node id is ignored.
        val second = MemoryStore(NodeId("ignored"), clock, disk)
        assertEquals(NodeId("phone"), second.node())
        assertEquals(2L, second.cursor())
        assertEquals(1, second.pendingCount.first())
        assertEquals("still pending", second.get(card)?.text("title"))
        assertEquals(4L, second.get(card)?.counter("votes"))
        assertEquals(first.snapshot(), second.snapshot())

        // The restarted clock continues after everything issued before, even with time frozen.
        val before = first.pending(10).single().id
        val after = second.write { set(card, "title", "after restart") }.single().id
        assertTrue(after > before)
        // The counter continues from the persisted totals instead of starting again.
        second.write { increment(card, "votes", 1) }
        SyncEngine(second, FakeTransport(server)).syncOnce()
        assertEquals(5L, server.snapshot().getValue(card).counter("votes"))
    }

    @Test
    fun crashAnywhereDuringSyncLosesNothingAndDuplicatesNothing() = runTest {
        checkAll(PropTestConfig(seed = 99, iterations = 150), Arb.long()) { seed ->
            val random = Random(seed)
            val disk = FakeDisk()
            val clock = VirtualClock()
            val server = FakeServer(clock)
            val link = NetworkLink(Random(seed))
            var store = MemoryStore(NodeId("phone"), clock, disk)
            var written = 0
            repeat(40) {
                when (random.nextInt(6)) {
                    0 -> store = MemoryStore(NodeId("phone"), clock, disk) // crash and restart
                    1 -> link.lostReplyRate = random.nextDouble(0.8)        // pushes land, acks vanish
                    2 -> link.dropRate = random.nextDouble(0.8)
                    3 -> try { SyncEngine(store, FakeTransport(server, link), SyncConfig(pushBatchSize = 3)).syncOnce() } catch (_: TransportException) { }
                    else -> { store.write { set(EntityKey("cards", "c${written++}"), "title", "t"); increment(card, "votes", 1) } }
                }
            }
            link.lostReplyRate = 0.0
            link.dropRate = 0.0
            store = MemoryStore(NodeId("phone"), clock, disk)
            SyncEngine(store, FakeTransport(server, link)).syncOnce()

            val ops = server.ops()
            assertEquals(written * 2, ops.size, "seed=$seed: every op written is on the server exactly once")
            assertEquals(ops.size, ops.map { it.id }.toSet().size, "seed=$seed")
            assertEquals(written.toLong(), server.snapshot()[card]?.counter("votes") ?: 0L, "seed=$seed: no increment lost or doubled")
            assertEquals(server.snapshot(), store.snapshot(), "seed=$seed")
            assertEquals(0, store.pendingCount.first(), "seed=$seed")
        }
    }

    @Test
    fun aFailedSaveRollsTheWriteBackInsteadOfLeavingMemoryAheadOfDisk() = runTest {
        val disk = FakeDisk()
        val store = MemoryStore(NodeId("phone"), VirtualClock(), disk)
        store.write { set(card, "title", "saved") }
        disk.failNextSave = true
        assertFailsWith<IllegalStateException> { store.write { set(card, "title", "lost") } }
        assertEquals("saved", store.get(card)?.text("title"))
        assertEquals(1, store.pendingCount.first())
    }

    @Test
    fun aThrowingTransactionAppliesNothing() = runTest {
        val store = MemoryStore(NodeId("phone"), VirtualClock())
        assertFailsWith<IllegalArgumentException> {
            store.write { set(card, "title", "half"); increment(card, "votes", 1); throw IllegalArgumentException("boom") }
        }
        assertEquals(null, store.get(card))
        assertEquals(0, store.pendingCount.first())
    }

    @Test
    fun readsInsideATransactionSeeItsOwnWrites() = runTest {
        val store = MemoryStore(NodeId("phone"), VirtualClock())
        val ops = store.write {
            increment(card, "votes", 2)
            increment(card, "votes", 3)
            add(card, "labels", "red")
            remove(card, "labels", "red")
            remove(card, "labels", "never-added")
            assertEquals(5L, read(card)?.counter("votes"))
        }
        assertEquals(4, ops.size)
        assertEquals(5L, store.get(card)?.counter("votes"))
        assertTrue(store.get(card)!!.strings("labels").isEmpty())
    }

    @Test
    fun unreadableSavedDataFailsLoudly() = runTest {
        val disk = FakeDisk().apply { bytes = byteArrayOf(1, 2, 3) }
        val store = MemoryStore(NodeId("phone"), VirtualClock(), disk)
        assertFailsWith<IllegalStateException> { store.node() }
    }
}
