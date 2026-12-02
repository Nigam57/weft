package dev.weft.core

import dev.weft.core.crdt.MvRegister
import dev.weft.core.crdt.LwwRegister
import dev.weft.core.crdt.OrSet
import dev.weft.core.crdt.PnCounter
import dev.weft.core.crdt.TextCrdt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * How a deletion and a concurrent or later edit of the same entity are reconciled.
 * Every replica of a collection must use the same policy.
 */
public enum class DeletePolicy {
    /**
     * A deleted entity stays deleted until it is explicitly restored. Edits that race with the
     * delete, or arrive after it, are still merged into the hidden entity, so restoring it
     * shows the latest values. This is the default: a delete is never undone by accident.
     */
    DeleteWins,

    /**
     * An edit with a later timestamp than the delete brings the entity back. Choose this when
     * losing an edit is worse than seeing a deleted item reappear.
     */
    EditWins,
}

/**
 * The full CRDT state of one entity: the unit that is stored, merged and converged on.
 *
 * It is a product of independent CRDTs, one per field, so its merge is simply the merge of each
 * part, and it inherits commutativity, associativity and idempotence from them.
 *
 * @property fields last-writer-wins fields by name.
 * @property counters counter fields by name.
 * @property sets set fields by name.
 * @property texts collaborative text fields by name.
 * @property registers multi-value fields by name.
 * @property deletion last-writer-wins flag set by delete (`true`) and restore (`false`).
 * @property updatedAt timestamp of the latest edit merged into this entity, not counting deletes
 *   and restores.
 */
@Serializable
public data class EntityState(
    @SerialName("f") public val fields: Map<String, LwwRegister> = emptyMap(),
    @SerialName("c") public val counters: Map<String, PnCounter> = emptyMap(),
    @SerialName("s") public val sets: Map<String, OrSet> = emptyMap(),
    @SerialName("t") public val texts: Map<String, TextCrdt> = emptyMap(),
    @SerialName("m") public val registers: Map<String, MvRegister> = emptyMap(),
    @SerialName("d") public val deletion: LwwRegister? = null,
    @SerialName("u") public val updatedAt: Hlc? = null,
) {
    /** Joins two states. Commutative, associative and idempotent. */
    public fun merge(other: EntityState): EntityState {
        if (other === this) return this
        return EntityState(
            fields = mergeMaps(fields, other.fields, LwwRegister::merge),
            counters = mergeMaps(counters, other.counters, PnCounter::merge),
            sets = mergeMaps(sets, other.sets, OrSet::merge),
            texts = mergeMaps(texts, other.texts, TextCrdt::merge),
            registers = mergeMaps(registers, other.registers, MvRegister::merge),
            deletion = when {
                deletion == null -> other.deletion
                other.deletion == null -> deletion
                else -> deletion.merge(other.deletion)
            },
            updatedAt = maxOfNullable(updatedAt, other.updatedAt),
        )
    }

    /** Merges the delta carried by [op]. Equivalent to `merge(op.toDelta())`. */
    public fun apply(op: Op): EntityState = merge(op.toDelta())

    /** True if the entity should be hidden from the app under [policy]. */
    public fun isDeleted(policy: DeletePolicy = DeletePolicy.DeleteWins): Boolean {
        val flag = deletion ?: return false
        if (flag.value != Value.Bool(true)) return false
        return when (policy) {
            DeletePolicy.DeleteWins -> true
            DeletePolicy.EditWins -> updatedAt == null || updatedAt < flag.stamp
        }
    }

    /** The value of last-writer-wins field [name], or null if it was never set. */
    public fun field(name: String): Value? = fields[name]?.value

    /** The value of counter field [name]; zero if it was never changed. */
    public fun counter(name: String): Long = counters[name]?.value ?: 0L

    /** The elements of set field [name]; empty if nothing was ever added. */
    public fun set(name: String): Set<Value> = sets[name]?.elements ?: emptySet()

    /**
     * The current values of multi-value field [name], newest first: empty if never written, one
     * value normally, several while concurrent writes are unresolved.
     */
    public fun values(name: String): List<Value> = registers[name]?.values ?: emptyList()

    /** The visible content of collaborative text field [name]; empty if nothing was ever typed. */
    public fun text(name: String): String = texts[name]?.text ?: ""

    public companion object {
        /** An entity nothing has been written to. */
        public val Empty: EntityState = EntityState()
    }
}

