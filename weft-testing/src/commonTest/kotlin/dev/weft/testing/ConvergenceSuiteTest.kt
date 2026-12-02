package dev.weft.testing

import dev.weft.core.EntityKey
import dev.weft.core.Value
import dev.weft.core.crdt.FractionalIndex
import dev.weft.engine.MemoryStore
import dev.weft.engine.TransportException
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest

/**
 * End-to-end convergence through the real [dev.weft.engine.SyncEngine] and the fake network:
 * whatever happens in between, once the network heals every replica holds the same state.
 */
class ConvergenceSuiteTest {
    private val cards = List(4) { EntityKey("cards", "card-$it") }
    private val labels = listOf("red", "green", "blue")

    private suspend fun MemoryStore.randomWrite(random: Random) {
        val key = cards[random.nextInt(cards.size)]
        write {
            when (random.nextInt(10)) {
                0 -> delete(key)
                1 -> restore(key)
                2, 3 -> increment(key, "votes", random.nextLong(-3, 4))
                4, 5 -> add(key, "labels", labels[random.nextInt(labels.size)])
                6 -> remove(key, "labels", labels[random.nextInt(labels.size)])
                7 -> set(key, "position", FractionalIndex.between(null, null, random))
                else -> set(key, "title", "title-${random.nextInt(1000)}")
            }
        }
    }

    @Test
    fun randomWorkloadWithPartitionsDropsDuplicatesAndLostRepliesConverges() = runTest {
        checkAll(PropTestConfig(seed = 20261202, iterations = 150), Arb.long()) { seed ->
            val random = Random(seed)
            val harness = SyncHarness.inMemory(replicas = 2 + random.nextInt(4), seed = seed)
            repeat(150) {
                val replica = harness.replicas[random.nextInt(harness.replicas.size)]
                when (random.nextInt(12)) {
                    0 -> replica.link.partitioned = !replica.link.partitioned
                    1 -> { replica.link.dropRate = random.nextDouble(0.6); replica.link.lostReplyRate = random.nextDouble(0.6) }
                    2 -> replica.link.duplicateRate = random.nextDouble()
                    3 -> harness.clock.advance(random.nextLong(0, 2_000))
                    4, 5, 6 -> try { replica.engine.syncOnce() } catch (_: TransportException) { }
                    else -> replica.store.randomWrite(random)
                }
            }
            harness.healAndSettle()
            try {
                harness.assertConverged()
            } catch (e: AssertionError) {
                throw AssertionError("seed=$seed: ${e.message}")
            }
            // Every op reached the server exactly once despite duplicates and retries.
            val ids = harness.server.ops().map { it.id }
            assertEquals(ids.size, ids.toSet().size, "seed=$seed: server stored an op twice")
            for (replica in harness.replicas) assertEquals(0, replica.store.pendingCount.first(), "seed=$seed")
        }
    }

