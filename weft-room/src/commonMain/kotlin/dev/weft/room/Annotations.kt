package dev.weft.room

import dev.weft.core.DeletePolicy
import kotlin.reflect.KClass

/**
 * Marks a Room `@Entity` as synced. Every column becomes a last-writer-wins field unless it
 * carries [SyncCounter], [SyncSet], [SyncText], [SyncKeepConflicts] or [SyncIgnore].
 *
 * The entity needs a single-column primary key (a `String` such as a UUID is recommended; an
 * auto-generated integer would collide across devices).
 *
 * @property collection the name the entity syncs under. Defaults to the table name. Every app
 *   that shares data must use the same name.
 * @property deletePolicy how a delete and an edit of the same row are reconciled.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class Syncable(
    val collection: String = "",
    val deletePolicy: DeletePolicy = DeletePolicy.DeleteWins,
)

/**
 * Marks an integer column as a counter. Change it with relative updates
 * (`UPDATE cards SET votes = votes + 1`); increments made on different devices all add up
 * instead of overwriting each other.
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.BINARY)
public annotation class SyncCounter

/**
 * Marks a text column as a set of strings, stored in the form produced by [SyncSets.encode].
 * Elements added on one device and removed on another merge per element, and a concurrent add
 * wins over a remove.
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.BINARY)
public annotation class SyncSet

/**
 * Marks a text column as collaborative text. Write the whole new text to it as usual
 * (`UPDATE cards SET notes = :notes`); Weft records only the part that changed, so edits made to
 * different parts of the text on different devices are merged instead of one overwriting the
 * other. Use it for notes and descriptions; short values such as titles are better left as
 * last-writer-wins fields.
 *
 * The column must be a `String`, non-null or nullable; null reads as empty text.
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.BINARY)
public annotation class SyncText

/**
 * Marks a column whose conflicts the app wants to see instead of having them decided silently.
 *
 * The column itself still shows the newest value, exactly as a plain column would. But when two
 * devices wrote it without seeing each other's write, the losing value is not discarded: ask
 * `RoomSyncStore.conflicts` for all of them and show them, merge them or let the user choose.
 * Writing the column again (with either value or a new one) resolves the conflict everywhere.
 *
 * Use it sparingly, for values where silently losing an edit is costly (a price, a status, a
 * meeting time). It costs a little more storage per write than a plain column.
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.BINARY)
public annotation class SyncKeepConflicts

/**
 * Documents that a text column holds a fractional-index order key (see
 * `dev.weft.core.crdt.FractionalIndex`). It syncs as a last-writer-wins field; sort by it and
 * then by primary key.
 */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.BINARY)
public annotation class SyncOrder

/** Excludes a column from sync. It must be nullable or have a default value. */
@Target(AnnotationTarget.PROPERTY, AnnotationTarget.FIELD)
@Retention(AnnotationRetention.BINARY)
public annotation class SyncIgnore

/**
 * Asks the Weft KSP processor to generate a [WeftSchema] for the listed [Syncable] entities.
 *
 * In a multiplatform module, put it on an `expect object` and the processor generates the
 * `actual` for each target, the same way Room generates database constructors:
 *
 * ```
 * @SyncSchema(entities = [Card::class, BoardList::class])
 * @Suppress("KotlinNoActualForExpect")
 * expect object BoardSchema : WeftSchema
 * ```
 *
 * On any other class or interface `Foo`, the processor generates `object Foo_WeftSchema`.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
public annotation class SyncSchema(val entities: Array<KClass<*>>)
