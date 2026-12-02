package dev.weft.core.crdt

import dev.weft.core.Hlc
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Identifies one character of a [TextCrdt] for ever: the op that inserted it and its offset
 * within that op's text. Offsets count UTF-16 code units, like [String] indices.
 */
@Serializable
public data class TextId(
    @SerialName("o") public val op: Hlc,
    @SerialName("i") public val index: Int,
)

/**
 * The text inserted by one op.
 *
 * @property after the character this run was typed after, or null for the start of the text.
 * @property text the inserted characters. Character `i` has the id `TextId(op, i)`.
 */
@Serializable
public data class TextRun(
    @SerialName("a") public val after: TextId? = null,
    @SerialName("t") public val text: String,
)

/** [length] consecutive characters of the run inserted by [op], starting at offset [start]. */
@Serializable
public data class TextSpan(
    @SerialName("o") public val op: Hlc,
    @SerialName("s") public val start: Int,
    @SerialName("n") public val length: Int,
)

/**
 * Collaborative text: concurrent insertions and deletions by different replicas are all kept,
 * instead of one whole value overwriting the other.
 *
 * It is a Replicated Growable Array (Roh et al., 2011) in its tree form, held as state so that it
 * merges like every other Weft type:
 *
 *  - Every insert is a [TextRun] that names the character it was typed after. Runs are never
 *    changed or dropped, so the merge of [runs] is a union.
 *  - A delete only marks characters as removed. The merge of [removed] is a union too.
 *  - The visible text is a function of those two sets alone: walk the tree depth first, and where
 *    several runs were typed after the same character, the one with the later timestamp comes
 *    first. Whatever order ops arrive in, the same sets give the same text.
 *
 * A run whose anchor has not arrived yet is kept but not shown until it does, so ops may be
 * delivered in any order.
 *
 * Text typed in one go stays together: a run is never interleaved with a concurrent run typed at
 * the same place. Removed characters are kept as tombstones (their text included), so the state
 * grows with the number of characters ever typed.
 *
 * @property runs every insert, by the timestamp of its op.
 * @property removed removed offsets per run, as sorted, disjoint, non-adjacent `[from, until)`
 *   pairs flattened into one list.
 */
