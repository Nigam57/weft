package dev.weft.core

import io.kotest.property.checkAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class HlcTest {
    private val node = NodeId("alice")

    @Test
    fun packedFormRoundTrips() = runTest {
        checkAll(config(), arbWideHlc) { hlc -> assertEquals(hlc, Hlc.parse(hlc.toString())) }
    }

    @Test
    fun packedFormOfOneNodeSortsLikeTheTimestamp() = runTest {
        checkAll(config(), arbWideHlc, arbWideHlc) { a, b ->
            val sameNode = b.copy(node = a.node)
            assertEquals(a.compareTo(sameNode).sign(), a.toString().compareTo(sameNode.toString()).sign())
        }
    }

    @Test
    fun orderIsWallThenCounterThenNode() {
        val base = Hlc(10, 5, NodeId("m"))
        assertTrue(base < Hlc(11, 0, NodeId("a")))
        assertTrue(base < Hlc(10, 6, NodeId("a")))
        assertTrue(base < Hlc(10, 5, NodeId("n")))
        assertEquals(0, base.compareTo(Hlc(10, 5, NodeId("m"))))
    }

    @Test
    fun malformedTextIsRejected() {
        for (text in listOf("", "nonsense", "00000000000a-0001", "00000000000a-0001-", "00000000000A-0001-n", "00000000000a_0001-n", "00000000000a-0001-bad node")) {
            assertNull(Hlc.parseOrNull(text), "should reject '$text'")
        }
        assertFailsWith<IllegalArgumentException> { Hlc.parse("x") }
    }

    @Test
    fun timestampsStrictlyIncreaseWhenTheWallClockStallsOrGoesBack() {
        var wall = 5_000L
        val clock = HlcClock(node, { wall })
        var previous = clock.now()
        val script = listOf(0L, 0L, -3_000L, 0L, 1L, -1L, 0L, 10L, -10_000L, 0L)
        for (step in script) {
            wall += step
            val next = clock.now()
            assertTrue(next > previous, "$next should be after $previous")
            previous = next
        }
    }

    @Test
    fun followsPhysicalTimeWhenItAdvances() {
        var wall = 5_000L
        val clock = HlcClock(node, { wall })
        clock.now()
        wall = 6_000L
        assertEquals(Hlc(6_000L, 0, node), clock.now())
    }

    @Test
    fun localTimestampsAfterObserveAreGreaterThanTheRemoteOne() = runTest {
        checkAll(config(), arbHlc) { remote ->
            val clock = HlcClock(node, { 1_010L })
            clock.now()
            clock.observe(remote)
            assertTrue(clock.now() > remote)
        }
    }

    @Test
    fun observeNeverMovesTheClockBackwards() = runTest {
        checkAll(config(), arbHlc, arbHlc) { first, second ->
            val clock = HlcClock(node, { 1_000L })
            clock.observe(first)
            val before = clock.last
            clock.observe(second)
            assertTrue(clock.last >= before)
        }
    }

    @Test
    fun remoteTimestampTooFarAheadIsRejectedAndLeavesTheClockUntouched() {
        val clock = HlcClock(node, { 100_000L }, maxDriftMillis = 60_000L)
        val before = clock.now()
        val future = Hlc(100_000L + 60_001L, 0, NodeId("mallory"))
        val error = assertFailsWith<ClockDriftException> { clock.observe(future) }
        assertEquals(future, error.remote)
        assertEquals(before, clock.last)
        assertTrue(!clock.accepts(future))

        val justInside = Hlc(100_000L + 60_000L, 0, NodeId("bob"))
        assertTrue(clock.accepts(justInside))
        clock.observe(justInside)
        assertTrue(clock.now() > justInside)
    }

    @Test
    fun counterOverflowBorrowsFromTheNextMillisecond() {
        val clock = HlcClock(node, { 1_000L }, initial = Hlc(1_000L, Hlc.MAX_COUNTER - 1, node))
        assertEquals(Hlc(1_000L, Hlc.MAX_COUNTER, node), clock.now())
        assertEquals(Hlc(1_001L, 0, node), clock.now())
    }

    @Test
    fun restartWithInitialStaysMonotonicEvenIfTheWallClockWasSetBack() {
        val last = Hlc(9_000L, 7, node)
        val clock = HlcClock(node, { 2_000L }, initial = last)
        assertTrue(clock.now() > last)
    }

    @Test
    fun nodeIdValidation() {
        assertTrue(NodeId.isValid("a-b_C9"))
        assertTrue(!NodeId.isValid(""))
        assertTrue(!NodeId.isValid("has space"))
        assertTrue(!NodeId.isValid("x".repeat(65)))
        assertFailsWith<IllegalArgumentException> { NodeId("a:b") }
        val random = NodeId.random()
        assertEquals(16, random.value.length)
    }

    private fun Int.sign(): Int = if (this < 0) -1 else if (this > 0) 1 else 0
}
