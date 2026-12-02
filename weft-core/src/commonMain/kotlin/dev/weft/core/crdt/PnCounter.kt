package dev.weft.core.crdt

import dev.weft.core.NodeId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Positive-negative counter.
 *
 * Each replica owns two totals that only ever grow: everything it has added ([positive]) and
 * everything it has subtracted ([negative]). The counter's [value] is the sum of all positives
 * minus the sum of all negatives. Merging takes the larger total per replica, which is why a
 * redelivered or reordered update can never be counted twice, and why concurrent increments on
 * different devices all survive.
 */
@Serializable
public data class PnCounter(
    @SerialName("p") public val positive: Map<NodeId, Long> = emptyMap(),
    @SerialName("n") public val negative: Map<NodeId, Long> = emptyMap(),
) {
    /** The current count. */
    public val value: Long get() = positive.values.sum() - negative.values.sum()

    /** Pointwise maximum of the per-replica totals. Commutative, associative and idempotent. */
    public fun merge(other: PnCounter): PnCounter {
        if (other === this || other.isEmpty()) return this
        if (isEmpty()) return other
        return PnCounter(maxMerge(positive, other.positive), maxMerge(negative, other.negative))
    }

    /**
     * Returns this counter after [node] adds [delta] (which may be negative).
     * Only [node]'s own totals change.
     */
    public fun plus(node: NodeId, delta: Long): PnCounter = when {
        delta > 0 -> copy(positive = positive + (node to Math.addExact(positive[node] ?: 0L, delta)))
        delta < 0 -> copy(negative = negative + (node to Math.addExact(negative[node] ?: 0L, -delta)))
        else -> this
    }

    /** [node]'s grow-only total of additions. */
    public fun positiveOf(node: NodeId): Long = positive[node] ?: 0L

    /** [node]'s grow-only total of subtractions. */
    public fun negativeOf(node: NodeId): Long = negative[node] ?: 0L

    /** True if no replica has contributed anything. */
    public fun isEmpty(): Boolean = positive.isEmpty() && negative.isEmpty()

    public companion object {
        /** A counter at zero. */
        public val Zero: PnCounter = PnCounter()

        /** A counter holding only [node]'s totals. This is the delta an increment op carries. */
        public fun of(node: NodeId, positive: Long, negative: Long): PnCounter {
            require(positive >= 0 && negative >= 0) { "Counter totals must not be negative" }
            return PnCounter(
                if (positive == 0L) emptyMap() else mapOf(node to positive),
                if (negative == 0L) emptyMap() else mapOf(node to negative),
            )
        }

        private fun maxMerge(a: Map<NodeId, Long>, b: Map<NodeId, Long>): Map<NodeId, Long> {
            if (b.isEmpty()) return a
            if (a.isEmpty()) return b
            val result = HashMap<NodeId, Long>(a)
            for ((node, total) in b) {
                val existing = result[node]
                if (existing == null || total > existing) result[node] = total
            }
            return result
        }
    }
}

/** Overflow-checked addition that works on every Kotlin target. */
private object Math {
    fun addExact(a: Long, b: Long): Long {
        val sum = a + b
        if (((a xor sum) and (b xor sum)) < 0) throw ArithmeticException("Counter overflow")
        return sum
    }
}