@Serializable
public data class TextCrdt(
    @SerialName("r") public val runs: Map<Hlc, TextRun> = emptyMap(),
    @SerialName("x") public val removed: Map<Hlc, List<Int>> = emptyMap(),
) {
    private class Rendered(val text: String, val ids: List<TextId>)

    private val rendered: Rendered by lazy(LazyThreadSafetyMode.PUBLICATION) { render() }

    /** The visible text. */
    public val text: String get() = rendered.text

    /** The number of visible UTF-16 code units. */
    public val length: Int get() = rendered.text.length

    /** The id of the visible character at [index]. */
    public fun idAt(index: Int): TextId = rendered.ids[index]

    /**
     * The anchor for inserting at visible position [index]: the character just before it, or
     * null at the start of the text.
     */
    public fun anchorFor(index: Int): TextId? {
        require(index in 0..length) { "index $index is outside 0..$length" }
        return if (index == 0) null else rendered.ids[index - 1]
    }

    /** The ids of the [count] visible characters starting at [index], as as few spans as possible. */
    public fun spans(index: Int, count: Int): List<TextSpan> {
        require(count >= 0 && index >= 0 && index + count <= length) { "range $index+$count is outside 0..$length" }
        val result = ArrayList<TextSpan>()
        var i = index
        while (i < index + count) {
            val first = rendered.ids[i]
            var n = 1
            while (i + n < index + count) {
                val next = rendered.ids[i + n]
                if (next.op != first.op || next.index != first.index + n) break
                n++
            }
            result += TextSpan(first.op, first.index, n)
            i += n
        }
        return result
    }

    /** Returns the text after inserting [text] at visible position [index] under the fresh timestamp [id]. */
    public fun insert(id: Hlc, index: Int, text: String): TextCrdt = merge(insertDelta(id, anchorFor(index), text))

    /** Returns the text after removing [count] visible characters starting at [index]. */
    public fun remove(index: Int, count: Int): TextCrdt = merge(removeDelta(spans(index, count)))

    /** Union of inserts and of removals. Commutative, associative and idempotent. */
    public fun merge(other: TextCrdt): TextCrdt {
        if (other === this || other.isEmpty()) return this
        if (isEmpty()) return other
        val mergedRuns = HashMap<Hlc, TextRun>(runs)
        for ((id, run) in other.runs) {
            val existing = mergedRuns[id]
            // One timestamp always names one run; the comparison only keeps hostile input deterministic.
            if (existing == null || compareRuns(run, existing) > 0) mergedRuns[id] = run
        }
        val mergedRemoved = HashMap<Hlc, List<Int>>(removed)
        for ((id, ranges) in other.removed) {
            val existing = mergedRemoved[id]
            mergedRemoved[id] = if (existing == null) ranges else unionRanges(existing, ranges)
        }
        return TextCrdt(mergedRuns, mergedRemoved)
    }

    /** True if nothing was ever inserted or removed. */
    public fun isEmpty(): Boolean = runs.isEmpty() && removed.isEmpty()

    private fun render(): Rendered {
        if (runs.isEmpty()) return Rendered("", emptyList())
        // Which runs hang off which character: anchor op -> anchor offset -> runs. Null is the start of the text.
        val roots = ArrayList<Hlc>()
        val children = HashMap<Hlc, HashMap<Int, ArrayList<Hlc>>>()
        for ((id, run) in runs) {
            if (run.text.isEmpty()) continue
            val after = run.after
            if (after == null) roots += id
            else children.getOrPut(after.op) { HashMap() }.getOrPut(after.index) { ArrayList() }.add(id)
        }

        val text = StringBuilder()
        val ids = ArrayList<TextId>()
        // Depth-first walk with an explicit stack; each entry is "continue this run from this offset".
        val stackOps = ArrayList<Hlc>()
        val stackStarts = ArrayList<Int>()
        roots.sort()
        for (id in roots) { stackOps += id; stackStarts += 0 }

        while (stackOps.isNotEmpty()) {
            val op = stackOps.removeAt(stackOps.lastIndex)
            val start = stackStarts.removeAt(stackStarts.lastIndex)
            val content = runs.getValue(op).text
            val gone = removed[op]
            val hanging = children[op]
            var i = start
            while (i < content.length) {
                if (gone == null || !contains(gone, i)) {
                    text.append(content[i])
                    ids += TextId(op, i)
                }
                val kids = hanging?.get(i)
                i++
                if (kids != null) {
                    // After this character come, in order: runs newer than this one (newest first),
                    // the rest of this run, then any older runs. Pushed in reverse, as it is a stack.
                    kids.sort()
                    for (kid in kids) if (kid < op) { stackOps += kid; stackStarts += 0 }
                    if (i < content.length) { stackOps += op; stackStarts += i }
                    for (kid in kids) if (kid > op) { stackOps += kid; stackStarts += 0 }
                    break
                }
            }
        }
        return Rendered(text.toString(), ids)
    }

    public companion object {
        /** A text with no history. */
        public val Empty: TextCrdt = TextCrdt()

        /** The delta carried by an insert op. */
        public fun insertDelta(id: Hlc, after: TextId?, text: String): TextCrdt =
            TextCrdt(runs = mapOf(id to TextRun(after, text)))

        /** The delta carried by a remove op. Spans with no characters are ignored. */
        public fun removeDelta(spans: Collection<TextSpan>): TextCrdt {
            val byOp = HashMap<Hlc, List<Int>>()
            for (span in spans) {
                val from = maxOf(span.start, 0)
                val until = span.start.toLong() + span.length
                if (span.length <= 0 || until <= from) continue
                val range = listOf(from, minOf(until, Int.MAX_VALUE.toLong()).toInt())
                byOp[span.op] = byOp[span.op]?.let { unionRanges(it, range) } ?: range
            }
            return TextCrdt(removed = byOp)
        }

        private fun compareRuns(a: TextRun, b: TextRun): Int {
            val byText = a.text.compareTo(b.text)
            if (byText != 0) return byText
            val x = a.after
            val y = b.after
            return when {
                x == y -> 0
                x == null -> -1
                y == null -> 1
                x.op != y.op -> x.op.compareTo(y.op)
                else -> x.index.compareTo(y.index)
            }
        }

        /** True if [index] lies in one of the flattened `[from, until)` [ranges]. */
        private fun contains(ranges: List<Int>, index: Int): Boolean {
            var low = 0
            var high = ranges.size / 2 - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                when {
                    index < ranges[2 * mid] -> high = mid - 1
                    index >= ranges[2 * mid + 1] -> low = mid + 1
                    else -> return true
                }
            }
            return false
        }

        /** Union of two flattened range lists, in the same canonical form. */
        private fun unionRanges(a: List<Int>, b: List<Int>): List<Int> {
            if (a == b) return a
            val result = ArrayList<Int>(a.size + b.size)
            var i = 0
            var j = 0
            while (i < a.size || j < b.size) {
                val takeA = j >= b.size || (i < a.size && a[i] <= b[j])
                val from = if (takeA) a[i] else b[j]
                val until = if (takeA) a[i + 1] else b[j + 1]
                if (takeA) i += 2 else j += 2
                if (result.isNotEmpty() && from <= result[result.lastIndex]) {
                    if (until > result[result.lastIndex]) result[result.lastIndex] = until
                } else {
                    result += from
                    result += until
                }
            }
            return result
        }
    }
}
