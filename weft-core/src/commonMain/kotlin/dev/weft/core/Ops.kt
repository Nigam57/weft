package dev.weft.core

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
}
