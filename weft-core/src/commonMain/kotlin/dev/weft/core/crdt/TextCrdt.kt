package dev.weft.core.crdt

import dev.weft.core.NodeId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/**
 * Identifies one character of a [TextCrdt] for ever: the replica that typed it and a sequence
 * number. A replica numbers each character one above the highest number it has seen in that
 * text, so a character typed after seeing another always has the higher number (a Lamport
 * clock), and characters typed one after another by one replica are numbered consecutively.
 */
@Serializable
public data class TextId(
    @SerialName("n") public val node: NodeId,
    @SerialName("s") public val seq: Long,
) : Comparable<TextId> {
    override fun compareTo(other: TextId): Int {
        val bySeq = seq.compareTo(other.seq)
        return if (bySeq != 0) bySeq else node.compareTo(other.node)
    }
}

/**
 * Consecutively numbered characters typed by one replica, each directly after the one before.
 *
 * @property start the sequence number of the first character.
 * @property length how many characters the run numbers, including removed ones.
 * @property text the characters that have not been removed, in order. Removed characters keep
 *   their number but their content is dropped.
 * @property after the character the first character was typed after; null for the start of the text.
 */
@Serializable
public data class TextRun(
    @SerialName("s") public val start: Long,
    @SerialName("n") public val length: Int,
    @SerialName("t") public val text: String = "",
    @SerialName("a") public val after: TextId? = null,
) {
    /** One past the sequence number of the last character. */
    public val end: Long get() = start + length
}

/** [length] consecutively numbered characters typed by [node], starting at number [start]. */
@Serializable
public data class TextSpan(
    @SerialName("o") public val node: NodeId,
    @SerialName("s") public val start: Long,
    @SerialName("n") public val length: Int,
)

/**
 * Collaborative text: concurrent insertions and deletions by different replicas are all kept,
 * instead of one whole value overwriting the other.
 *
 * It is a Replicated Growable Array (Roh et al., 2011) in its tree form, held as state so that it
 * merges like every other Weft type:
 *
 *  - Every character has a permanent [TextId] and names the character it was typed after.
 *    Characters are never renumbered or moved, so the merge of [runs] is a union.
 *  - A delete only marks characters as removed. The merge of [removed] is a union too.
 *  - The visible text is a function of those two sets alone: walk the tree depth first, and where
 *    several characters were typed after the same one, the one with the higher id comes first.
 *    Whatever order ops arrive in, the same sets give the same text.
 *
 * A run whose anchor has not arrived yet is kept but not shown until it does, so ops may be
 * delivered in any order.
 *
 * Three things keep it small and fast for long texts. Characters typed in sequence are stored as
 * one [TextRun], so a paragraph costs little more than its own length. The content of removed
 * characters is dropped at once; only their numbers remain, as ranges. And an edit that arrives in
 * order updates the visible text in place instead of walking the tree again.
 *
 * Text typed in one go stays together: it is never interleaved with a concurrent run typed at the
 * same place.
 *
 * @property runs each replica's runs, sorted by [TextRun.start]. They do not overlap, and a run
 *   that directly continues the one before it is joined to it, so equal texts have equal states.
 * @property removed each replica's removed sequence numbers, as sorted, disjoint, non-adjacent
 *   `[from, until)` pairs flattened into one list.
 */
