package dev.weft.core

import dev.weft.core.crdt.LwwRegister
import dev.weft.core.crdt.OrSet
import dev.weft.core.crdt.PnCounter
import dev.weft.core.crdt.TextId
import dev.weft.core.crdt.TextSpan
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.Codepoint
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.arbitrary.az
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.double
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.string
import kotlin.random.Random

/** Fixed seed so a failing property run reproduces exactly; override per test when exploring. */
internal fun config(iterations: Int = 300, seed: Long = 0x5EED_CAFE) = PropTestConfig(seed = seed, iterations = iterations)

internal val NODES = listOf("alice", "bob", "carol", "dave").map(::NodeId)
internal val FIELDS = listOf("title", "done", "position")
internal val COUNTERS = listOf("votes", "stock")
internal val SETS = listOf("labels", "assignees")
internal val TEXTS = listOf("notes", "body")
internal val MULTI = listOf("status", "owner")
internal val ELEMENTS = listOf("red", "green", "blue", "urgent").map { Value.Text(it) }
internal val WORDS = listOf("a", "bc", "def", " ", "xyz!")
internal val KEYS = listOf("card-1", "card-2", "card-3").map { EntityKey("cards", it) }

internal val arbNode: Arb<NodeId> = Arb.element(NODES)

/** Timestamps drawn from a deliberately tiny space so that collisions and near-ties are common. */
internal val arbHlc: Arb<Hlc> = arbitrary {
    Hlc(Arb.long(1_000L..1_020L).bind(), Arb.int(0..3).bind(), arbNode.bind())
}

internal val arbWideHlc: Arb<Hlc> = arbitrary {
    Hlc(Arb.long(0L..Hlc.MAX_WALL_MILLIS).bind(), Arb.int(0..Hlc.MAX_COUNTER).bind(), arbNode.bind())
}

internal val arbValue: Arb<Value> = arbitrary {
    when (Arb.int(0..5).bind()) {
        0 -> Value.Null
        1 -> Value.Bool(Arb.boolean().bind())
        2 -> Value.Int64(Arb.long().bind())
        3 -> Value.Real(Arb.double().bind())
        4 -> Value.Text(Arb.string(0..12).bind())
        else -> Value.of(Arb.string(0..8).bind().encodeToByteArray())
    }
}

internal val arbRegister: Arb<LwwRegister> = arbitrary { LwwRegister(arbValue.bind(), arbHlc.bind()) }

internal val arbCounter: Arb<PnCounter> = arbitrary {
    var counter = PnCounter.Zero
    repeat(Arb.int(0..6).bind()) { counter = counter.plus(arbNode.bind(), Arb.long(-50L..50L).bind()) }
    counter
}

internal val arbOrSet: Arb<OrSet> = arbitrary {
    var set = OrSet.Empty
    repeat(Arb.int(0..8).bind()) {
        val element = Arb.element(ELEMENTS).bind()
        set = if (Arb.int(0..3).bind() == 0) set.remove(element) else set.add(element, arbHlc.bind())
    }
    set
}

internal val arbMvRegister: Arb<dev.weft.core.crdt.MvRegister> = arbitrary {
    var register = dev.weft.core.crdt.MvRegister.Empty
    repeat(Arb.int(0..6).bind()) {
        val value = Arb.element(ELEMENTS).bind()
        // Sometimes a proper write, sometimes one that saw nothing or names tags at random.
        register = when (Arb.int(0..2).bind()) {
            0 -> register.assign(value, arbHlc.bind())
            1 -> register.merge(dev.weft.core.crdt.MvRegister.assignDelta(value, arbHlc.bind(), emptyList()))
            else -> register.merge(dev.weft.core.crdt.MvRegister.assignDelta(value, arbHlc.bind(), List(Arb.int(0..2).bind()) { arbHlc.bind() }))
        }
    }
    register
}

