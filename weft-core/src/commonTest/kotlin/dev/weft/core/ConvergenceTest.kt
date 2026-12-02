package dev.weft.core

import io.kotest.property.Arb
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/**
 * Strong eventual consistency at the data-model level: any two replicas that have received the
 * same set of ops are in the same state, whatever order, grouping or duplication they arrived in.
 */
class ConvergenceTest {

    @Test
    fun anyDeliveryOrderWithDuplicatesConverges() = runTest {
        checkAll(config(iterations = 200), Arb.long()) { seed ->
            val random = Random(seed)
            val ops = simulateOps(random, steps = 120)
            val reference = tableOf(ops)
            repeat(4) {
                val delivery = (ops + ops.filter { random.nextInt(3) == 0 }).shuffled(random)
                assertEquals(reference, tableOf(delivery), "seed=$seed")
            }
        }
    }

    @Test
    fun replicasThatSyncInArbitraryPartsConverge() = runTest {
        checkAll(config(iterations = 200), Arb.long()) { seed ->
            val random = Random(seed)
            val ops = simulateOps(random, steps = 100)
            // Two replicas each receive an arbitrary overlapping part, then exchange full state.
            val left = CrdtTable().apply { applyAll(ops.filter { random.nextBoolean() }.shuffled(random)) }
            val right = CrdtTable().apply { applyAll(ops.filter { random.nextBoolean() }.shuffled(random)) }
            val missing = CrdtTable().apply { applyAll(ops) }
            left.mergeAll(right); left.mergeAll(missing)
            right.mergeAll(missing); right.mergeAll(left)
            assertEquals(tableOf(ops), left.snapshot(), "seed=$seed")
            assertEquals(left.snapshot(), right.snapshot(), "seed=$seed")
        }
    }

    @Test
    fun arbitraryEvenMalformedOpsStillConverge() = runTest {
        checkAll(config(iterations = 200), Arb.long()) { seed ->
            val random = Random(seed)
            val ops = List(60) { arbOp.sample(io.kotest.property.RandomSource.seeded(random.nextLong())).value }
            assertEquals(tableOf(ops), tableOf(ops.shuffled(random) + ops.shuffled(random).take(20)), "seed=$seed")
        }
    }
}