    @Test
    fun twoClientsEditTheSameCardOfflineThenReconnect() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2)
        val (phone, laptop) = harness.replicas
        val card = cards[0]
        phone.store.write { set(card, "title", "Plan launch"); set(card, "done", false) }
        harness.settle()

        phone.link.partitioned = true
        laptop.link.partitioned = true
        harness.clock.advance(1_000)
        phone.store.write { set(card, "title", "Plan launch (phone)"); increment(card, "votes", 2); add(card, "labels", "urgent") }
        harness.clock.advance(1_000)
        laptop.store.write { set(card, "title", "Plan launch (laptop)"); set(card, "done", true); increment(card, "votes", 3); add(card, "labels", "q3") }
        assertEquals(3, phone.store.pendingCount.first())

        harness.healAndSettle()
        harness.assertConverged()
        for (replica in harness.replicas) {
            val merged = assertNotNull(replica.store.get(card))
            assertEquals("Plan launch (laptop)", merged.text("title"), "the later title wins")
            assertEquals(true, merged.bool("done"), "an untouched field on one side keeps the other side's edit")
            assertEquals(5L, merged.counter("votes"), "both increments count")
            assertEquals(listOf("q3", "urgent"), merged.strings("labels"), "both labels are kept")
        }
    }

    @Test
    fun deleteOnOneReplicaAndEditOnAnotherResolveTheSameEverywhere() = runTest {
        val harness = SyncHarness.inMemory(replicas = 3)
        val card = cards[1]
        harness[0].store.write { set(card, "title", "v1") }
        harness.settle()
        harness.replicas.forEach { it.link.partitioned = true }
        harness[0].store.write { delete(card) }
        harness.clock.advance(500)
        harness[1].store.write { set(card, "title", "edited after the delete") }
        harness.healAndSettle()
        harness.assertConverged()
        for (replica in harness.replicas) assertNull(replica.store.get(card), "delete wins by default")
        // The edit was not lost: restoring shows it.
        harness[2].store.write { restore(card) }
        harness.settle()
        harness.assertConverged()
        assertEquals("edited after the delete", harness[0].store.get(card)?.text("title"))
    }

    @Test
    fun concurrentReordersConvergeToOneOrder() = runTest {
        val harness = SyncHarness.inMemory(replicas = 3, seed = 7)
        val keys = FractionalIndex.nBetween(null, null, cards.size)
        harness[0].store.write { cards.forEachIndexed { i, card -> set(card, "position", keys[i]) } }
        harness.settle()
        harness.replicas.forEach { it.link.partitioned = true }
        // Replica 0 moves the last card to the front, replica 1 moves the first card to the end,
        // replica 2 moves the same card as replica 0 into the middle.
        harness[0].store.write { set(cards[3], "position", FractionalIndex.between(null, keys[0], Random(1))) }
        harness.clock.advance(10)
        harness[1].store.write { set(cards[0], "position", FractionalIndex.between(keys[3], null, Random(2))) }
        harness.clock.advance(10)
        harness[2].store.write { set(cards[3], "position", FractionalIndex.between(keys[1], keys[2], Random(3))) }
        harness.healAndSettle()
        harness.assertConverged()
        val orders = harness.replicas.map { replica ->
            replica.store.list("cards").map { it.text("position")!! to it.id }.sortedWith(FractionalIndex.ORDER).map { it.second }
        }
        assertEquals(1, orders.toSet().size)
        assertEquals(listOf("card-1", "card-3", "card-2", "card-0"), orders[0])
    }

    @Test
    fun counterAndSetEditsFromEveryPartitionedReplicaAllSurvive() = runTest {
        val harness = SyncHarness.inMemory(replicas = 4)
        val card = cards[2]
        harness.replicas.forEach { it.link.partitioned = true }
        harness.replicas.forEachIndexed { i, replica ->
            replica.store.write { increment(card, "votes", i + 1L); add(card, "assignees", "user-$i") }
            replica.store.write { increment(card, "votes", -1) }
        }
        harness.healAndSettle()
        harness.assertConverged()
        val merged = assertNotNull(harness[0].store.get(card))
        assertEquals((1L + 2 + 3 + 4) - 4, merged.counter("votes"))
        assertEquals(listOf("user-0", "user-1", "user-2", "user-3"), merged.strings("assignees"))
    }

    @Test
    fun aReplicaWithAFastClockWinsTiesButEveryoneStillConverges() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2, skewMillis = listOf(0L, 30_000L))
        val card = cards[0]
        harness[1].store.write { set(card, "title", "from the fast clock") }
        harness.clock.advance(5_000) // true time passes; replica 0 writes later in reality
        harness[0].store.write { set(card, "title", "written later in real time") }
        harness.settle()
        harness.assertConverged()
        assertEquals("from the fast clock", harness[0].store.get(card)?.text("title"))
        // Once it has seen the fast timestamp, replica 0's own clock is past it, so its next write wins.
        harness[0].store.write { set(card, "title", "after observing") }
        harness.settle()
        harness.assertConverged()
        assertEquals("after observing", harness[1].store.get(card)?.text("title"))
    }

    @Test
    fun opsFromAWildlyWrongClockAreRejectedAndRolledBackSoNobodyDiverges() = runTest {
        val tenMinutes = 600_000L
        val harness = SyncHarness.inMemory(replicas = 2, skewMillis = listOf(0L, tenMinutes))
        val card = cards[0]
        harness[0].store.write { set(card, "title", "honest"); increment(card, "votes", 1) }
        harness.settle()
        harness[1].store.write { set(card, "title", "from the future"); increment(card, "votes", 10) }
        assertEquals("from the future", harness[1].store.get(card)?.text("title"), "optimistic until the server answers")
        harness.settle()
        harness.assertConverged()
        assertEquals(2, harness[1].store.rejected().size)
        assertEquals(2, harness[1].store.rejectedCount.first())
        assertEquals("honest", harness[1].store.get(card)?.text("title"), "the refused write was rolled back")
        assertEquals(1L, harness[1].store.get(card)?.counter("votes"))
        assertTrue(harness.server.ops().none { it.origin == harness[1].node })
    }

    @Test
    fun aReplicaThatWasOfflineForTheWholeHistoryCatchesUpInPages() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2, config = dev.weft.engine.SyncConfig(pushBatchSize = 7, pullBatchSize = 5, snapshotBootstrap = false))
        harness[1].link.partitioned = true
        repeat(60) { i -> harness[0].store.write { set(EntityKey("cards", "bulk-$i"), "title", "card $i") } }
        harness.settle()
        harness[1].link.partitioned = false
        val result = harness[1].engine.syncOnce()
        assertEquals(60, result.pulled)
        harness.assertConverged()
        assertEquals(60, harness[1].store.list("cards").size)
        assertTrue(harness.server.pullRequests >= 12, "pulled in pages of five")
    }
}
