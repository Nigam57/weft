package dev.weft.core

import dev.weft.core.crdt.LwwRegister
import dev.weft.core.crdt.MvRegister
import dev.weft.core.crdt.OrSet
import dev.weft.core.crdt.PnCounter
import io.kotest.property.Arb
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.test.runTest

/**
 * Every CRDT's merge must be a semilattice join. These three laws are exactly what make the
 * result independent of delivery order (commutative, associative) and of duplicates (idempotent).
 */
class LatticeLawsTest {

    private suspend fun <T> laws(arb: Arb<T>, merge: (T, T) -> T) {
        checkAll(config(), arb, arb, arb) { a, b, c ->
            assertEquals(merge(a, b), merge(b, a), "commutative")
            assertEquals(merge(merge(a, b), c), merge(a, merge(b, c)), "associative")
            assertEquals(a, merge(a, a), "idempotent")
            assertEquals(merge(a, b), merge(merge(a, b), b), "absorbing: merging again changes nothing")
        }
    }

    @Test
    fun lwwRegister() = runTest { laws(arbRegister, LwwRegister::merge) }

    @Test
    fun pnCounter() = runTest { laws(arbCounter, PnCounter::merge) }

    @Test
    fun orSet() = runTest { laws(arbOrSet, OrSet::merge) }

    @Test
    fun mvRegister() = runTest { laws(arbMvRegister, MvRegister::merge) }

    @Test
    fun entityState() = runTest { laws(arbEntityState, EntityState::merge) }

    @Test
    fun applyingAnOpIsMergingItsDelta() = runTest {
        checkAll(config(), arbEntityState, arbOp) { state, op ->
            assertEquals(state.merge(op.toDelta()), state.apply(op))
        }
    }

    @Test
    fun opsCommuteAndAreIdempotent() = runTest {
        checkAll(config(), arbEntityState, arbOp, arbOp) { state, x, y ->
            assertEquals(state.apply(x).apply(y), state.apply(y).apply(x), "ops commute")
            assertEquals(state.apply(x), state.apply(x).apply(x), "an op applied twice equals once")
        }
    }

    @Test
    fun emptyIsTheIdentity() = runTest {
        checkAll(config(), arbEntityState, arbCounter, arbOrSet) { state, counter, set ->
            assertEquals(state, state.merge(EntityState.Empty))
            assertEquals(state, EntityState.Empty.merge(state))
            assertEquals(counter, counter.merge(PnCounter.Zero))
            assertEquals(set, set.merge(OrSet.Empty))
        }
    }
}
