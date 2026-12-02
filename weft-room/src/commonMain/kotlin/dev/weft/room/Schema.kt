package dev.weft.room

import dev.weft.core.DeletePolicy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/** How a synced column merges. */
public enum class ColumnKind {
    /** Last writer wins. */
    Field,

    /** PN-counter: increments from every device add up. */
    Counter,

    /** OR-Set of strings: per-element merge, add wins. */
    Set,

    /** Collaborative text: concurrent edits to different parts of the text are all kept. */
    Text,

    /**
     * Multi-value: the column shows the newest value, and the values of writes made at the same
     * time on other devices are kept for the app to resolve.
     */
    Conflict,
}

/** A synced column of a [SyncTable]. */
public data class SyncColumn(
    /** The column name in SQLite. */
    public val name: String,
    /** How it merges. */
    public val kind: ColumnKind = ColumnKind.Field,
)

/**
 * Describes one synced table. Usually generated from [Syncable] annotations by the KSP
 * processor; it can also be written by hand.
 */
public data class SyncTable(
    /** The table name in SQLite. */
    public val table: String,
    /** The single primary-key column. */
    public val primaryKey: String,
    /** The synced columns, not including the primary key. */
    public val columns: List<SyncColumn>,
    /** The name the table syncs under. */
    public val collection: String = table,
    /** How deletes and edits of the same row are reconciled. */
    public val deletePolicy: DeletePolicy = DeletePolicy.DeleteWins,
) {
    init {
        require(isIdentifier(table)) { "Unsupported table name '$table'" }
        require(isIdentifier(primaryKey)) { "Unsupported primary key column '$primaryKey' in $table" }
        require(collection.isNotEmpty()) { "collection must not be empty" }
        require(columns.none { it.name == primaryKey }) { "The primary key of $table must not be listed as a synced column" }
        require(columns.map { it.name }.toSet().size == columns.size) { "Duplicate column in $table" }
        columns.forEach { require(isIdentifier(it.name)) { "Unsupported column name '${it.name}' in $table" } }
    }

    internal companion object {
        /** Names are spliced into trigger SQL, so only plain identifiers are accepted. */
        fun isIdentifier(name: String): Boolean =
            name.isNotEmpty() && name.all { it.isLetterOrDigit() || it == '_' } && !name[0].isDigit() && !name.startsWith("weft_")
    }
}

/** The set of tables a `RoomSyncStore` keeps in sync. */
public interface WeftSchema {
    /** The synced tables. */
    public val tables: List<SyncTable>
}

/** Creates a [WeftSchema] from hand-written table descriptions. */
public fun WeftSchema(vararg tables: SyncTable): WeftSchema = object : WeftSchema {
    override val tables: List<SyncTable> = tables.toList()
}

/**
 * The text form of a [SyncSet] column: a JSON array of strings, sorted and without duplicates,
 * so the same set always produces the same text.
 */
public object SyncSets {
    private val serializer = ListSerializer(String.serializer())

    /** The text of an empty set. */
    public const val EMPTY: String = "[]"

    /** Encodes [elements] for storing in a [SyncSet] column. */
    public fun encode(elements: Collection<String>): String =
        if (elements.isEmpty()) EMPTY else Json.encodeToString(serializer, elements.toSet().sorted())

    /** Decodes the text of a [SyncSet] column. Null, blank or malformed text reads as empty. */
    public fun decode(text: String?): Set<String> {
        if (text.isNullOrBlank()) return emptySet()
        return try {
            Json.decodeFromString(serializer, text).toSet()
        } catch (_: Exception) {
            emptySet()
        }
    }

    /** Returns the column text after adding [element]. */
    public fun plus(text: String?, element: String): String = encode(decode(text) + element)

    /** Returns the column text after removing [element]. */
    public fun minus(text: String?, element: String): String = encode(decode(text) - element)
}
