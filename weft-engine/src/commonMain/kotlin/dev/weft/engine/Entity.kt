package dev.weft.engine

import dev.weft.core.EntityKey
import dev.weft.core.EntityState
import dev.weft.core.Hlc
import dev.weft.core.Value
import dev.weft.core.doubleOrNull
import dev.weft.core.longOrNull
import dev.weft.core.textOrNull

/** A read-only view of one merged entity, with typed accessors for its fields. */
public class Entity(
    /** The entity's collection and id. */
    public val key: EntityKey,
    /** The underlying CRDT state. */
    public val state: EntityState,
) {
    /** The entity's primary key. */
    public val id: String get() = key.entity

    /** Timestamp of the latest edit merged into this entity. */
    public val updatedAt: Hlc? get() = state.updatedAt

    /** The raw value of a last-writer-wins field, or null if never set. */
    public operator fun get(field: String): Value? = state.field(field)

    /** A string field, or null if unset, null or of another type. */
    public fun text(field: String): String? = state.field(field)?.textOrNull

    /** An integer field, or null if unset, null or of another type. */
    public fun long(field: String): Long? = state.field(field)?.longOrNull

    /** A float field, or null if unset, null or of another type. */
    public fun double(field: String): Double? = state.field(field)?.doubleOrNull

    /**
     * A boolean field, or null if unset, null or of another type. Integers 0 and 1 also read as
     * booleans, because that is how SQLite, and so the Room store, represents them.
     */
    public fun bool(field: String): Boolean? = when (val value = state.field(field)) {
        is Value.Bool -> value.value
        is Value.Int64 -> when (value.value) { 0L -> false; 1L -> true; else -> null }
        else -> null
    }

    /** The value of a counter field; zero if never changed. */
    public fun counter(field: String): Long = state.counter(field)

    /** The elements of a set field. */
    public fun set(field: String): Set<Value> = state.set(field)

    /** The string elements of a set field, sorted. */
    public fun strings(field: String): List<String> = state.set(field).mapNotNull { it.textOrNull }.sorted()

    /**
     * The current values of a multi-value field (one written with
     * [WriteScope.setKeepingConflicts]), newest first. Empty if never written, one value normally,
     * several while writes made on different devices without seeing each other are unresolved.
     */
    public fun values(field: String): List<Value> = state.values(field)

    /** True while a multi-value field holds more than one value. */
    public fun hasConflict(field: String): Boolean = state.registers[field]?.isConflicted == true

    /**
     * The content of a collaborative text field (one written with [WriteScope.editText]); empty
     * if nothing was ever typed. Unlike [text], concurrent edits to it are merged, not overwritten.
     */
    public fun mergedText(field: String): String = state.text(field)

    override fun equals(other: Any?): Boolean = other is Entity && key == other.key && state == other.state

    override fun hashCode(): Int = 31 * key.hashCode() + state.hashCode()

    override fun toString(): String = "Entity($key)"
}

/** Collects the writes of one [MemoryStore.write] transaction. */
public interface WriteScope {
    /** Sets a last-writer-wins field. */
    public fun set(key: EntityKey, field: String, value: Value)

    /** Deletes an entity. Its data is kept under a tombstone until restored. */
    public fun delete(key: EntityKey)

    /** Brings a deleted entity back. */
    public fun restore(key: EntityKey)

    /** Adds [delta] (which may be negative) to a counter field. */
    public fun increment(key: EntityKey, field: String, delta: Long = 1)

    /** Adds [element] to a set field. */
    public fun add(key: EntityKey, field: String, element: Value)

    /** Removes [element] from a set field. Does nothing if it is not there. */
    public fun remove(key: EntityKey, field: String, element: Value)

    /**
     * Writes [value] to multi-value [field]. Unlike [set], a write made on another device at the
     * same time is not overwritten: both values are kept ([Entity.values]) until someone writes
     * the field again, which replaces everything visible at that moment.
     */
    public fun setKeepingConflicts(key: EntityKey, field: String, value: Value)

    /** Writes a string to a multi-value field. */
    public fun setKeepingConflicts(key: EntityKey, field: String, value: String?): Unit = setKeepingConflicts(key, field, Value.of(value))

    /**
     * Makes collaborative text [field] read [newText], recording only the part that changed, so
     * edits made to other parts of the text on other devices survive the merge. Call it with the
     * whole content of a text box whenever that changes.
     */
    public fun editText(key: EntityKey, field: String, newText: String)

    /** Inserts [text] at position [index] of collaborative text [field]. */
    public fun insertText(key: EntityKey, field: String, index: Int, text: String)

    /** Removes [count] characters starting at position [index] of collaborative text [field]. */
    public fun deleteText(key: EntityKey, field: String, index: Int, count: Int)

    /** The entity as it stands inside this transaction, or null if nothing was written to it. */
    public fun read(key: EntityKey): Entity?

    /** Sets a string field. */
    public fun set(key: EntityKey, field: String, value: String?): Unit = set(key, field, Value.of(value))

    /** Sets an integer field. */
    public fun set(key: EntityKey, field: String, value: Long?): Unit = set(key, field, Value.of(value))

    /** Sets a boolean field. */
    public fun set(key: EntityKey, field: String, value: Boolean?): Unit = set(key, field, Value.of(value))

    /** Sets a float field. */
    public fun set(key: EntityKey, field: String, value: Double?): Unit = set(key, field, Value.of(value))

    /** Adds a string to a set field. */
    public fun add(key: EntityKey, field: String, element: String): Unit = add(key, field, Value.Text(element))

    /** Removes a string from a set field. */
    public fun remove(key: EntityKey, field: String, element: String): Unit = remove(key, field, Value.Text(element))
}
