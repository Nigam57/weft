package dev.weft.core

/**
 * An in-memory map of entities to their CRDT state: the materialized result of an op log.
 *
 * Not thread-safe. It is the building block for the in-memory store, the test harness and the
 * benchmarks; persistent stores keep the same information in a database.
 */
public class CrdtTable(initial: Map<EntityKey, EntityState> = emptyMap()) {
    private val entities = HashMap<EntityKey, EntityState>(initial)

    /** Number of entities, including deleted ones. */
    public val size: Int get() = entities.size

    /** The state of [key], or null if nothing was ever written to it. */
    public operator fun get(key: EntityKey): EntityState? = entities[key]

    /** Merges [op] into its entity and reports what the merge decided. */
    public fun apply(op: Op): MergeResult {
        val key = op.key
        val result = (entities[key] ?: EntityState.Empty).applyExplained(op)
        entities[key] = result.state
        return result
    }

    /** Merges every op in [ops]. */
    public fun applyAll(ops: Iterable<Op>) {
        for (op in ops) apply(op)
    }

    /** Merges a whole entity state, as when loading a snapshot. */
    public fun merge(key: EntityKey, state: EntityState) {
        val existing = entities[key]
        entities[key] = if (existing == null) state else existing.merge(state)
    }

    /** Overwrites the state of [key] without merging. An empty [state] removes the entity. */
    public fun replace(key: EntityKey, state: EntityState) {
        if (state == EntityState.Empty) entities.remove(key) else entities[key] = state
    }

    /** Merges every entity of [other] into this table. */
    public fun mergeAll(other: CrdtTable) {
        for ((key, state) in other.entities) merge(key, state)
    }

    /** All keys in [collection], sorted, including deleted entities. */
    public fun keys(collection: String): List<EntityKey> = entities.keys.filter { it.collection == collection }.sorted()

    /** The entities of [collection] that are not deleted under [policy], sorted by key. */
    public fun visible(collection: String, policy: DeletePolicy = DeletePolicy.DeleteWins): List<Pair<EntityKey, EntityState>> =
        entities.entries
            .filter { it.key.collection == collection && !it.value.isDeleted(policy) }
            .sortedBy { it.key }
            .map { it.key to it.value }

    /** An immutable copy of the whole table. Two replicas have converged when their snapshots are equal. */
    public fun snapshot(): Map<EntityKey, EntityState> = HashMap(entities)

    /** Removes everything. */
    public fun clear() {
        entities.clear()
    }
}
