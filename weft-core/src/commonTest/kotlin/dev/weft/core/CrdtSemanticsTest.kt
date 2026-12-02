package dev.weft.core

import dev.weft.core.crdt.OrSet
import dev.weft.core.crdt.PnCounter
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/** The merge laws say replicas agree. These tests say they agree on the *right* answer. */
class CrdtSemanticsTest {
    private val alice = NodeId("alice")
    private val bob = NodeId("bob")
    private val card = EntityKey("cards", "card-1")
    private fun at(wall: Long, node: NodeId, counter: Int = 0) = Hlc(wall, counter, node)

    // --- LWW register -----------------------------------------------------------------------

    @Test
    fun laterWriteWinsWhateverTheArrivalOrder() {
        val early = Ops.assign(at(100, alice), card, "title", Value.Text("draft"))
        val late = Ops.assign(at(200, bob), card, "title", Value.Text("final"))
        for (order in listOf(listOf(early, late), listOf(late, early))) {
            assertEquals(Value.Text("final"), tableOf(order).getValue(card).field("title"))
        }
    }

    @Test
    fun sameMillisecondWritesAreSettledByCounterThenNode() {
        val a = Ops.assign(at(100, alice, 1), card, "title", Value.Text("alice"))
        val b = Ops.assign(at(100, bob, 1), card, "title", Value.Text("bob"))
        val c = Ops.assign(at(100, alice, 2), card, "title", Value.Text("alice again"))
        assertEquals(Value.Text("bob"), tableOf(listOf(b, a)).getValue(card).field("title"))
        assertEquals(Value.Text("alice again"), tableOf(listOf(c, b, a)).getValue(card).field("title"))
    }

    @Test
    fun fieldsMergeIndependently() {
        val title = Ops.assign(at(100, alice), card, "title", Value.Text("Ship it"))
        val done = Ops.assign(at(90, bob), card, "done", Value.Bool(true))
        val state = tableOf(listOf(title, done)).getValue(card)
        assertEquals(Value.Text("Ship it"), state.field("title"))
        assertEquals(Value.Bool(true), state.field("done"))
        assertEquals(at(100, alice), state.updatedAt)
    }

    @Test
    fun mergeDecisionsExplainWhatHappened() {
        val table = CrdtTable()
        val late = Ops.assign(at(200, bob), card, "title", Value.Text("final"))
        val early = Ops.assign(at(100, alice), card, "title", Value.Text("draft"))
        assertEquals(MergeDecision.Applied, table.apply(late).decision)
        val lost = table.apply(early)
        assertEquals(MergeDecision.Superseded, lost.decision)
        assertEquals(late.id, lost.winner)
        assertEquals(MergeDecision.NoChange, table.apply(late).decision)
    }

    // --- PN counter -------------------------------------------------------------------------

    @Test
    fun counterValueIsTheSumOfEveryIncrementOnEveryReplica() = runTest {
        val arbSteps = Arb.list(Arb.pair(Arb.int(0..3), Arb.long(-20L..20L)), 0..60)
        checkAll(config(), arbSteps, Arb.long()) { steps, seed ->
            // Each node increments against its own view only, never having seen the others.
            val local = NODES.associateWith { CrdtTable() }
            val ops = ArrayList<Op>()
            steps.forEachIndexed { i, (nodeIndex, delta) ->
                val node = NODES[nodeIndex]
                val table = local.getValue(node)
                val op = Ops.increment(Hlc(1_000L + i, 0, node), card, "votes", delta, table[card])
                table.apply(op)
                ops += op
            }
            val random = Random(seed)
            val merged = tableOf((ops + ops.filter { random.nextBoolean() }).shuffled(random))
            assertEquals(steps.sumOf { it.second }, merged[card]?.counter("votes") ?: 0L)
        }
    }

    @Test
    fun counterRejectsOverflowAndNegativeTotals() {
        assertFailsWith<ArithmeticException> { PnCounter.of(alice, Long.MAX_VALUE, 0).plus(alice, 1) }
        assertFailsWith<IllegalArgumentException> { PnCounter.of(alice, -1, 0) }
        assertEquals(0L, PnCounter.Zero.plus(alice, 0).value)
        assertEquals(-3L, PnCounter.Zero.plus(alice, 2).plus(bob, -5).value)
    }

