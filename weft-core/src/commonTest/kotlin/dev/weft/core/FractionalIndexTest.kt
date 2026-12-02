package dev.weft.core

import dev.weft.core.crdt.FractionalIndex
import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class FractionalIndexTest {

    @Test
    fun knownKeys() {
        assertEquals("a0", FractionalIndex.between(null, null))
        assertEquals("a1", FractionalIndex.between("a0", null))
        assertEquals("Zz", FractionalIndex.between(null, "a0"))
        assertEquals("a0V", FractionalIndex.between("a0", "a1"))
        assertEquals("b00", FractionalIndex.between("az", null))
        assertEquals("a0G", FractionalIndex.between("a0", "a0V"))
    }

    @Test
    fun randomInsertionsKeepAStrictlySortedListOfValidKeys() = runTest {
        checkAll(config(iterations = 200), Arb.list(Arb.int(0..1_000), 1..150)) { positions ->
            val keys = ArrayList<String>()
            for (position in positions) {
                val index = position % (keys.size + 1)
                val key = FractionalIndex.between(keys.getOrNull(index - 1), keys.getOrNull(index))
                assertTrue(FractionalIndex.isValid(key), "invalid key '$key'")
                keys.add(index, key)
            }
            assertEquals(keys.sorted(), keys)
            assertEquals(keys.size, keys.toSet().size)
        }
    }

    @Test
    fun jitteredKeysStayBetweenTheirNeighbours() = runTest {
        checkAll(config(iterations = 200), Arb.list(Arb.int(0..1_000), 1..150), Arb.long()) { positions, seed ->
            val random = Random(seed)
            val keys = ArrayList<String>()
            for (position in positions) {
                val index = position % (keys.size + 1)
                val before = keys.getOrNull(index - 1)
                val after = keys.getOrNull(index)
                val key = FractionalIndex.between(before, after, random)
                assertTrue(FractionalIndex.isValid(key), "invalid key '$key'")
                assertTrue(before == null || before < key, "'$before' < '$key'")
                assertTrue(after == null || key < after, "'$key' < '$after'")
                keys.add(index, key)
            }
        }
    }

    @Test
    fun jitterMakesSimultaneousInsertsAtTheSameSpotDiffer() {
        val a = FractionalIndex.between("a0", "a1", Random(1))
        val b = FractionalIndex.between("a0", "a1", Random(2))
        assertTrue(a != b)
        // Without jitter both replicas compute the same key; the id tie-break still orders them.
        assertEquals(FractionalIndex.between("a0", "a1"), FractionalIndex.between("a0", "a1"))
    }

    @Test
    fun appendingManyItemsGrowsKeysSlowly() {
        var key: String? = null
        repeat(10_000) { key = FractionalIndex.between(key, null) }
        assertTrue(key!!.length <= 4, "key after 10k appends was '$key'")
        var first: String? = null
        repeat(10_000) { first = FractionalIndex.between(null, first) }
        assertTrue(first!!.length <= 4, "key after 10k prepends was '$first'")
    }

    @Test
    fun nBetweenReturnsSortedDistinctKeysInsideTheGap() = runTest {
        checkAll(config(iterations = 100), Arb.int(0..40), Arb.int(0..3)) { count, shape ->
            val (before, after) = when (shape) {
                0 -> null to null
                1 -> "a0" to null
                2 -> null to "a0"
                else -> "a0" to "a1"
            }
            val keys = FractionalIndex.nBetween(before, after, count)
            assertEquals(count, keys.size)
            assertEquals(keys.sorted().distinct(), keys)
            assertTrue(keys.all { (before == null || before < it) && (after == null || it < after) })
        }
    }

    @Test
    fun invalidInputIsRejected() {
        assertFailsWith<IllegalArgumentException> { FractionalIndex.between("a1", "a0") }
        assertFailsWith<IllegalArgumentException> { FractionalIndex.between("a0", "a0") }
        assertFailsWith<IllegalArgumentException> { FractionalIndex.between("", null) }
        assertFailsWith<IllegalArgumentException> { FractionalIndex.between("a00", null) } // trailing zero
        assertFailsWith<IllegalArgumentException> { FractionalIndex.between("b0", null) } // head promises 3 chars
        assertFailsWith<IllegalArgumentException> { FractionalIndex.between("a!", null) }
        assertFailsWith<IllegalArgumentException> { FractionalIndex.nBetween(null, null, -1) }
    }

    @Test
    fun concurrentMovesOfTheSameCardConvergeToOnePosition() {
        // The position is an LWW field, so two devices dragging the same card settle on the later drop.
        val card = EntityKey("cards", "card-1")
        val alice = Ops.assign(Hlc(100, 0, NodeId("alice")), card, "position", Value.Text(FractionalIndex.between("a0", "a1")))
        val bob = Ops.assign(Hlc(101, 0, NodeId("bob")), card, "position", Value.Text(FractionalIndex.between("a5", "a6")))
        assertEquals(tableOf(listOf(alice, bob)), tableOf(listOf(bob, alice)))
        assertEquals(Value.Text("a5V"), tableOf(listOf(bob, alice)).getValue(card).field("position"))
    }

    @Test
    fun concurrentMovesOfDifferentCardsBothApplyAndEveryReplicaSeesTheSameOrder() = runTest {
        checkAll(config(iterations = 200), Arb.long()) { seed ->
            val random = Random(seed)
            val ids = (1..6).map { "card-$it" }
            val initial = FractionalIndex.nBetween(null, null, ids.size)
            val setup = ids.mapIndexed { i, id -> Ops.assign(Hlc(10L + i, 0, NodeId("alice")), EntityKey("cards", id), "position", Value.Text(initial[i])) }
            // Two devices each move a random card to a random gap, without seeing each other.
            val moves = listOf("alice", "bob").mapIndexed { n, node ->
                val moved = ids[random.nextInt(ids.size)]
                val others = (ids - moved).mapIndexed { _, id -> initial[ids.indexOf(id)] }
                val gap = random.nextInt(others.size + 1)
                val key = FractionalIndex.between(others.getOrNull(gap - 1), others.getOrNull(gap), random)
                Ops.assign(Hlc(100L + n, 0, NodeId(node)), EntityKey("cards", moved), "position", Value.Text(key))
            }
            fun order(ops: List<Op>): List<String> = tableOf(ops).entries
                .map { (it.value.field("position") as Value.Text).value to it.key.entity }
                .sortedWith(FractionalIndex.ORDER).map { it.second }
            val one = order(setup + moves)
            assertEquals(one, order(moves.reversed() + setup.shuffled(random)), "seed=$seed")
            assertEquals(ids.toSet(), one.toSet())
        }
    }
}
