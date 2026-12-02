package dev.weft.testing

import dev.weft.core.EntityKey
import dev.weft.engine.MemoryStore
import dev.weft.engine.SyncConfig
import dev.weft.engine.TransportException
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

/**
 * The server keeps merged state and may drop old ops. These tests check that a replica that
 * cannot get the ops it missed gets the state instead, and that nothing is lost on the way.
 */
class SnapshotSyncTest {
    private val cards = List(6) { EntityKey("cards", "card-$it") }

    private suspend fun MemoryStore.randomWrite(random: Random) {
        val key = cards[random.nextInt(cards.size)]
        write {
            when (random.nextInt(10)) {
                0 -> delete(key)
                1 -> restore(key)
                2, 3 -> increment(key, "votes", random.nextLong(-3, 4))
                4 -> add(key, "labels", listOf("red", "green", "blue")[random.nextInt(3)])
                5 -> remove(key, "labels", listOf("red", "green", "blue")[random.nextInt(3)])
                6, 7 -> {
                    val old = read(key)?.mergedText("notes").orEmpty()
                    val at = random.nextInt(old.length + 1)
                    val cut = (at + random.nextInt(3)).coerceAtMost(old.length)
                    editText(key, "notes", old.substring(0, at) + listOf("a", "bc", " ", "")[random.nextInt(4)] + old.substring(cut))
                }
                8 -> setKeepingConflicts(key, "status", listOf("open", "blocked", "done")[random.nextInt(3)])
                else -> set(key, "title", "title-${random.nextInt(1000)}")
            }
        }
    }

