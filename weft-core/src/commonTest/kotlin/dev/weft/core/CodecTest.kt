package dev.weft.core

import dev.weft.core.codec.WeftCodec
import dev.weft.core.codec.WeftFormatException
import dev.weft.core.codec.WireFormat
import dev.weft.core.protocol.LiveFrame
import dev.weft.core.protocol.PullResponse
import dev.weft.core.protocol.PushRequest
import dev.weft.core.protocol.PushResponse
import dev.weft.core.protocol.RejectReason
import dev.weft.core.protocol.RejectedOp
import dev.weft.core.protocol.SequencedOp
import io.kotest.property.Arb
import io.kotest.property.arbitrary.list
import io.kotest.property.checkAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class CodecTest {

    @Test
    fun opBatchesRoundTripInBothFormats() = runTest {
        checkAll(config(), Arb.list(arbOp, 0..30)) { ops ->
            for (format in WireFormat.entries) {
                assertEquals(ops, WeftCodec.decodeOps(WeftCodec.encodeOps(ops, format), format), format.name)
            }
        }
    }

    @Test
    fun singleOpsAndEntityStatesRoundTripInBothFormats() = runTest {
        checkAll(config(), arbOp, arbEntityState) { op, state ->
            for (format in WireFormat.entries) {
                assertEquals(op, WeftCodec.decodeOp(WeftCodec.encodeOp(op, format), format))
                assertEquals(state, WeftCodec.decodeState(WeftCodec.encodeState(state, format), format))
            }
        }
    }

    @Test
    fun protocolMessagesRoundTrip() = runTest {
        checkAll(config(iterations = 100), Arb.list(arbOp, 0..10)) { ops ->
            val sequenced = ops.mapIndexed { i, op -> SequencedOp(i + 1L, op) }
            val response = PushResponse(3, 1, listOf(RejectedOp(Hlc(1, 0, NodeId("a")), RejectReason.ClockDrift, "too far ahead")), 42)
            val frames: List<LiveFrame> = listOf(
                LiveFrame.Hello(node = NodeId("alice"), cursor = 7),
                LiveFrame.Push(9, ops),
                LiveFrame.Ack(9, response),
                LiveFrame.Ops(sequenced, 11),
                LiveFrame.Error("unauthorized", "bad token"),
            )
            for (format in WireFormat.entries) {
                for (frame in frames) {
                    assertEquals(frame, WeftCodec.decode(LiveFrame.serializer(), WeftCodec.encode(LiveFrame.serializer(), frame, format), format))
                }
                val push = PushRequest(node = NodeId("alice"), ops = ops)
                assertEquals(push, WeftCodec.decode(PushRequest.serializer(), WeftCodec.encode(PushRequest.serializer(), push, format), format))
                val pull = PullResponse(sequenced, 11, hasMore = true)
                assertEquals(pull, WeftCodec.decode(PullResponse.serializer(), WeftCodec.encode(PullResponse.serializer(), pull, format), format))
            }
        }
    }

    @Test
    fun jsonIsStableAndReadable() {
        val op = Ops.assign(Hlc(0x1930a3b4c5dL, 1, NodeId("alice")), EntityKey("cards", "c1"), "title", Value.Text("Hi"))
        assertEquals(
            """{"id":"01930a3b4c5d-0001-alice","c":"cards","e":"c1","ch":{"k":"set","f":"title","v":{"k":"t","value":"Hi"}}}""",
            WeftCodec.encodeOp(op, WireFormat.Json).decodeToString(),
        )
    }

    @Test
    fun cborIsSmallerThanJson() {
        val ops = List(200) { i -> Ops.assign(Hlc(1_000L + i, 0, NodeId("alice")), EntityKey("cards", "card-$i"), "title", Value.Text("Title $i")) }
        val json = WeftCodec.encodeOps(ops, WireFormat.Json).size
        val cbor = WeftCodec.encodeOps(ops, WireFormat.Cbor).size
        assertTrue(cbor < json, "cbor=$cbor json=$json")
    }

    @Test
    fun unknownFieldsFromANewerWriterAreIgnored() {
        val text = """{"v":1,"future":true,"o":[{"id":"00000000000a-0000-alice","c":"cards","e":"c1","extra":1,"ch":{"k":"del"}}]}"""
        assertEquals(listOf(Ops.delete(Hlc(10, 0, NodeId("alice")), EntityKey("cards", "c1"))), WeftCodec.decodeOps(text.encodeToByteArray(), WireFormat.Json))
    }

    @Test
    fun unsupportedVersionAndGarbageAreRejectedWithAClearError() {
        assertFailsWith<WeftFormatException> { WeftCodec.decodeOps("""{"v":2,"o":[]}""".encodeToByteArray(), WireFormat.Json) }
        assertFailsWith<WeftFormatException> { WeftCodec.decodeOps("not json".encodeToByteArray(), WireFormat.Json) }
        assertFailsWith<WeftFormatException> { WeftCodec.decodeOps(byteArrayOf(1, 2, 3), WireFormat.Cbor) }
        assertFailsWith<WeftFormatException> {
            WeftCodec.decodeOps("""{"v":1,"o":[{"id":"garbage","c":"c","e":"e","ch":{"k":"del"}}]}""".encodeToByteArray(), WireFormat.Json)
        }
    }

    @Test
    fun valuesHaveATotalOrderAndBytesCompareByContent() = runTest {
        checkAll(config(), arbValue, arbValue, arbValue) { a, b, c ->
            assertEquals(0, a.compareTo(a))
            assertEquals(a.compareTo(b) > 0, b.compareTo(a) < 0)
            if (a <= b && b <= c) assertTrue(a <= c, "transitive")
            if (a.compareTo(b) == 0) assertEquals(a, b)
        }
        assertEquals(Value.of(byteArrayOf(1, 2)), Value.of(byteArrayOf(1, 2)))
        assertTrue(Value.of(byteArrayOf(1, 2)) < Value.of(byteArrayOf(1, 3)))
        assertEquals(Value.Null, Value.of(null as String?))
        assertEquals(7L, Value.of(7).longOrNull)
    }

    @Test
    fun doublesKeepEveryBitInBothFormats() {
        val values = listOf(0.1, -8.913604396548093e307, Double.MIN_VALUE, Double.MAX_VALUE, -0.0, 1e-320, Double.NaN, Double.NEGATIVE_INFINITY, 1.0 / 3)
        for (value in values) {
            val op = Ops.assign(Hlc(1, 0, NodeId("a")), EntityKey("c", "e"), "f", Value.Real(value))
            for (format in WireFormat.entries) {
                val back = (WeftCodec.decodeOp(WeftCodec.encodeOp(op, format), format).change as Change.Assign).value as Value.Real
                assertEquals(value.toRawBits(), back.value.toRawBits(), "$value in $format")
            }
        }
        // A plain JSON number, as a person or another tool would write it, is still read.
        val plain = """{"id":"000000000001-0000-a","c":"c","e":"e","ch":{"k":"set","f":"f","v":{"k":"r","value":2.5}}}"""
        assertEquals(Value.Real(2.5), (WeftCodec.decodeOp(plain.encodeToByteArray(), WireFormat.Json).change as Change.Assign).value)
    }
}
