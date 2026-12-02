package dev.weft.room

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Database
import androidx.room3.Entity
import androidx.room3.Ignore
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.Update
import androidx.room3.Upsert
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.weft.core.DeletePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow

@Syncable
@Entity(tableName = "cards")
data class Card(
    @PrimaryKey val id: String,
    val title: String,
    val done: Boolean = false,
    @ColumnInfo(name = "list_id") val listId: String? = null,
    @SyncOrder val position: String = "a0",
    @SyncCounter val votes: Long = 0,
    @SyncSet val labels: String = SyncSets.EMPTY,
    val estimate: Double? = null,
    @SyncText val notes: String = "",
    @SyncKeepConflicts val status: String? = null,
    @SyncIgnore @ColumnInfo(name = "expanded_locally") val expandedLocally: Boolean? = null,
) {
    @Ignore
    var transientNote: String = ""
}

@Syncable(collection = "notes-v1", deletePolicy = DeletePolicy.EditWins)
@Entity
data class Note(
    @PrimaryKey val id: Long,
    val body: String,
)

@Dao
interface CardDao {
    @Insert suspend fun insert(card: Card)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun insertOrReplace(card: Card)
    @Upsert suspend fun upsert(card: Card)
    @Update suspend fun update(card: Card)
    @Query("DELETE FROM cards WHERE id = :id") suspend fun delete(id: String)
    @Query("SELECT * FROM cards WHERE id = :id") suspend fun get(id: String): Card?
    @Query("SELECT * FROM cards ORDER BY position, id") suspend fun all(): List<Card>
    @Query("SELECT * FROM cards ORDER BY position, id") fun observeAll(): Flow<List<Card>>
    @Query("UPDATE cards SET title = :title WHERE id = :id") suspend fun rename(id: String, title: String)
    @Query("UPDATE cards SET votes = votes + :delta WHERE id = :id") suspend fun vote(id: String, delta: Long)
    @Query("UPDATE cards SET labels = :labels WHERE id = :id") suspend fun setLabels(id: String, labels: String)
    @Query("UPDATE cards SET notes = :notes WHERE id = :id") suspend fun setNotes(id: String, notes: String)
    @Query("UPDATE cards SET status = :status WHERE id = :id") suspend fun setStatus(id: String, status: String?)
    @Query("UPDATE cards SET position = :position WHERE id = :id") suspend fun move(id: String, position: String)
    @Query("UPDATE cards SET done = :done, title = title WHERE id = :id") suspend fun setDone(id: String, done: Boolean)
    @Query("UPDATE cards SET expanded_locally = :expanded WHERE id = :id") suspend fun setExpanded(id: String, expanded: Boolean)
    @Query("UPDATE cards SET id = :newId WHERE id = :id") suspend fun changeId(id: String, newId: String)
}

@Dao
interface NoteDao {
    @Insert suspend fun insert(note: Note)
    @Query("SELECT * FROM Note ORDER BY id") suspend fun all(): List<Note>
    @Query("DELETE FROM Note WHERE id = :id") suspend fun delete(id: Long)
    @Query("UPDATE Note SET body = :body WHERE id = :id") suspend fun edit(id: Long, body: String)
}

@SyncSchema(entities = [Card::class, Note::class])
@Database(entities = [Card::class, Note::class], version = 1, exportSchema = false)
abstract class TestDatabase : RoomDatabase() {
    abstract fun cards(): CardDao
    abstract fun notes(): NoteDao
}

/** Opens a database file, or an in-memory database when [path] is null. */
fun openTestDatabase(path: String? = null): TestDatabase {
    val builder = if (path == null) Room.inMemoryDatabaseBuilder<TestDatabase>() else Room.databaseBuilder<TestDatabase>(path)
    return builder.setDriver(BundledSQLiteDriver()).setQueryCoroutineContext(Dispatchers.IO).build()
}
