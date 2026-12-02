package dev.weft.core

import dev.weft.core.crdt.TextSpan
import dev.weft.core.crdt.TextId
import dev.weft.core.crdt.TextCrdt

/**
 * Builds [Op]s for local writes.
 *
 * Counter and set-remove ops depend on what the replica currently knows (its own running totals,
 * the add tags it has observed), so those builders take the entity's current [EntityState].
 */
public object Ops {
    /** Sets last-writer-wins [field] of an entity to [value]. */
    public fun assign(id: Hlc, key: EntityKey, field: String, value: Value): Op =
        Op(id, key.collection, key.entity, Change.Assign(field, value))

    /** Deletes an entity. */
    public fun delete(id: Hlc, key: EntityKey): Op = Op(id, key.collection, key.entity, Change.Delete)

    /** Restores a deleted entity. */
    public fun restore(id: Hlc, key: EntityKey): Op = Op(id, key.collection, key.entity, Change.Restore)

    /**
     * Adds [delta] (which may be negative) to counter [field].
     *
     * @param current the entity's state on this replica before the change; it supplies the
     *   replica's own running totals.
     */
    public fun increment(id: Hlc, key: EntityKey, field: String, delta: Long, current: EntityState?): Op {
        val counter = current?.counters?.get(field)
        val next = (counter ?: dev.weft.core.crdt.PnCounter.Zero).plus(id.node, delta)
        return Op(
            id, key.collection, key.entity,
            Change.CounterTotals(field, next.positiveOf(id.node), next.negativeOf(id.node)),
        )
    }

    /** Adds [element] to set [field]. */
    public fun add(id: Hlc, key: EntityKey, field: String, element: Value): Op =
        Op(id, key.collection, key.entity, Change.SetAdd(field, element))

    /**
     * Removes [element] from set [field], or returns null if this replica does not currently see
     * the element (there is nothing observed to remove).
     *
     * @param current the entity's state on this replica before the change; it supplies the add
     *   tags this replica has observed.
     */
    public fun remove(id: Hlc, key: EntityKey, field: String, element: Value, current: EntityState?): Op? {
        val tags = current?.sets?.get(field)?.tagsOf(element).orEmpty()
        if (tags.isEmpty()) return null
        return Op(id, key.collection, key.entity, Change.SetRemove(field, tags.sorted()))
    }

    /**
     * Writes [value] to multi-value [field], replacing every value this replica currently sees.
     * A concurrent write on another replica is not replaced: both values are then kept until a
     * later write resolves them.
     *
     * @param current the entity's state on this replica before the change; it supplies the
     *   writes this one replaces.
     */
    public fun assignKeepingConflicts(id: Hlc, key: EntityKey, field: String, value: Value, current: EntityState?): Op =
        Op(id, key.collection, key.entity, Change.MvAssign(field, value, current?.registers?.get(field)?.tags.orEmpty().sorted()))

    /**
     * Inserts [text] at visible position [index] of collaborative text [field].
     *
     * @param current the entity's state on this replica before the change; it supplies the
     *   character the text is anchored to.
     */
    public fun insertText(id: Hlc, key: EntityKey, field: String, index: Int, text: String, current: EntityState?): Op {
        val known = current?.texts?.get(field) ?: TextCrdt.Empty
        return Op(id, key.collection, key.entity, Change.TextInsert(field, known.nextSeq, known.anchorFor(index), text))
    }

    /**
     * Removes [count] visible characters starting at [index] from collaborative text [field], or
     * returns null if [count] is zero.
     */
    public fun deleteText(id: Hlc, key: EntityKey, field: String, index: Int, count: Int, current: EntityState?): Op? {
        if (count == 0) return null
        val spans = (current?.texts?.get(field) ?: TextCrdt.Empty).spans(index, count)
        return Op(id, key.collection, key.entity, Change.TextRemove(field, spans))
    }

    /**
     * Combines two ops of one replica into a single op with the same effect, or returns null if
     * they cannot be combined. [next] must have been made after [previous].
     *
     * Two text inserts combine when the second continues the first (the next characters, typed
     * directly after it), and two text removals of the same field always combine. This is what
     * turns a typed sentence into one op instead of one per keystroke. The result carries the id
     * of [next], so a store may only replace ops that have not been sent yet.
     */
    public fun squash(previous: Op, next: Op): Op? {
        if (previous.key != next.key || previous.origin != next.origin || previous.id >= next.id) return null
        val a = previous.change
        val b = next.change
        return when {
            a is Change.TextInsert && b is Change.TextInsert -> {
                val continues = a.field == b.field && a.text.isNotEmpty() && b.start == a.start + a.text.length &&
                    b.after == TextId(next.origin, b.start - 1)
                if (continues) Op(next.id, next.collection, next.entity, Change.TextInsert(a.field, a.start, a.after, a.text + b.text)) else null
            }
            a is Change.TextRemove && b is Change.TextRemove && a.field == b.field -> {
                val spans = ArrayList<TextSpan>(a.spans.size + b.spans.size)
                for (span in a.spans + b.spans) {
                    val last = spans.lastOrNull()
                    if (last != null && last.node == span.node && last.start + last.length == span.start && span.length > 0 && last.length > 0) {
                        spans[spans.lastIndex] = TextSpan(last.node, last.start, last.length + span.length)
                    } else {
                        spans += span
                    }
                }
                Op(next.id, next.collection, next.entity, Change.TextRemove(a.field, spans))
            }
            else -> null
        }
    }

    /**
     * Turns "the text is now [newText]" into the smallest single edit: the common prefix and
     * suffix of the old and new text are kept, and only the part between them is removed and
     * inserted. Returns no ops if the text is unchanged, otherwise a remove, an insert, or both.
     *
     * This is how a plain text box, which only reports its whole content, becomes mergeable:
     * call it on every change, and concurrent edits to different parts of the text all survive.
     *
     * @param nextId issues a fresh timestamp for each op.
     */
    public fun editText(key: EntityKey, field: String, newText: String, current: EntityState?, nextId: () -> Hlc): List<Op> {
        val old = current?.texts?.get(field)?.text ?: ""
        if (old == newText) return emptyList()
        val limit = minOf(old.length, newText.length)
        var prefix = 0
        while (prefix < limit && old[prefix] == newText[prefix]) prefix++
        // Never cut a surrogate pair in half.
        if (prefix > 0 && old[prefix - 1].isHighSurrogate()) prefix--
        var suffix = 0
        while (suffix < limit - prefix && old[old.length - 1 - suffix] == newText[newText.length - 1 - suffix]) suffix++
        if (suffix > 0 && old[old.length - suffix].isLowSurrogate()) suffix--

        val ops = ArrayList<Op>(2)
        deleteText(nextId(), key, field, prefix, old.length - suffix - prefix, current)?.let { ops += it }
        val inserted = newText.substring(prefix, newText.length - suffix)
        if (inserted.isNotEmpty()) ops += insertText(nextId(), key, field, prefix, inserted, current)
        return ops
    }
}