@Serializable
public data class TextCrdt(
    @SerialName("r") public val runs: Map<NodeId, List<TextRun>> = emptyMap(),
    @SerialName("x") public val removed: Map<NodeId, List<Long>> = emptyMap(),
) {
    /** A stretch of consecutively numbered characters that are adjacent in the document and all visible or all removed. */
    private class Seg(val node: NodeId, val start: Long, val length: Int, val live: Boolean) {
        val end: Long get() = start + length
    }

    /** The document in reading order. [unplaced] counts runs that hang off something that is not in the document. */
    private class Index(val text: String, val segs: List<Seg>, val unplaced: Int)

    @Transient
    private var cache: Index? = null

    private val index: Index get() = cache ?: buildIndex().also { cache = it }

    /** The visible text. */
    public val text: String get() = index.text

    /** The number of visible UTF-16 code units. */
    public val length: Int get() = index.text.length

    /** The sequence number the next character typed on any replica that has seen this state must use. */
    public val nextSeq: Long get() = runs.values.maxOfOrNull { it.last().end } ?: 0L

    /** The id of the visible character at [index]. */
    public fun idAt(index: Int): TextId {
        require(index in 0 until length) { "index $index is outside 0..${length - 1}" }
        var seen = 0
        for (seg in this.index.segs) {
            if (!seg.live) continue
            if (index < seen + seg.length) return TextId(seg.node, seg.start + (index - seen))
            seen += seg.length
        }
        throw IllegalStateException("text index is inconsistent")
    }

    /**
     * The anchor for inserting at visible position [index]: the character just before it, or
     * null at the start of the text.
     */
    public fun anchorFor(index: Int): TextId? {
        require(index in 0..length) { "index $index is outside 0..$length" }
        return if (index == 0) null else idAt(index - 1)
    }

    /** The ids of the [count] visible characters starting at [index], as as few spans as possible. */
    public fun spans(index: Int, count: Int): List<TextSpan> {
        require(count >= 0 && index >= 0 && index + count <= length) { "range $index+$count is outside 0..$length" }
        val result = ArrayList<TextSpan>()
        var seen = 0
        val until = index + count
        for (seg in this.index.segs) {
            if (seen >= until) break
            if (!seg.live) continue
            val from = maxOf(index, seen)
            val to = minOf(until, seen + seg.length)
            if (from < to) {
                val start = seg.start + (from - seen)
                val last = result.lastOrNull()
                if (last != null && last.node == seg.node && last.start + last.length == start) {
                    result[result.lastIndex] = TextSpan(last.node, last.start, last.length + (to - from))
                } else {
                    result += TextSpan(seg.node, start, to - from)
                }
            }
            seen += seg.length
        }
        return result
    }

    /** Returns the text after [node] inserts [text] at visible position [index]. */
    public fun insert(node: NodeId, index: Int, text: String): TextCrdt = merge(insertDelta(node, nextSeq, anchorFor(index), text))

    /** Returns the text after removing [count] visible characters starting at [index]. */
    public fun remove(index: Int, count: Int): TextCrdt = merge(removeDelta(spans(index, count)))

    /** Union of inserts and of removals. Commutative, associative and idempotent. */
    public fun merge(other: TextCrdt): TextCrdt {
        if (other === this || other.isEmpty()) return this
        if (isEmpty()) return other

        var newRemoved: HashMap<NodeId, List<Long>>? = null
        for ((node, ranges) in other.removed) {
            val existing = removed[node]
            val union = if (existing == null) ranges else unionRanges(existing, ranges)
            if (union !== existing) {
                val target = newRemoved ?: HashMap(removed).also { newRemoved = it }
                target[node] = union
            }
        }
        val mergedRemoved: Map<NodeId, List<Long>> = newRemoved ?: removed

        var newRuns: HashMap<NodeId, List<TextRun>>? = null
        val touched = if (mergedRemoved === removed) other.runs.keys else other.runs.keys + runs.keys
        for (node in touched) {
            val mine = runs[node].orEmpty()
            val merged = mergeNode(
                node, mine, removed[node].orEmpty(), other.runs[node].orEmpty(), other.removed[node].orEmpty(), mergedRemoved[node].orEmpty(),
            )
            if (merged !== mine && merged.isNotEmpty()) {
                val target = newRuns ?: HashMap(runs).also { newRuns = it }
                target[node] = merged
            }
        }
        val mergedRuns: Map<NodeId, List<TextRun>> = newRuns ?: runs
        if (mergedRuns === runs && mergedRemoved === removed) return this

        val result = TextCrdt(mergedRuns, mergedRemoved)
        cache?.let { known -> result.cache = advance(known, other) }
        return result
    }

    /** True if nothing was ever inserted or removed. */
    public fun isEmpty(): Boolean = runs.isEmpty() && removed.isEmpty()

    // --- Keeping the visible text up to date without walking the tree again ---------------------

    /** The index after merging [delta] into this state, or null if it has to be rebuilt. */
    private fun advance(known: Index, delta: TextCrdt): Index? {
        if (delta.runs.isEmpty()) {
            var next = known
            for ((node, ranges) in delta.removed) next = withRemoved(next, node, ranges)
            return next
        }
        if (delta.removed.isNotEmpty() || delta.runs.size != 1) return null
        val (node, list) = delta.runs.entries.first()
        val run = list.singleOrNull() ?: return null
        // A run numbered above everything here is the newest child of its anchor, so it goes
        // directly after it. That only holds if nothing already hangs off the new characters
        // (nothing is unplaced) and none of them has been removed ahead of time.
        if (known.unplaced != 0 || run.start < nextSeq || run.text.length != run.length) return null
        if (countIn(removed[node].orEmpty(), run.start, run.end) != 0) return null

        // Find the segment holding the anchor, and how much visible text lies before the new run.
        val old = known.segs
        val anchor = run.after
        var at = -1
        var head = 0
        var visible = 0
        if (anchor != null) {
            for (i in old.indices) {
                val seg = old[i]
                if (seg.node == anchor.node && anchor.seq >= seg.start && anchor.seq < seg.end) {
                    at = i
                    head = (anchor.seq - seg.start).toInt() + 1
                    if (seg.live) visible += head
                    break
                }
                if (seg.live) visible += seg.length
            }
            if (at < 0) return null
        }
        // Untouched segments are shared with the old index; only the ones around the new run are made.
        val segs = ArrayList<Seg>(old.size + 2)
        if (at >= 0) {
            val seg = old[at]
            for (i in 0 until at) segs.add(old[i])
            if (head == seg.length) segs.add(seg) else segs.add(Seg(seg.node, seg.start, head, seg.live))
            addSeg(segs, node, run.start, run.length, true)
            if (head < seg.length) segs.add(Seg(seg.node, seg.start + head, seg.length - head, seg.live))
        } else {
            segs.add(Seg(node, run.start, run.length, true))
        }
        for (i in at + 1 until old.size) segs.add(old[i])
        val text = StringBuilder(known.text.length + run.length)
            .appendRange(known.text, 0, visible).append(run.text).appendRange(known.text, visible, known.text.length)
        return Index(text.toString(), segs, 0)
    }

    private fun withRemoved(known: Index, node: NodeId, ranges: List<Long>): Index {
        val old = known.segs
        var first = -1
        for (i in old.indices) {
            val seg = old[i]
            if (seg.live && seg.node == node && countIn(ranges, seg.start, seg.end) != 0) { first = i; break }
        }
        if (first < 0) return known
        val segs = ArrayList<Seg>(old.size + 2)
        val text = StringBuilder(known.text.length)
        var visible = 0
        var copied = 0
        for (i in old.indices) {
            val seg = old[i]
            if (i < first || !seg.live || seg.node != node || countIn(ranges, seg.start, seg.end) == 0) {
                // Unchanged segments are shared with the old index; two removed neighbours may now touch.
                if (seg.live) segs.add(seg) else addSeg(segs, seg)
                if (seg.live) visible += seg.length
                continue
            }
            text.appendRange(known.text, copied, visible)
            forEachPiece(ranges, seg.start, seg.end) { from, until, gone ->
                addSeg(segs, node, from, (until - from).toInt(), !gone)
                if (!gone) text.appendRange(known.text, visible + (from - seg.start).toInt(), visible + (until - seg.start).toInt())
            }
            visible += seg.length
            copied = visible
        }
        text.appendRange(known.text, copied, known.text.length)
        return Index(text.toString(), segs, known.unplaced)
    }

    // --- Walking the tree ----------------------------------------------------------------------

    private class Kid(val offset: Int, val run: Int, val id: TextId)

    private fun buildIndex(): Index {
        var total = 0
        for (list in runs.values) total += list.size
        if (total == 0) return Index("", emptyList(), 0)

        val nodeOf = ArrayList<NodeId>(total)
        val runOf = ArrayList<TextRun>(total)
        val base = HashMap<NodeId, Int>()
        for ((node, list) in runs) {
            base[node] = runOf.size
            for (run in list) { nodeOf += node; runOf += run }
        }

        // Which runs hang off which character of which run. Roots hang off the start of the text.
        val kids = arrayOfNulls<ArrayList<Kid>>(total)
        val roots = ArrayList<Kid>()
        for (i in 0 until total) {
            val run = runOf[i]
            val kid = Kid(0, i, TextId(nodeOf[i], run.start))
            val after = run.after
            if (after == null) {
                roots += kid
                continue
            }
            val list = runs[after.node] ?: continue
            val at = findRun(list, after.seq)
            if (at < 0) continue
            val parent = base.getValue(after.node) + at
            val attached = Kid((after.seq - list[at].start).toInt(), i, kid.id)
            (kids[parent] ?: ArrayList<Kid>().also { kids[parent] = it }) += attached
        }
        val order = compareBy<Kid>({ it.offset }, { it.id })
        for (list in kids) list?.sortWith(order)
        roots.sortWith(order)

        val text = StringBuilder()
        val segs = ArrayList<Seg>()
        var placed = roots.size
        // Depth-first walk with an explicit stack; an entry is "continue this run from this
        // offset, with these attachments still ahead".
        val stackRun = ArrayList<Int>()
        val stackFrom = ArrayList<Int>()
        val stackKid = ArrayList<Int>()
        fun push(run: Int, from: Int, kid: Int) { stackRun += run; stackFrom += from; stackKid += kid }
        for (root in roots) push(root.run, 0, 0)

        while (stackRun.isNotEmpty()) {
            val ri = stackRun.removeAt(stackRun.lastIndex)
            val from = stackFrom.removeAt(stackFrom.lastIndex)
            val next = stackKid.removeAt(stackKid.lastIndex)
            val run = runOf[ri]
            val node = nodeOf[ri]
            val attached = kids[ri]
            if (attached == null || next >= attached.size) {
                emit(text, segs, node, run, from, run.length)
                continue
            }
            val offset = attached[next].offset
            emit(text, segs, node, run, from, offset + 1)
            var end = next
            while (end < attached.size && attached[end].offset == offset) end++
            placed += end - next
            // After this character come, in order: attached runs with a higher id than the run's
            // own next character (highest first), the rest of this run, then the lower ones.
            // Pushed in reverse, as it is a stack.
            val continues = offset + 1 < run.length
            val own = TextId(node, run.start + offset + 1)
            if (continues) {
                for (k in next until end) if (attached[k].id < own) push(attached[k].run, 0, 0)
                push(ri, offset + 1, end)
                for (k in next until end) if (attached[k].id > own) push(attached[k].run, 0, 0)
            } else {
                for (k in next until end) push(attached[k].run, 0, 0)
            }
        }
        return Index(text.toString(), segs, total - placed)
    }

    /** Appends characters `[from, until)` of [run] to the document. */
    private fun emit(text: StringBuilder, segs: ArrayList<Seg>, node: NodeId, run: TextRun, from: Int, until: Int) {
        if (from >= until) return
        val gone = removed[node].orEmpty()
        var content = from - countIn(gone, run.start, run.start + from)
        forEachPiece(gone, run.start + from, run.start + until) { a, b, isGone ->
            val n = (b - a).toInt()
            addSeg(segs, node, a, n, !isGone)
            if (!isGone) {
                text.appendRange(run.text, content, content + n)
                content += n
            }
        }
    }

    public companion object {
        /** A text with no history. */
        public val Empty: TextCrdt = TextCrdt()

        /** Sequence numbers stay below this, which keeps them exact in JSON on every platform. */
        public const val MAX_SEQ: Long = 1L shl 52

        /**
         * The delta carried by an insert op: [node] typed [text], numbered from [start], after the
         * character [after]. An empty or out-of-range insert carries nothing.
         */
        public fun insertDelta(node: NodeId, start: Long, after: TextId?, text: String): TextCrdt {
            if (text.isEmpty() || start < 0 || start > MAX_SEQ - text.length) return Empty
            return TextCrdt(runs = mapOf(node to listOf(TextRun(start, text.length, text, after))))
        }

        /** The delta carried by a remove op. Spans with no characters are ignored. */
        public fun removeDelta(spans: Collection<TextSpan>): TextCrdt {
            val byNode = HashMap<NodeId, List<Long>>()
            for (span in spans) {
                if (span.start > MAX_SEQ) continue
                val from = maxOf(span.start, 0L)
                val until = minOf(span.start + maxOf(span.length, 0), MAX_SEQ)
                if (until <= from) continue
                val range = listOf(from, until)
                byNode[span.node] = byNode[span.node]?.let { unionRanges(it, range) } ?: range
            }
            return if (byNode.isEmpty()) Empty else TextCrdt(removed = byNode)
        }

        private fun addSeg(segs: ArrayList<Seg>, seg: Seg) {
            val last = segs.lastOrNull()
            if (last != null && last.live == seg.live && last.node == seg.node && last.end == seg.start) {
                segs[segs.lastIndex] = Seg(seg.node, last.start, last.length + seg.length, seg.live)
            } else {
                segs.add(seg)
            }
        }

        private fun addSeg(segs: ArrayList<Seg>, node: NodeId, start: Long, length: Int, live: Boolean) {
            if (length <= 0) return
            val last = segs.lastOrNull()
            if (last != null && last.live == live && last.node == node && last.end == start) {
                segs[segs.lastIndex] = Seg(node, last.start, last.length + length, live)
            } else {
                segs += Seg(node, start, length, live)
            }
        }

        // --- Merging one replica's runs ---------------------------------------------------------

        /** A run together with the removals it was stripped by. */
        private class Piece(val run: TextRun, val gone: List<Long>)

        /**
         * Merges two run lists of one replica. [mineGone] and [theirsGone] are the removals each
         * side's runs were stripped by, [gone] is their union. Returns [mine] itself if nothing changes.
         */
        private fun mergeNode(
            node: NodeId, mine: List<TextRun>, mineGone: List<Long>, theirs: List<TextRun>, theirsGone: List<Long>, gone: List<Long>,
        ): List<TextRun> {
            if (theirs.isEmpty()) {
                if (gone === mineGone) return mine
                var result: ArrayList<TextRun>? = null
                for (i in mine.indices) {
                    val stripped = strip(mine[i], mineGone, gone)
                    if (stripped !== mine[i]) {
                        if (result == null) result = ArrayList(mine)
                        result[i] = stripped
                    }
                }
                return result ?: mine
            }
            // The usual case: one new run, numbered after everything this replica has typed so far.
            if (theirs.size == 1 && gone === mineGone && (mine.isEmpty() || theirs[0].start >= mine.last().end)) {
                val added = strip(theirs[0], theirsGone, gone)
                val result = ArrayList<TextRun>(mine.size + 1)
                result.addAll(mine)
                val last = mine.lastOrNull()
                if (last != null && continues(node, last, added)) {
                    result[result.lastIndex] = TextRun(last.start, last.length + added.length, last.text + added.text, last.after)
                } else {
                    result += added
                }
                return result
            }

            val pieces = ArrayList<Piece>(mine.size + theirs.size)
            var i = 0
            var j = 0
            while (i < mine.size || j < theirs.size) {
                val takeMine = j >= theirs.size || (i < mine.size && mine[i].start <= theirs[j].start)
                pieces += if (takeMine) Piece(mine[i++], mineGone) else Piece(theirs[j++], theirsGone)
            }
            val merged = sweep(node, pieces, gone) ?: explode(node, pieces, gone)
            return if (merged == mine) mine else merged
        }

        private fun continues(node: NodeId, previous: TextRun, next: TextRun): Boolean =
            next.start == previous.end && next.after == TextId(node, next.start - 1)

        /** [run] with the content of everything in [gone] dropped; it was stripped by [was] before. */
        private fun strip(run: TextRun, was: List<Long>, gone: List<Long>): TextRun {
            if (was === gone || countIn(was, run.start, run.end) == countIn(gone, run.start, run.end)) return run
            val text = StringBuilder()
            appendLive(text, Piece(run, was), gone, run.start, run.end)
            return TextRun(run.start, run.length, text.toString(), run.after)
        }

        /** Appends the characters of [piece] numbered `[from, until)` that are not in [gone]. */
        private fun appendLive(text: StringBuilder, piece: Piece, gone: List<Long>, from: Long, until: Long) {
            forEachPiece(gone, from, until) { a, b, isGone ->
                if (!isGone) {
                    val at = (a - piece.run.start).toInt() - countIn(piece.gone, piece.run.start, a)
                    text.appendRange(piece.run.text, at, at + (b - a).toInt())
                }
            }
        }

        /**
         * Joins [pieces] (sorted by start) where they overlap or continue each other. Honest
         * replicas only ever disagree about how the same characters are cut into runs. Returns
         * null if two pieces contradict each other, which only forged input can cause.
         */
        private fun sweep(node: NodeId, pieces: List<Piece>, gone: List<Long>): List<TextRun>? {
            val result = ArrayList<TextRun>(pieces.size)
            var at = 0
            while (at < pieces.size) {
                val first = pieces[at]
                val start = first.run.start
                var end = first.run.end
                var last = at + 1
                while (last < pieces.size) {
                    val run = pieces[last].run
                    if (run.start > end) break
                    val expected = if (run.start == start) first.run.after else TextId(node, run.start - 1)
                    if (run.after != expected) {
                        if (run.start == end) break // simply a separate run that starts where this one stops
                        return null
                    }
                    end = maxOf(end, run.end)
                    last++
                }
                if (last == at + 1) {
                    result += strip(first.run, first.gone, gone)
                } else {
                    val text = StringBuilder()
                    var covered = start
                    for (k in at until last) {
                        val piece = pieces[k]
                        val overlapEnd = minOf(piece.run.end, covered)
                        if (piece.run.start < overlapEnd) {
                            val theirs = StringBuilder()
                            appendLive(theirs, piece, gone, piece.run.start, overlapEnd)
                            val offset = (piece.run.start - start).toInt() - countIn(gone, start, piece.run.start)
                            if (!sameAt(text, offset, theirs)) return null
                        }
                        if (piece.run.end > covered) {
                            appendLive(text, piece, gone, covered, piece.run.end)
                            covered = piece.run.end
                        }
                    }
                    result += TextRun(start, (end - start).toInt(), text.toString(), first.run.after)
                }
                at = last
            }
            return result
        }

        private fun sameAt(text: CharSequence, offset: Int, expected: CharSequence): Boolean {
            if (offset < 0 || offset + expected.length > text.length) return false
            for (k in expected.indices) if (text[offset + k] != expected[k]) return false
            return true
        }

        /**
         * The slow, fully general merge: decide every character on its own. Where pieces disagree
         * about a character, the greater anchor wins, then the greater content, so that the result
         * does not depend on the order of merging.
         */
        private fun explode(node: NodeId, pieces: List<Piece>, gone: List<Long>): List<TextRun> {
            class Cell(val after: TextId?, val char: Char)
            val cells = HashMap<Long, Cell>()
            for (piece in pieces) {
                val run = piece.run
                var content = 0
                for (seq in run.start until run.end) {
                    val ownGone = contains(piece.gone, seq)
                    val char = if (ownGone || contains(gone, seq)) '\u0000' else run.text[content]
                    if (!ownGone) content++
                    val after = if (seq == run.start) run.after else TextId(node, seq - 1)
                    val existing = cells[seq]
                    val wins = existing == null || compareAnchors(after, existing.after).let { it > 0 || (it == 0 && char > existing.char) }
                    if (wins) cells[seq] = Cell(after, char)
                }
            }
            val result = ArrayList<TextRun>()
            var start = -1L
            var after: TextId? = null
            var length = 0
            val text = StringBuilder()
            fun close() {
                if (length > 0) result += TextRun(start, length, text.toString(), after)
                text.clear()
                length = 0
            }
            for (seq in cells.keys.sorted()) {
                val cell = cells.getValue(seq)
                if (length == 0 || seq != start + length || cell.after != TextId(node, seq - 1)) {
                    close()
                    start = seq
                    after = cell.after
                }
                length++
                if (!contains(gone, seq)) text.append(cell.char)
            }
            close()
            return result
        }

        private fun compareAnchors(a: TextId?, b: TextId?): Int = when {
            a == b -> 0
            a == null -> -1
            b == null -> 1
            else -> a.compareTo(b)
        }

        /** The index of the run in [list] that numbers [seq], or -1. */
        private fun findRun(list: List<TextRun>, seq: Long): Int {
            var low = 0
            var high = list.size - 1
            while (low <= high) {
                val mid = (low + high) ushr 1
                val run = list[mid]
                when {
                    seq < run.start -> high = mid - 1
                    seq >= run.end -> low = mid + 1
                    else -> return mid
                }
            }
            return -1
        }

        // --- Ranges: sorted, disjoint, non-adjacent [from, until) pairs in one flat list ----------

        /** The index of the first pair that ends after [seq], as a pair index. */
        private fun firstEndingAfter(ranges: List<Long>, seq: Long): Int {
            var low = 0
            var high = ranges.size / 2
            while (low < high) {
                val mid = (low + high) ushr 1
                if (ranges[2 * mid + 1] > seq) high = mid else low = mid + 1
            }
            return low
        }

        private fun contains(ranges: List<Long>, seq: Long): Boolean {
            val at = firstEndingAfter(ranges, seq)
            return at < ranges.size / 2 && ranges[2 * at] <= seq
        }

        /** How many numbers in `[from, until)` are covered by [ranges]. */
        private fun countIn(ranges: List<Long>, from: Long, until: Long): Int {
            if (ranges.isEmpty() || from >= until) return 0
            var count = 0L
            var at = firstEndingAfter(ranges, from)
            while (at < ranges.size / 2 && ranges[2 * at] < until) {
                count += minOf(ranges[2 * at + 1], until) - maxOf(ranges[2 * at], from)
                at++
            }
            return count.toInt()
        }

        /** Cuts `[from, until)` into stretches that are wholly inside or wholly outside [ranges]. */
        private inline fun forEachPiece(ranges: List<Long>, from: Long, until: Long, block: (from: Long, until: Long, covered: Boolean) -> Unit) {
            var position = from
            var at = if (ranges.isEmpty()) 0 else firstEndingAfter(ranges, from)
            while (position < until) {
                if (at < ranges.size / 2 && ranges[2 * at] < until) {
                    val a = maxOf(ranges[2 * at], position)
                    val b = minOf(ranges[2 * at + 1], until)
                    if (a > position) block(position, a, false)
                    block(a, b, true)
                    position = b
                    at++
                } else {
                    block(position, until, false)
                    position = until
                }
            }
        }

        /** Union of two range lists. Returns [a] itself if [b] adds nothing. */
        private fun unionRanges(a: List<Long>, b: List<Long>): List<Long> {
            if (a === b || b.isEmpty()) return a
            if (a.isEmpty()) return b
            val result = ArrayList<Long>(a.size + b.size)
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
            return if (result == a) a else result
        }
    }
}
