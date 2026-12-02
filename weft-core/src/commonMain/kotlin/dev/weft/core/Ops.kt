package dev.weft.core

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
