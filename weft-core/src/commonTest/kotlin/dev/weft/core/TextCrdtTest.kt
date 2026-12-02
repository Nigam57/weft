package dev.weft.core

import dev.weft.core.crdt.TextCrdt
import dev.weft.core.crdt.TextId
import dev.weft.core.crdt.TextSpan
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class TextCrdtTest {
    private val alice = NodeId("alice")
    private val bob = NodeId("bob")
    private val key = EntityKey("cards", "card-1")

    private fun at(wall: Long, node: NodeId) = Hlc(wall, 0, node)

    /** One device editing through [Ops], with its own clock. */
    private inner class Device(node: NodeId, var wall: Long = 1_000L) {
        val clock = HlcClock(node, { wall }, maxDriftMillis = Long.MAX_VALUE / 2)
        var state = EntityState.Empty
        val sent = ArrayList<Op>()

        val text get() = state.text("notes")

        fun type(newText: String): List<Op> {
            val ops = Ops.editText(key, "notes", newText, state) { clock.now() }
            ops.forEach { state = state.apply(it) }
            sent += ops
            return ops
        }

        fun receive(ops: List<Op>) = ops.forEach { clock.observe(it.id); state = state.apply(it) }
    }

    @Test
    fun aTextBoxEditBecomesTheSmallestChange() {
        val device = Device(alice)
        device.type("Buy milk")
        assertEquals("Buy milk", device.text)

        val ops = device.type("Buy oat milk")
        assertEquals("Buy oat milk", device.text)
        assertEquals(listOf<Change>(Change.TextInsert("notes", device.sent[0].let { TextId(it.id, 3) }, "oat ")), ops.map { it.change })

        val removal = device.type("Buy milk").single().change as Change.TextRemove
        assertEquals(4, removal.spans.sumOf { it.length })
        assertEquals("Buy milk", device.text)

        assertTrue(device.type("Buy milk").isEmpty(), "an unchanged text produces no ops")
        device.type("")
        assertEquals("", device.text)
    }

    @Test
    fun concurrentEditsToDifferentPartsAreBothKept() {
        val phone = Device(alice)
        val laptop = Device(bob)
        laptop.receive(phone.type("Ship the release on Friday"))

        val fromPhone = phone.type("Ship the beta release on Friday")
        val fromLaptop = laptop.type("Ship the release on Monday")
        phone.receive(fromLaptop)
        laptop.receive(fromPhone)

        assertEquals("Ship the beta release on Monday", phone.text)
        assertEquals(phone.state, laptop.state)
    }

    @Test
    fun runsTypedAtTheSamePlaceAreNotInterleaved() {
        val phone = Device(alice)
        val laptop = Device(bob, wall = 1_005L)
        laptop.receive(phone.type("[]"))

        // Each device types its word one character at a time, as a keyboard would.
        val fromPhone = "one".indices.flatMap { phone.type("[" + "one".take(it + 1) + "]") }
        val fromLaptop = "two".indices.flatMap { laptop.type("[" + "two".take(it + 1) + "]") }
        phone.receive(fromLaptop)
        laptop.receive(fromPhone)

        assertEquals(phone.text, laptop.text)
        assertTrue(phone.text == "[twoone]" || phone.text == "[onetwo]", "got ${phone.text}")
    }

    @Test
    fun textTypedIntoARangeThatSomeoneElseDeletedSurvives() {
        val phone = Device(alice)
        val laptop = Device(bob)
        laptop.receive(phone.type("Hello cruel world"))

        val fromPhone = phone.type("Hello world")
        val fromLaptop = laptop.type("Hello cruel, cruel world")
        phone.receive(fromLaptop)
        laptop.receive(fromPhone)

        assertEquals(phone.text, laptop.text)
        assertTrue(", cruel" in phone.text || "cruel, " in phone.text, "the insert was lost: ${phone.text}")
    }

    @Test
    fun deletingTheSameTextTwiceDeletesItOnce() {
        val phone = Device(alice)
        val laptop = Device(bob)
        laptop.receive(phone.type("abc"))
        val a = phone.type("ac")
        val b = laptop.type("ac")
        phone.receive(b)
        laptop.receive(a)
        assertEquals("ac", phone.text)
        assertEquals("ac", laptop.text)
    }

    @Test
    fun aRunWhoseAnchorHasNotArrivedIsHiddenUntilItDoes() {
        val first = TextCrdt.insertDelta(at(1, alice), null, "Hello")
        val second = TextCrdt.insertDelta(at(2, alice), TextId(at(1, alice), 4), " world")
        val removal = TextCrdt.removeDelta(listOf(TextSpan(at(1, alice), 0, 1)))

        val late = TextCrdt.Empty.merge(second).merge(removal)
        assertEquals("", late.text)
        assertEquals("ello world", late.merge(first).text)
    }

    @Test
    fun malformedAnchorsAndCyclesAreIgnored() {
        val text = TextCrdt.Empty
            .merge(TextCrdt.insertDelta(at(1, alice), null, "ok"))
            .merge(TextCrdt.insertDelta(at(2, alice), TextId(at(1, alice), 7), "beyond the end"))
            .merge(TextCrdt.insertDelta(at(3, alice), TextId(at(3, alice), 0), "anchored to itself"))
            .merge(TextCrdt.insertDelta(at(4, alice), TextId(at(5, alice), 0), "cycle"))
            .merge(TextCrdt.insertDelta(at(5, alice), TextId(at(4, alice), 0), "cycle"))
            .merge(TextCrdt.removeDelta(listOf(TextSpan(at(1, alice), -5, 2), TextSpan(at(1, alice), 9, Int.MAX_VALUE))))
        assertEquals("ok", text.text)
    }

    @Test
    fun surrogatePairsAreNeverSplit() {
        val device = Device(alice)
        val grin = "😀"
        val wink = "😉"
        device.type("a${grin}b")
        val ops = device.type("a${wink}b")
        assertEquals("a${wink}b", device.text)
        assertEquals(wink, ops.filter { it.change is Change.TextInsert }.joinToString("") { (it.change as Change.TextInsert).text })
        assertEquals(2, (ops.first().change as Change.TextRemove).spans.sumOf { it.length })
    }

    @Test
    fun aSingleEditorSeesExactlyWhatWasTyped() = runTest {
        checkAll(config(200), Arb.long()) { seed ->
            val random = Random(seed)
            val device = Device(alice)
            var model = ""
            repeat(40) {
                val from = random.nextInt(model.length + 1)
                val until = from + random.nextInt(model.length - from + 1).coerceAtMost(4)
                model = model.substring(0, from) + WORDS[random.nextInt(WORDS.size)].take(random.nextInt(4)) + model.substring(until)
                device.type(model)
                assertEquals(model, device.text)
            }
        }
    }

    @Test
    fun positionsMapBackToTheSameCharacters() {
        var text = TextCrdt.Empty.insert(at(1, alice), 0, "hello").insert(at(2, bob), 5, " world").insert(at(3, alice), 5, ",")
        assertEquals("hello, world", text.text)
        assertEquals(TextId(at(3, alice), 0), text.idAt(5))
        assertEquals(listOf(TextSpan(at(1, alice), 3, 2), TextSpan(at(3, alice), 0, 1), TextSpan(at(2, bob), 0, 2)), text.spans(3, 5))
        text = text.remove(3, 5)
        assertEquals("helorld", text.text)
        assertEquals(7, text.length)
    }

    private val arbText: Arb<TextCrdt> = arbitrary {
        var state = EntityState.Empty
        repeat(Arb.int(0..12).bind()) {
            val op = arbOp.bind()
            if (op.change is Change.TextInsert || op.change is Change.TextRemove) state = state.apply(op.copy(entity = "x"))
        }
        state.texts["notes"] ?: TextCrdt.Empty
    }

    @Test
    fun mergeIsASemilatticeJoin() = runTest {
        checkAll(config(), arbText, arbText, arbText) { a, b, c ->
            assertEquals(a.merge(b), b.merge(a), "commutative")
            assertEquals(a.merge(b).merge(c), a.merge(b.merge(c)), "associative")
            assertEquals(a, a.merge(a), "idempotent")
            assertEquals(a.merge(b).text, b.merge(a).text)
        }
    }

    @Test
    fun replicasConvergeWhateverOrderEditsArriveIn() = runTest {
        checkAll(config(150), Arb.long()) { seed ->
            val random = Random(seed)
            val devices = listOf(Device(alice), Device(bob, wall = 1_003L), Device(NodeId("carol"), wall = 990L))
            repeat(30) {
                val device = devices[random.nextInt(devices.size)]
                if (random.nextInt(3) == 0) {
                    // Receive a random handful of other devices' ops, possibly out of order and again.
                    val others = devices.filter { it !== device }.flatMap { it.sent }
                    if (others.isNotEmpty()) device.receive(List(1 + random.nextInt(4)) { others[random.nextInt(others.size)] })
                } else {
                    val old = device.text
                    val from = random.nextInt(old.length + 1)
                    val until = from + random.nextInt(old.length - from + 1).coerceAtMost(3)
                    device.type(old.substring(0, from) + WORDS[random.nextInt(WORDS.size)] + old.substring(until))
                }
            }
            val all = devices.flatMap { it.sent }
            val expected = all.fold(EntityState.Empty) { state, op -> state.apply(op) }
            for (device in devices) {
                device.receive(all.shuffled(random))
                assertEquals(expected, device.state)
                assertEquals(expected.text("notes"), device.text)
            }
        }
    }
}