    // --- OR-Set -----------------------------------------------------------------------------

    @Test
    fun concurrentAddWinsOverRemove() {
        val red = Value.Text("red")
        val firstAdd = Ops.add(at(100, alice), card, "labels", red)
        val seenByBob = EntityState.Empty.apply(firstAdd)
        val bobRemoves = Ops.remove(at(200, bob), card, "labels", red, seenByBob)!!
        val aliceAddsAgain = Ops.add(at(150, alice, 1), card, "labels", red) // bob has not seen this one
        for (order in listOf(listOf(firstAdd, bobRemoves, aliceAddsAgain), listOf(aliceAddsAgain, bobRemoves, firstAdd))) {
            assertEquals(setOf<Value>(red), tableOf(order).getValue(card).set("labels"))
        }
    }

    @Test
    fun removeDeletesEveryObservedInstance() {
        val red = Value.Text("red")
        val add1 = Ops.add(at(100, alice), card, "labels", red)
        val add2 = Ops.add(at(110, bob), card, "labels", red)
        val seen = EntityState.Empty.apply(add1).apply(add2)
        val remove = Ops.remove(at(200, alice), card, "labels", red, seen)!!
        assertEquals(2, (remove.change as Change.SetRemove).tags.size)
        assertTrue(tableOf(listOf(remove, add2, add1)).getValue(card).set("labels").isEmpty())
    }

    @Test
    fun removedAddCannotComeBackWhenItIsRedelivered() {
        val red = Value.Text("red")
        val add = Ops.add(at(100, alice), card, "labels", red)
        val remove = Ops.remove(at(200, bob), card, "labels", red, EntityState.Empty.apply(add))!!
        assertTrue(tableOf(listOf(add, remove, add, add)).getValue(card).set("labels").isEmpty())
        assertTrue(tableOf(listOf(remove, add)).getValue(card).set("labels").isEmpty())
    }

    @Test
    fun removingSomethingNeverSeenProducesNoOp() {
        assertNull(Ops.remove(at(1, alice), card, "labels", Value.Text("ghost"), null))
        assertNull(Ops.remove(at(1, alice), card, "labels", Value.Text("ghost"), EntityState.Empty))
    }

    @Test
    fun orSetMatchesASequentialModelWhenThereIsNoConcurrency() = runTest {
        checkAll(config(), Arb.list(Arb.pair(Arb.int(0..1), Arb.int(0..3)), 0..40)) { script ->
            var set = OrSet.Empty
            val model = HashSet<Value>()
            script.forEachIndexed { i, (action, elementIndex) ->
                val element = ELEMENTS[elementIndex]
                if (action == 0) { set = set.add(element, Hlc(1L + i, 0, alice)); model += element } else { set = set.remove(element); model -= element }
            }
            assertEquals(model, set.elements)
            assertTrue(set.entries.keys.none { it in set.removed }, "an add tag is never both live and removed")
        }
    }

    // --- Tombstones: delete versus edit -------------------------------------------------------

    @Test
    fun deleteWinsPolicyKeepsTheEntityDeletedButRemembersLaterEdits() {
        val create = Ops.assign(at(100, alice), card, "title", Value.Text("v1"))
        val delete = Ops.delete(at(200, alice), card)
        val lateEdit = Ops.assign(at(300, bob), card, "title", Value.Text("v2"))
        for (order in listOf(listOf(create, delete, lateEdit), listOf(lateEdit, delete, create))) {
            val state = tableOf(order).getValue(card)
            assertTrue(state.isDeleted(DeletePolicy.DeleteWins))
            assertEquals(Value.Text("v2"), state.field("title"), "the edit is merged underneath the tombstone")
        }
    }

    @Test
    fun editWinsPolicyResurrectsOnALaterEditOnly() {
        val create = Ops.assign(at(100, alice), card, "title", Value.Text("v1"))
        val delete = Ops.delete(at(200, alice), card)
        val earlierEdit = Ops.assign(at(150, bob), card, "title", Value.Text("concurrent but earlier"))
        val laterEdit = Ops.assign(at(300, bob), card, "title", Value.Text("later"))
        assertTrue(tableOf(listOf(create, delete, earlierEdit)).getValue(card).isDeleted(DeletePolicy.EditWins))
        assertFalse(tableOf(listOf(laterEdit, delete, create)).getValue(card).isDeleted(DeletePolicy.EditWins))
    }

