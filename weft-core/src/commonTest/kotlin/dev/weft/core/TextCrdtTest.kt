package dev.weft.core

import dev.weft.core.crdt.TextCrdt
import dev.weft.core.crdt.TextId
import dev.weft.core.crdt.TextRun
import dev.weft.core.codec.WeftCodec
import dev.weft.core.codec.WireFormat
import dev.weft.core.crdt.TextSpan
import io.kotest.property.Arb
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class TextCrdtTest {
    private val alice = NodeId("alice")
    private val bob = NodeId("bob")
    private val key = EntityKey("cards", "card-1")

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

    /**
     * The definition the real implementation is checked against: every character on its own,
     * no runs, no caching. Slow and obviously right.
     */
    private class Model {
        private class Cell(val after: TextId?, val char: Char)
        private val cells = HashMap<TextId, ArrayList<Cell>>()
        private val gone = HashSet<TextId>()

        fun apply(op: Op) {
            when (val change = op.change) {
                is Change.TextInsert -> {
                    if (change.text.isEmpty() || change.start < 0 || change.start > TextCrdt.MAX_SEQ - change.text.length) return
                    change.text.forEachIndexed { i, char ->
                        val id = TextId(op.origin, change.start + i)
                        cells.getOrPut(id) { ArrayList() } += Cell(if (i == 0) change.after else TextId(op.origin, id.seq - 1), char)
                    }
                }
                is Change.TextRemove -> for (span in change.spans) {
                    for (i in 0 until span.length) if (span.start + i >= 0) gone += TextId(span.node, span.start + i)
                }
                else -> Unit
            }
        }

        fun text(): String {
            // Forged ops can give one id two meanings: the greater anchor wins, then the greater character.
            val anchorOrder = Comparator<TextId?> { a, b -> if (a == b) 0 else if (a == null) -1 else if (b == null) 1 else a.compareTo(b) }
            val chosen = cells.mapValues { (id, candidates) ->
                candidates.sortedWith { x, y ->
                    val byAnchor = anchorOrder.compare(x.after, y.after)
                    if (byAnchor != 0) byAnchor else if (id in gone) 0 else x.char.compareTo(y.char)
                }.last()
            }
            val children = HashMap<TextId?, ArrayList<TextId>>()
            for ((id, cell) in chosen) children.getOrPut(cell.after) { ArrayList() } += id
            val out = StringBuilder()
            fun walk(parent: TextId?) {
                for (id in children[parent].orEmpty().sortedDescending()) {
                    if (id !in gone) out.append(chosen.getValue(id).char)
                    walk(id)
                }
            }
            walk(null)
            return out.toString()
        }
    }

    @Test
    fun aTextBoxEditBecomesTheSmallestChange() {
        val device = Device(alice)
        device.type("Buy milk")
        assertEquals("Buy milk", device.text)

        val ops = device.type("Buy oat milk")
        assertEquals("Buy oat milk", device.text)
        assertEquals(listOf<Change>(Change.TextInsert("notes", 8, TextId(alice, 3), "oat ")), ops.map { it.change })

        val removal = device.type("Buy milk").single().change as Change.TextRemove
        assertEquals(listOf(TextSpan(alice, 8, 4)), removal.spans)
        assertEquals("Buy milk", device.text)

        assertTrue(device.type("Buy milk").isEmpty(), "an unchanged text produces no ops")
        device.type("")
        assertEquals("", device.text)
    }

    @Test
    fun textTypedInSequenceIsStoredAsOneRun() {
        val device = Device(alice)
        val sentence = "The quick brown fox jumps over the lazy dog"
        for (i in 1..sentence.length) device.type(sentence.take(i))
        assertEquals(sentence, device.text)
        assertEquals(sentence.length, device.sent.size, "one op per keystroke")
        val text = device.state.texts.getValue("notes")
        assertEquals(mapOf(alice to listOf(TextRun(0, sentence.length, sentence, null))), text.runs)

        // Whatever order the keystrokes arrive in, and however often, the state is the same.
        val shuffled = (device.sent + device.sent).shuffled(Random(3)).fold(EntityState.Empty) { state, op -> state.apply(op) }
        assertEquals(device.state.texts, shuffled.texts)
    }

    @Test
    fun keystrokesThatContinueEachOtherSquashIntoOneOpWithTheSameEffect() = runTest {
        checkAll(config(200), Arb.long()) { seed ->
            val random = Random(seed)
            val device = Device(alice)
            var model = ""
            repeat(30) {
                // Mostly typing at the end, sometimes a correction somewhere else.
                model = if (random.nextInt(5) == 0 && model.isNotEmpty()) {
                    val at = random.nextInt(model.length)
                    model.removeRange(at, (at + 1 + random.nextInt(2)).coerceAtMost(model.length))
                } else {
                    model + WORDS[random.nextInt(WORDS.size)]
                }
                device.type(model)
            }
            val squashed = ArrayList<Op>()
            for (op in device.sent) {
                val combined = squashed.lastOrNull()?.let { Ops.squash(it, op) }
                if (combined != null) squashed[squashed.lastIndex] = combined else squashed += op
            }
            assertTrue(squashed.size <= device.sent.size)
            val replayed = squashed.shuffled(random).fold(EntityState.Empty) { state, op -> state.apply(op) }
            assertEquals(device.state, replayed, "fewer ops, same state")
            // A replica that already merged some of the original ops gets the same result from the squashed ones.
            val mixed = (device.sent.take(device.sent.size / 2) + squashed).shuffled(random).fold(EntityState.Empty) { state, op -> state.apply(op) }
            assertEquals(device.state, mixed)
        }
    }

    @Test
    fun onlyOpsThatReallyContinueEachOtherAreSquashed() {
        val device = Device(alice)
        val (a) = device.type("ab")
        val (b) = device.type("abc")
        assertEquals(Change.TextInsert("notes", 0, null, "abc"), Ops.squash(a, b)?.change)
        assertEquals(b.id, Ops.squash(a, b)?.id)
        assertEquals(null, Ops.squash(b, a), "only in the order they were made")
        val (c) = device.type("xabc")
        assertEquals(null, Ops.squash(b, c), "typed somewhere else")
        val (d) = device.type("xab")
        val (e) = device.type("xa")
        assertEquals(listOf(TextSpan(alice, 1, 2)), (Ops.squash(d, e)?.change as Change.TextRemove).spans.sortedBy { it.start }.let { spans ->
            // c then b were removed: numbers 2 and 1.
            listOf(TextSpan(alice, spans.first().start, spans.sumOf { it.length }))
        })
        assertEquals(null, Ops.squash(c, d), "an insert and a removal stay two ops")
        val other = Ops.insertText(device.clock.now(), EntityKey("cards", "other"), "notes", 0, "z", null)
        assertEquals(null, Ops.squash(e, other), "different entities")
        val title = Ops.assign(device.clock.now(), key, "title", Value.Text("t"))
        assertEquals(null, Ops.squash(title, Ops.assign(device.clock.now(), key, "title", Value.Text("u"))), "other kinds of op are left alone")
    }

    @Test
    fun theContentOfDeletedTextIsNotKept() {
        val device = Device(alice)
        device.type("Dear diary, a secret. The end.")
        device.type("Dear diary, The end.")
        val text = device.state.texts.getValue("notes")
        assertEquals(listOf(TextRun(0, 30, "Dear diary, The end.", null)), text.runs[alice])
        assertEquals(mapOf(alice to listOf(12L, 22L)), text.removed)
        assertTrue("secret" !in WeftCodec.encodeState(device.state, WireFormat.Json).decodeToString())

        // A replica that learns of the delete before the text never holds the deleted content either.
        val late = device.sent.reversed().fold(EntityState.Empty) { state, op -> state.apply(op) }
        assertEquals(device.state.texts, late.texts)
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
        val first = TextCrdt.insertDelta(alice, 0, null, "Hello")
        val second = TextCrdt.insertDelta(bob, 5, TextId(alice, 4), " world")
        val removal = TextCrdt.removeDelta(listOf(TextSpan(alice, 0, 1)))

        val late = TextCrdt.Empty.merge(second).merge(removal)
        assertEquals("", late.text)
        assertEquals("ello world", late.merge(first).text)
    }

    @Test
    fun aRunWaitingForACharacterNumberedAboveItselfAppearsWhenThatCharacterIsTyped() {
        // No honest replica anchors to a higher number than its own, but the text must still be
        // the same whether it is kept up to date edit by edit or read from scratch.
        var text = TextCrdt.Empty.merge(TextCrdt.insertDelta(alice, 0, null, "hello"))
            .merge(TextCrdt.insertDelta(bob, 0, TextId(alice, 5), "x"))
        assertEquals("hello", text.text)
        text = text.merge(TextCrdt.insertDelta(alice, 5, TextId(alice, 4), "!"))
        assertEquals("hello!x", text.text)
        assertEquals("hello!x", text.copy().text)
    }

    @Test
    fun malformedAnchorsAndCyclesAreIgnored() {
        val carol = NodeId("carol")
        val text = TextCrdt.Empty
            .merge(TextCrdt.insertDelta(alice, 0, null, "ok"))
            .merge(TextCrdt.insertDelta(alice, 10, TextId(alice, 7), "nothing there"))
            .merge(TextCrdt.insertDelta(bob, 0, TextId(bob, 0), "anchored to itself"))
            .merge(TextCrdt.insertDelta(carol, 0, TextId(carol, 50), "cycle"))
            .merge(TextCrdt.insertDelta(carol, 50, TextId(carol, 0), "cycle"))
            .merge(TextCrdt.insertDelta(alice, -4, null, "negative"))
            .merge(TextCrdt.insertDelta(alice, Long.MAX_VALUE - 2, null, "overflow"))
            .merge(TextCrdt.removeDelta(listOf(TextSpan(alice, -5, 2), TextSpan(alice, 900, Int.MAX_VALUE), TextSpan(alice, Long.MAX_VALUE, 5))))
        assertEquals("ok", text.text)
        assertEquals("ok", text.copy().text)
        assertEquals("ok!", text.insert(alice, 2, "!").text)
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
            val text = device.state.texts["notes"] ?: TextCrdt.Empty
            assertEquals(model, text.copy().text, "the text kept up to date edit by edit equals the text read from scratch")
        }
    }

    @Test
    fun positionsMapBackToTheSameCharacters() {
        var text = TextCrdt.Empty.insert(alice, 0, "hello").insert(bob, 5, " world").insert(alice, 5, ",")
        assertEquals("hello, world", text.text)
        assertEquals(TextId(alice, 11), text.idAt(5))
        assertEquals(null, text.anchorFor(0))
        assertEquals(TextId(bob, 10), text.anchorFor(12))
        assertEquals(listOf(TextSpan(alice, 3, 2), TextSpan(alice, 11, 1), TextSpan(bob, 5, 2)), text.spans(3, 5))
        assertEquals(12L, text.nextSeq)
        text = text.remove(3, 5)
        assertEquals("helorld", text.text)
        assertEquals(7, text.length)
        assertEquals("helorld", text.copy().text)
        assertSame(text, text.merge(TextCrdt.removeDelta(listOf(TextSpan(alice, 3, 2)))), "merging what is already known changes nothing")
    }

    /** Text states built from arbitrary ops, forged ones included. */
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
        checkAll(config(600), arbText, arbText, arbText) { a, b, c ->
            assertEquals(a.merge(b), b.merge(a), "commutative")
            assertEquals(a.merge(b).merge(c), a.merge(b.merge(c)), "associative")
            assertEquals(a, a.merge(a), "idempotent")
            assertEquals(a.merge(b), a.merge(b).merge(b), "absorbing")
            assertEquals(a.merge(b).text, b.merge(a).text)
        }
    }

    private val arbTextOps: Arb<List<Op>> = Arb.list(arbOp, 0..40).let { ops ->
        arbitrary { ops.bind().filter { (it.change as? Change.TextInsert)?.field == "notes" || (it.change as? Change.TextRemove)?.field == "notes" } }
    }

    @Test
    fun forgedAndContradictoryOpsStillGiveTheTextTheDefinitionSays() = runTest {
        checkAll(config(600), arbTextOps, Arb.long()) { ops, seed ->
            val model = Model()
            ops.forEach(model::apply)
            val expected = model.text()

            var warm = TextCrdt.Empty
            var cold = TextCrdt.Empty
            for (op in ops.shuffled(Random(seed))) {
                val delta = op.toDelta().texts["notes"] ?: TextCrdt.Empty
                warm = warm.merge(delta)
                warm.text // keeps the incremental path in play
                cold = cold.merge(delta)
            }
            assertEquals(expected, cold.text, "read from scratch")
            assertEquals(expected, warm.text, "kept up to date op by op")
            assertEquals(cold, warm)
        }
    }

    @Test
    fun replicasConvergeWhateverOrderEditsArriveIn() = runTest {
        checkAll(config(150), Arb.long()) { seed ->
            val random = Random(seed)
            val devices = listOf(Device(alice), Device(bob, wall = 1_003L), Device(NodeId("carol"), wall = 990L))
            repeat(40) {
                val device = devices[random.nextInt(devices.size)]
                if (random.nextInt(3) == 0) {
                    // Receive a random handful of other devices' ops, possibly out of order and again.
                    val others = devices.filter { it !== device }.flatMap { it.sent }
                    if (others.isNotEmpty()) device.receive(List(1 + random.nextInt(4)) { others[random.nextInt(others.size)] })
                } else {
                    val old = device.text
                    val from = random.nextInt(old.length + 1)
                    val until = from + random.nextInt(old.length - from + 1).coerceAtMost(3)
                    val typed = old.substring(0, from) + WORDS[random.nextInt(WORDS.size)] + old.substring(until)
                    device.type(typed)
                    assertEquals(typed, device.text, "a device always sees its own edit")
                }
            }
            val all = devices.flatMap { it.sent }
            val model = Model()
            all.forEach(model::apply)
            val expected = all.fold(EntityState.Empty) { state, op -> state.apply(op) }
            assertEquals(model.text(), expected.text("notes"))
            for (device in devices) {
                device.receive(all.shuffled(random))
                assertEquals(expected, device.state)
                assertEquals(expected.text("notes"), device.text)
                assertEquals(expected.text("notes"), device.state.texts["notes"]?.copy()?.text ?: "")
            }
        }
    }
}