    @Test
    fun aConflictOnAMultiValueFieldIsVisibleOnEveryDeviceUntilResolved() = runTest {
        val harness = SyncHarness.inMemory(replicas = 3)
        val (a, b, c) = harness.replicas
        a.store.write { setKeepingConflicts(cards[0], "status", "open") }
        harness.settle()
        a.link.partitioned = true; b.link.partitioned = true
        a.store.write { setKeepingConflicts(cards[0], "status", "blocked") }
        harness.clock.advance(10)
        b.store.write { setKeepingConflicts(cards[0], "status", "done") }
        harness.healAndSettle()
        harness.assertConverged()
        for (replica in harness.replicas) {
            val card = replica.store.get(cards[0])!!
            assertTrue(card.hasConflict("status"))
            assertEquals(listOf("done", "blocked"), card.values("status").map { (it as dev.weft.core.Value.Text).value })
        }
        c.store.write { setKeepingConflicts(cards[0], "status", "done") }
        harness.settle()
        harness.assertConverged()
        assertTrue(!a.store.get(cards[0])!!.hasConflict("status"))
        assertEquals(1, a.store.get(cards[0])!!.values("status").size)
    }
    @Test
    fun aNewReplicaStartsFromTheMergedStateNotTheHistory() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2, config = SyncConfig(snapshotPageSize = 4))
        val (writer, late) = harness.replicas
        late.link.partitioned = true
        val random = Random(1)
        repeat(400) { writer.store.randomWrite(random) }
        harness.settle()
        assertTrue(harness.server.seq >= 300, "hundreds of ops went up")

        late.link.partitioned = false
        val pullsBefore = harness.server.pullRequests
        val snapshotsBefore = harness.server.snapshotRequests
        val result = late.engine.syncOnce()
        harness.assertConverged()
        assertEquals(cards.size, result.pulled, "six entities came down, not hundreds of ops")
        assertEquals(2, harness.server.snapshotRequests - snapshotsBefore, "in pages of four")
        assertEquals(1, harness.server.pullRequests - pullsBefore, "one pull to confirm nothing happened since")
        assertEquals(harness.server.seq, late.store.cursor())
    }

    @Test
    fun aNewReplicaStillSyncsWhenTheWholeLogIsGone() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2)
        val (writer, late) = harness.replicas
        late.link.partitioned = true
        val random = Random(2)
        repeat(100) { writer.store.randomWrite(random) }
        harness.settle()
        harness.server.trim()
        assertTrue(harness.server.ops().isEmpty())

        late.link.partitioned = false
        harness.settle()
        harness.assertConverged()
        // And it keeps working from there: ordinary ops flow in both directions again.
        late.store.write { set(cards[0], "title", "from the late one") }
        writer.store.write { increment(cards[0], "votes", 5) }
        harness.settle()
        harness.assertConverged()
        assertEquals("from the late one", writer.store.get(cards[0])?.text("title"))
    }

    @Test
    fun aReplicaAwayLongerThanTheLogCatchesUpAndKeepsWhatItWroteOffline() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2)
        val (stayed, away) = harness.replicas
        stayed.store.write { set(cards[0], "title", "before"); editText(cards[0], "notes", "Shared notes.") }
        harness.settle()

        away.link.partitioned = true
        away.store.write {
            set(cards[1], "title", "written on the plane")
            increment(cards[0], "votes", 2)
            editText(cards[0], "notes", "Shared notes. Added offline.")
        }
        repeat(50) { i -> stayed.store.write { set(cards[0], "title", "edit $i"); increment(cards[0], "votes", 1) } }
        stayed.store.write { editText(cards[0], "notes", "Edited at home. Shared notes.") }
        harness.settle()
        harness.server.trim()

        away.link.partitioned = false
        val cursorBefore = away.store.cursor()
        harness.settle()
        harness.assertConverged()
        assertTrue(away.store.cursor() > cursorBefore)
        assertTrue(harness.server.snapshotRequests >= 1, "the missed ops were gone, so the state was sent")
        val merged = stayed.store.get(cards[0])!!
        assertEquals("edit 49", merged.text("title"))
        assertEquals(52L, merged.counter("votes"), "50 at home plus 2 on the plane")
        assertEquals("Edited at home. Shared notes. Added offline.", merged.mergedText("notes"))
        assertEquals("written on the plane", stayed.store.get(cards[1])?.text("title"))
        assertEquals(0, away.store.pendingCount.first())
    }

    @Test
    fun pushingOpsAgainAfterTheServerForgotThemChangesNothing() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2)
        val (phone, laptop) = harness.replicas
        phone.store.write { increment(cards[0], "votes", 3); add(cards[0], "labels", "red"); editText(cards[0], "notes", "hello") }
        // The server stores the push but the reply is lost, so the phone still thinks it is pending.
        phone.link.lostReplyRate = 1.0
        assertFailsWith<TransportException> { phone.engine.syncOnce() }
        assertEquals(3, phone.store.pendingCount.first())
        laptop.engine.syncOnce()
        val before = harness.server.snapshot()

        harness.server.trim()
        phone.link.lostReplyRate = 0.0
        harness.settle()
        assertEquals(before, harness.server.snapshot(), "the same ops merged a second time are a no-op")
        harness.assertConverged()
        assertEquals(3L, laptop.store.get(cards[0])?.counter("votes"))
        assertEquals("hello", laptop.store.get(cards[0])?.mergedText("notes"))
    }

    @Test
    fun aTypedSentenceIsUploadedAsOneOp() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2)
        val (phone, laptop) = harness.replicas
        val sentence = "Typed one key at a time."
        for (i in 1..sentence.length) phone.store.write { editText(cards[0], "notes", sentence.take(i)) }
        assertEquals(1, phone.store.pendingCount.first(), "24 keystrokes, one pending op")
        assertEquals(1, phone.store.recentOps.first().size, "and one line in the inspector")
        harness.settle()
        harness.assertConverged()
        assertEquals(1, harness.server.ops().size)
        assertEquals(sentence, laptop.store.get(cards[0])?.mergedText("notes"))
    }

    @Test
    fun anOpThatMayBeOnTheWireIsNeverChanged() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2)
        val (phone, laptop) = harness.replicas
        phone.store.write { editText(cards[0], "notes", "ab") }
        // The server stores "ab" but its reply is lost; the phone keeps typing.
        phone.link.lostReplyRate = 1.0
        assertFailsWith<TransportException> { phone.engine.syncOnce() }
        phone.store.write { editText(cards[0], "notes", "abc") }
        phone.store.write { editText(cards[0], "notes", "abcd") }
        assertEquals(2, phone.store.pendingCount.first(), "the sent op is kept as it was; the two later keystrokes joined each other")
        val pending = phone.store.pending(10)
        assertEquals(listOf("ab", "cd"), pending.map { (it.change as dev.weft.core.Change.TextInsert).text })

        phone.link.lostReplyRate = 0.0
        harness.settle()
        harness.assertConverged()
        assertEquals("abcd", laptop.store.get(cards[0])?.mergedText("notes"))
    }

    @Test
    fun withoutSnapshotsANewReplicaReplaysTheLogAndATrimmedLogIsAnError() = runTest {
        val harness = SyncHarness.inMemory(replicas = 2)
        val (writer, late) = harness.replicas
        late.transport.snapshotsEnabled = false
        late.link.partitioned = true
        repeat(20) { i -> writer.store.write { set(cards[i % cards.size], "title", "v$i") } }
        harness.settle()

        late.link.partitioned = false
        val snapshotsBefore = harness.server.snapshotRequests
        assertEquals(20, late.engine.syncOnce().pulled)
        assertEquals(snapshotsBefore, harness.server.snapshotRequests)
        harness.assertConverged()

        writer.store.write { set(cards[0], "title", "one more") }
        harness.replicas[0].engine.syncOnce()
        harness.server.trim()
        val failure = assertFailsWith<TransportException> { late.engine.syncOnce() }
        assertTrue(!failure.retryable, "retrying cannot help: ${failure.message}")
    }

    @Test
    fun randomWorkloadsConvergeWhileTheServerKeepsTrimmingItsLog() = runTest {
        checkAll(PropTestConfig(seed = 909, iterations = 60), Arb.long()) { seed ->
            val random = Random(seed)
            val harness = SyncHarness.inMemory(replicas = 3, seed = seed, config = SyncConfig(snapshotPageSize = 1 + random.nextInt(4)))
            repeat(120) {
                val replica = harness.replicas[random.nextInt(3)]
                when (random.nextInt(12)) {
                    0 -> replica.link.partitioned = !replica.link.partitioned
                    1 -> { replica.link.lostReplyRate = random.nextDouble(0.5); replica.link.dropRate = random.nextDouble(0.3) }
                    2 -> harness.clock.advance(random.nextLong(1, 500))
                    3, 4, 5 -> try { replica.engine.syncOnce() } catch (_: TransportException) { }
                    6 -> harness.server.trim(keep = random.nextInt(6))
                    else -> replica.store.randomWrite(random)
                }
            }
            harness.healAndSettle()
            try { harness.assertConverged() } catch (e: AssertionError) { throw AssertionError("seed=$seed: ${e.message}") }
        }
    }
}