    @Test
    fun restoreAndDeleteCompeteAsLastWriterWins() {
        val create = Ops.assign(at(100, alice), card, "title", Value.Text("v1"))
        val delete = Ops.delete(at(200, alice), card)
        val restore = Ops.restore(at(300, bob), card)
        val deleteAgain = Ops.delete(at(400, alice), card)
        assertFalse(tableOf(listOf(restore, create, delete)).getValue(card).isDeleted())
        assertTrue(tableOf(listOf(deleteAgain, restore, create, delete)).getValue(card).isDeleted())
        assertEquals(Value.Text("v1"), tableOf(listOf(restore, create, delete)).getValue(card).field("title"))
    }

    @Test
    fun visibleHidesDeletedEntities() {
        val other = EntityKey("cards", "card-2")
        val table = CrdtTable()
        table.applyAll(
            listOf(
                Ops.assign(at(100, alice), card, "title", Value.Text("a")),
                Ops.assign(at(101, alice), other, "title", Value.Text("b")),
                Ops.delete(at(102, alice), card),
            ),
        )
        assertEquals(listOf(other), table.visible("cards").map { it.first })
        assertEquals(listOf(card, other), table.keys("cards"))
        assertEquals(2, table.size)
        assertTrue(table.visible("lists").isEmpty())
    }

    // --- Multi-value register ---------------------------------------------------------------

    @Test
    fun aMultiValueFieldKeepsBothConcurrentWritesUntilSomeoneResolvesThem() {
        val key = EntityKey("cards", "c1")
        val phone = NodeId("phone")
        val laptop = NodeId("laptop")
        val first = Ops.assignKeepingConflicts(Hlc(10, 0, phone), key, "status", Value.Text("open"), null)
        val shared = EntityState.Empty.apply(first)
        assertEquals(listOf<Value>(Value.Text("open")), shared.values("status"))

        // Both devices saw "open" and write without seeing each other.
        val onPhone = Ops.assignKeepingConflicts(Hlc(20, 0, phone), key, "status", Value.Text("blocked"), shared)
        val onLaptop = Ops.assignKeepingConflicts(Hlc(30, 0, laptop), key, "status", Value.Text("done"), shared)
        assertEquals(listOf(first.id), (onPhone.change as Change.MvAssign).replaces)
        val merged = shared.apply(onPhone).apply(onLaptop)
        assertEquals(merged, shared.apply(onLaptop).apply(onPhone).apply(onPhone), "any order, any number of times")
        assertEquals(listOf<Value>(Value.Text("done"), Value.Text("blocked")), merged.values("status"), "newest first; \"open\" was replaced by both")
        assertTrue(merged.registers.getValue("status").isConflicted)
        assertEquals(Value.Text("done"), merged.registers.getValue("status").latest)

        // A write made after seeing both ends the conflict, even if a stale copy of an old write turns up later.
        val resolved = merged.apply(Ops.assignKeepingConflicts(Hlc(40, 0, phone), key, "status", Value.Text("blocked"), merged))
        assertEquals(listOf<Value>(Value.Text("blocked")), resolved.values("status"))
        assertEquals(resolved, resolved.apply(onLaptop).apply(first))
        assertTrue(!resolved.registers.getValue("status").isConflicted)
    }

    @Test
    fun twoDevicesWritingTheSameValueAreNotInConflict() {
        val key = EntityKey("cards", "c1")
        val a = Ops.assignKeepingConflicts(Hlc(10, 0, NodeId("a")), key, "status", Value.Text("done"), null)
        val b = Ops.assignKeepingConflicts(Hlc(11, 0, NodeId("b")), key, "status", Value.Text("done"), null)
        val merged = EntityState.Empty.apply(a).apply(b)
        assertEquals(listOf<Value>(Value.Text("done")), merged.values("status"))
        assertTrue(!merged.registers.getValue("status").isConflicted)
        assertEquals(emptyList(), EntityState.Empty.values("status"))
    }
}