/** An arbitrary op. Tags and totals are random, so this also covers states no honest replica would produce. */
internal val arbOp: Arb<Op> = arbitrary {
    val key = Arb.element(KEYS).bind()
    val id = arbHlc.bind()
    val change: Change = when (Arb.int(0..15).bind()) {
        14, 15 -> Change.MvAssign(Arb.element(MULTI).bind(), Arb.element(ELEMENTS).bind(), List(Arb.int(0..3).bind()) { arbHlc.bind() })
        // Numbers are drawn from a tiny space, so forged inserts overlap and contradict each other.
        10, 11 -> Change.TextInsert(
            Arb.element(TEXTS).bind(),
            Arb.long(-1L..8L).bind(),
            if (Arb.int(0..3).bind() == 0) null else TextId(arbNode.bind(), Arb.long(-1L..9L).bind()),
            Arb.string(0..4, Codepoint.az()).bind(),
        )
        12 -> Change.TextRemove(
            Arb.element(TEXTS).bind(),
            List(Arb.int(0..3).bind()) { TextSpan(arbNode.bind(), Arb.long(-1L..9L).bind(), Arb.int(-1..4).bind()) },
        )
        0 -> Change.Delete
        1 -> Change.Restore
        2, 3 -> Change.CounterTotals(Arb.element(COUNTERS).bind(), Arb.long(0L..40L).bind(), Arb.long(0L..40L).bind())
        4, 5 -> Change.SetAdd(Arb.element(SETS).bind(), Arb.element(ELEMENTS).bind())
        6 -> Change.SetRemove(Arb.element(SETS).bind(), List(Arb.int(0..3).bind()) { arbHlc.bind() })
        else -> Change.Assign(Arb.element(FIELDS).bind(), arbValue.bind())
    }
    Op(id, key.collection, key.entity, change)
}

internal val arbEntityState: Arb<EntityState> = arbitrary {
    var state = EntityState.Empty
    repeat(Arb.int(0..10).bind()) { state = state.apply(arbOp.bind()) }
    state
}

/**
 * Simulates honest replicas editing the same data with imperfect communication, and returns every
 * op they produced. Each replica stamps ops with its own clock, applies its own ops immediately,
 * and now and then receives an arbitrary subset of the others' ops, in arbitrary order.
 */
internal fun simulateOps(random: Random, steps: Int, nodes: List<NodeId> = NODES): List<Op> {
    var wall = 1_000L
    val clocks = nodes.associateWith { HlcClock(it, { wall }, maxDriftMillis = Long.MAX_VALUE / 2) }
    val tables = nodes.associateWith { CrdtTable() }
    val all = ArrayList<Op>()
    repeat(steps) {
        if (random.nextInt(3) == 0) wall += random.nextInt(5)
        val node = nodes[random.nextInt(nodes.size)]
        val clock = clocks.getValue(node)
        val table = tables.getValue(node)
        if (all.isNotEmpty() && random.nextInt(4) == 0) {
            repeat(1 + random.nextInt(4)) {
                val incoming = all[random.nextInt(all.size)]
                clock.observe(incoming.id)
                table.apply(incoming)
            }
            return@repeat
        }
        val key = KEYS[random.nextInt(KEYS.size)]
        val current = table[key]
        val op: Op? = when (random.nextInt(18)) {
            16, 17 -> Ops.assignKeepingConflicts(clock.now(), key, MULTI[random.nextInt(MULTI.size)], ELEMENTS[random.nextInt(ELEMENTS.size)], current)
            12, 13, 14 -> {
                val field = TEXTS[random.nextInt(TEXTS.size)]
                val length = current?.text(field)?.length ?: 0
                Ops.insertText(clock.now(), key, field, random.nextInt(length + 1), WORDS[random.nextInt(WORDS.size)], current)
            }
            15 -> {
                val field = TEXTS[random.nextInt(TEXTS.size)]
                val length = current?.text(field)?.length ?: 0
                val from = random.nextInt(length + 1)
                Ops.deleteText(clock.now(), key, field, from, random.nextInt(length - from + 1), current)
            }
            0 -> Ops.delete(clock.now(), key)
            1 -> Ops.restore(clock.now(), key)
            2, 3, 4 -> Ops.increment(clock.now(), key, COUNTERS[random.nextInt(COUNTERS.size)], random.nextLong(-5, 6), current)
            5, 6 -> Ops.add(clock.now(), key, SETS[random.nextInt(SETS.size)], ELEMENTS[random.nextInt(ELEMENTS.size)])
            7 -> Ops.remove(clock.now(), key, SETS[random.nextInt(SETS.size)], ELEMENTS[random.nextInt(ELEMENTS.size)], current)
            else -> Ops.assign(clock.now(), key, FIELDS[random.nextInt(FIELDS.size)], Value.Int64(random.nextLong(0, 100)))
        }
        if (op != null) {
            table.apply(op)
            all += op
        }
    }
    return all
}

internal fun tableOf(ops: Iterable<Op>): Map<EntityKey, EntityState> = CrdtTable().apply { applyAll(ops) }.snapshot()