/** The CRDT delta this op contributes: a tiny [EntityState] that is merged into the entity. */
public fun Op.toDelta(): EntityState = when (val change = change) {
    is Change.Assign -> EntityState(fields = mapOf(change.field to LwwRegister(change.value, id)), updatedAt = id)
    Change.Delete -> EntityState(deletion = LwwRegister(Value.Bool(true), id))
    Change.Restore -> EntityState(deletion = LwwRegister(Value.Bool(false), id))
    is Change.CounterTotals -> EntityState(
        counters = mapOf(change.field to PnCounter.of(origin, change.positive, change.negative)),
        updatedAt = id,
    )
    is Change.SetAdd -> EntityState(sets = mapOf(change.field to OrSet.addDelta(change.element, id)), updatedAt = id)
    is Change.SetRemove -> EntityState(sets = mapOf(change.field to OrSet.removeDelta(change.tags)), updatedAt = id)
    is Change.MvAssign -> EntityState(
        registers = mapOf(change.field to MvRegister.assignDelta(change.value, id, change.replaces)),
        updatedAt = id,
    )
    is Change.TextInsert -> EntityState(
        texts = mapOf(change.field to TextCrdt.insertDelta(origin, change.start, change.after, change.text)),
        updatedAt = id,
    )
    is Change.TextRemove -> EntityState(texts = mapOf(change.field to TextCrdt.removeDelta(change.spans)), updatedAt = id)
}

/** Why applying an op did or did not change an entity. Shown in debugging tools. */
public enum class MergeDecision {
    /** The op changed the entity. */
    Applied,

    /** The op lost to a write with a later timestamp. */
    Superseded,

    /** The op's effect was already present: a duplicate delivery, or totals already exceeded. */
    NoChange,
}

/** The result of merging one op into an entity. */
public data class MergeResult(
    /** The entity after the merge. */
    public val state: EntityState,
    /** What happened. */
    public val decision: MergeDecision,
    /** For [MergeDecision.Superseded], the timestamp of the write that beat the op. */
    public val winner: Hlc? = null,
)

/** Merges [op] into this entity and reports what the merge decided. */
public fun EntityState.applyExplained(op: Op): MergeResult {
    val merged = apply(op)
    val winner: Hlc? = when (val change = op.change) {
        is Change.Assign -> fields[change.field]?.stamp?.takeIf { it > op.id }
        Change.Delete, Change.Restore -> deletion?.stamp?.takeIf { it > op.id }
        else -> null
    }
    val decision = when {
        winner != null -> MergeDecision.Superseded
        merged.withoutUpdatedAt() == withoutUpdatedAt() -> MergeDecision.NoChange
        else -> MergeDecision.Applied
    }
    return MergeResult(merged, decision, winner)
}

private fun EntityState.withoutUpdatedAt(): EntityState = if (updatedAt == null) this else copy(updatedAt = null)

private fun maxOfNullable(a: Hlc?, b: Hlc?): Hlc? = when {
    a == null -> b
    b == null -> a
    else -> if (a >= b) a else b
}

private inline fun <V : Any> mergeMaps(a: Map<String, V>, b: Map<String, V>, merge: (V, V) -> V): Map<String, V> {
    if (b.isEmpty()) return a
    if (a.isEmpty()) return b
    val result = HashMap<String, V>(a)
    for ((key, value) in b) {
        val existing = result[key]
        result[key] = if (existing == null) value else merge(existing, value)
    }
    return result
}
