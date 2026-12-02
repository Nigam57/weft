package dev.weft.core

import dev.weft.core.crdt.TextId
import dev.weft.core.crdt.TextSpan
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One change to one entity, as recorded in the op log and sent between replicas.
 *
 * An op is a *delta*: a small piece of CRDT state that is merged into the entity. Because the
 * merge is commutative, associative and idempotent, ops can be delivered in any order, more than
 * once, and in any batching, and every replica that has the same set of ops has the same state.
 *
 * @property id the timestamp issued for this op. It is unique, so it doubles as the op's identity.
 * @property collection the collection (table) the entity belongs to.
 * @property entity the entity's primary key within [collection].
 * @property change what the op does.
 */
@Serializable
public data class Op(
    @SerialName("id") public val id: Hlc,
    @SerialName("c") public val collection: String,
    @SerialName("e") public val entity: String,
    @SerialName("ch") public val change: Change,
) {
    /** The replica that created this op. */
    public val origin: NodeId get() = id.node

    /** Identifies the entity this op targets. */
    public val key: EntityKey get() = EntityKey(collection, entity)
}

/** Identifies one entity: a collection and a primary key within it. */
@Serializable
public data class EntityKey(
    @SerialName("c") public val collection: String,
    @SerialName("e") public val entity: String,
) : Comparable<EntityKey> {
    override fun compareTo(other: EntityKey): Int {
        val byCollection = collection.compareTo(other.collection)
        return if (byCollection != 0) byCollection else entity.compareTo(other.entity)
    }

    override fun toString(): String = "$collection/$entity"
}

/** What an [Op] does to its entity. */
@Serializable
public sealed interface Change {

    /** Sets a last-writer-wins field. The op's timestamp decides which write wins. */
    @Serializable
    @SerialName("set")
    public data class Assign(
        @SerialName("f") public val field: String,
        @SerialName("v") public val value: Value,
    ) : Change

    /** Marks the entity deleted. Its fields are kept so that a later [Restore] brings them back. */
    @Serializable
    @SerialName("del")
    public data object Delete : Change

    /** Clears a deletion. Competes with [Delete] as last-writer-wins. */
    @Serializable
    @SerialName("res")
    public data object Restore : Change

    /**
     * Publishes the op's origin replica's running totals for a counter field.
     *
     * The op carries totals, not the amount of one increment. Merging takes the maximum, so a
     * duplicated or reordered op can never be counted twice.
     */
    @Serializable
    @SerialName("cnt")
    public data class CounterTotals(
        @SerialName("f") public val field: String,
        @SerialName("p") public val positive: Long,
        @SerialName("n") public val negative: Long,
    ) : Change

    /** Adds [element] to a set field. The op's timestamp is the add's unique tag. */
    @Serializable
    @SerialName("add")
    public data class SetAdd(
        @SerialName("f") public val field: String,
        @SerialName("v") public val element: Value,
    ) : Change

    /** Removes the add [tags] that the origin replica had observed for an element of a set field. */
    @Serializable
    @SerialName("rem")
    public data class SetRemove(
        @SerialName("f") public val field: String,
        @SerialName("t") public val tags: List<Hlc>,
    ) : Change

    /**
     * Writes a multi-value field. The op's timestamp is the write's unique tag; [replaces] names
     * the writes the origin replica could see, which this one supersedes. Writes that do not
     * name each other were concurrent, and both of their values are kept.
     */
    @Serializable
    @SerialName("mv")
    public data class MvAssign(
        @SerialName("f") public val field: String,
        @SerialName("v") public val value: Value,
        @SerialName("t") public val replaces: List<Hlc> = emptyList(),
    ) : Change

    /**
     * Inserts [text] into a collaborative text field, after the character [after] (null for the
     * start of the text). The inserted characters are numbered from [start] and belong to the
     * op's origin replica.
     */
    @Serializable
    @SerialName("tin")
    public data class TextInsert(
        @SerialName("f") public val field: String,
        @SerialName("s") public val start: Long,
        @SerialName("a") public val after: TextId? = null,
        @SerialName("t") public val text: String,
    ) : Change

    /** Removes the characters named by [spans] from a collaborative text field. */
    @Serializable
    @SerialName("trm")
    public data class TextRemove(
        @SerialName("f") public val field: String,
        @SerialName("s") public val spans: List<TextSpan>,
    ) : Change
}

/** The field this change targets, or null for whole-entity changes. */
public val Change.fieldOrNull: String?
    get() = when (this) {
        is Change.Assign -> field
        is Change.CounterTotals -> field
        is Change.SetAdd -> field
        is Change.SetRemove -> field
        is Change.MvAssign -> field
        is Change.TextInsert -> field
        is Change.TextRemove -> field
        Change.Delete, Change.Restore -> null
    }
