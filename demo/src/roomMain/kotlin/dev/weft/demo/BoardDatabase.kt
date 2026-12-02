package dev.weft.demo

import androidx.room3.ColumnInfo
import androidx.room3.ConstructedBy
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.RoomDatabase
import androidx.room3.RoomDatabaseConstructor
import dev.weft.room.SyncCounter
import dev.weft.room.SyncOrder
import dev.weft.room.SyncSchema
import dev.weft.room.SyncSet
import dev.weft.room.SyncSets
import dev.weft.room.SyncText
import dev.weft.room.Syncable
import dev.weft.room.WeftSchema
import kotlinx.coroutines.flow.Flow

// This file is the whole "make my Room data sync" story: ordinary entities and DAOs, plus the
// @Syncable, @SyncCounter, @SyncSet, @SyncText and @SyncOrder annotations.

@Syncable
@Entity(tableName = "lists")
data class ListEntity(
    @PrimaryKey val id: String,
    val title: String,
    @SyncOrder val position: String,
)

@Syncable
@Entity(tableName = "cards")
data class CardEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "list_id") val listId: String,
    val title: String,
    val done: Boolean = false,
    @SyncOrder val position: String,
    @SyncCounter val votes: Long = 0,
    @SyncSet val labels: String = SyncSets.EMPTY,
    @SyncSet val assignees: String = SyncSets.EMPTY,
    @SyncText val notes: String = "",
)

@Dao
interface BoardDao {
    @Query("SELECT * FROM lists ORDER BY position, id")
    fun observeLists(): Flow<List<ListEntity>>

    @Query("SELECT * FROM cards ORDER BY position, id")
    fun observeCards(): Flow<List<CardEntity>>

    @Query("SELECT * FROM lists ORDER BY position, id")
    suspend fun lists(): List<ListEntity>

    @Query("SELECT * FROM cards WHERE list_id = :listId ORDER BY position, id")
    suspend fun cardsIn(listId: String): List<CardEntity>

    @Query("SELECT * FROM cards WHERE id = :id")
    suspend fun card(id: String): CardEntity?

    @Insert
    suspend fun insert(list: ListEntity)

    @Insert
    suspend fun insert(card: CardEntity)

    @Query("UPDATE lists SET title = :title WHERE id = :id")
    suspend fun renameList(id: String, title: String)

    @Query("DELETE FROM lists WHERE id = :id")
    suspend fun deleteList(id: String)

    @Query("DELETE FROM cards WHERE list_id = :listId")
    suspend fun deleteCardsIn(listId: String)

    @Query("UPDATE cards SET title = :title WHERE id = :id")
    suspend fun renameCard(id: String, title: String)

    @Query("UPDATE cards SET done = :done WHERE id = :id")
    suspend fun setDone(id: String, done: Boolean)

    // A relative update: the trigger sees the new value and Weft syncs the difference as a counter.
    @Query("UPDATE cards SET votes = votes + :delta WHERE id = :id")
    suspend fun vote(id: String, delta: Long)

    @Query("UPDATE cards SET labels = :labels WHERE id = :id")
    suspend fun setLabels(id: String, labels: String)

    @Query("UPDATE cards SET assignees = :assignees WHERE id = :id")
    suspend fun setAssignees(id: String, assignees: String)

    // The whole new text is written; Weft works out what changed and syncs only that.
    @Query("UPDATE cards SET notes = :notes WHERE id = :id")
    suspend fun setNotes(id: String, notes: String)

    @Query("UPDATE cards SET list_id = :listId, position = :position WHERE id = :id")
    suspend fun move(id: String, listId: String, position: String)

    @Query("DELETE FROM cards WHERE id = :id")
    suspend fun deleteCard(id: String)
}

@Database(entities = [ListEntity::class, CardEntity::class], version = 2, exportSchema = false)
@ConstructedBy(BoardDatabaseConstructor::class)
abstract class BoardDatabase : RoomDatabase() {
    abstract fun board(): BoardDao
}

/** Room generates the `actual` for each target. */
@Suppress("KotlinNoActualForExpect")
expect object BoardDatabaseConstructor : RoomDatabaseConstructor<BoardDatabase> {
    override fun initialize(): BoardDatabase
}

/** Weft's KSP processor generates the `actual` for each target from the annotated entities. */
@SyncSchema(entities = [ListEntity::class, CardEntity::class])
@Suppress("KotlinNoActualForExpect")
expect object BoardSchema : WeftSchema
