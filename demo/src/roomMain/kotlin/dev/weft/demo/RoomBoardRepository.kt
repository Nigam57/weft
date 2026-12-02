package dev.weft.demo

import androidx.room3.RoomDatabase
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import dev.weft.engine.ManualConnectivity
import dev.weft.engine.SyncEngine
import dev.weft.engine.Transport
import dev.weft.room.RoomSyncStore
import dev.weft.room.SyncSets
import dev.weft.transport.ktor.KtorTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** The board on Room. Plain DAO calls; none of this code knows that the data syncs. */
class RoomBoardRepository(private val dao: BoardDao) : BoardRepository {

    override val lists: Flow<List<BoardList>> = dao.observeLists().map { rows -> rows.map { BoardList(it.id, it.title, it.position) } }

    override val cards: Flow<List<Card>> = dao.observeCards().map { rows -> rows.map(::toCard) }

    override suspend fun addList(title: String) {
        val last = dao.lists().lastOrNull()?.position
        dao.insert(ListEntity(newId("list"), title, positionAt(listOfNotNull(last), 1)))
    }

    override suspend fun renameList(id: String, title: String) = dao.renameList(id, title)

    override suspend fun deleteList(id: String) {
        dao.deleteCardsIn(id)
        dao.deleteList(id)
    }

    override suspend fun addCard(listId: String, title: String) {
        val last = dao.cardsIn(listId).lastOrNull()?.position
        dao.insert(CardEntity(newId("card"), listId, title, position = positionAt(listOfNotNull(last), 1)))
    }

    override suspend fun renameCard(id: String, title: String) = dao.renameCard(id, title)

    override suspend fun setDone(id: String, done: Boolean) = dao.setDone(id, done)

    override suspend fun vote(id: String, delta: Long) = dao.vote(id, delta)

    override suspend fun toggleLabel(id: String, label: String) {
        val card = dao.card(id) ?: return
        val labels = SyncSets.decode(card.labels)
        dao.setLabels(id, SyncSets.encode(if (label in labels) labels - label else labels + label))
    }

    override suspend fun toggleAssignee(id: String, person: String) {
        val card = dao.card(id) ?: return
        val assignees = SyncSets.decode(card.assignees)
        dao.setAssignees(id, SyncSets.encode(if (person in assignees) assignees - person else assignees + person))
    }

    override suspend fun setNotes(id: String, notes: String) = dao.setNotes(id, notes)

    override suspend fun moveCard(id: String, toListId: String, index: Int) {
        val others = dao.cardsIn(toListId).filter { it.id != id }.map { it.position }
        dao.move(id, toListId, positionAt(others, index))
    }

    override suspend fun deleteCard(id: String) = dao.deleteCard(id)

    private fun toCard(row: CardEntity) = Card(
        row.id, row.listId, row.title, row.done, row.position, row.votes,
        SyncSets.decode(row.labels).sorted(), SyncSets.decode(row.assignees).sorted(), row.notes,
    )
}

/** Finishes a platform's database builder with the settings every platform shares. */
fun RoomDatabase.Builder<BoardDatabase>.buildBoardDatabase(): BoardDatabase =
    // The demo's data lives on the server, so a schema change simply starts from an empty database.
    setDriver(BundledSQLiteDriver()).setQueryCoroutineContext(Dispatchers.IO).fallbackToDestructiveMigration(dropAllTables = true).build()

/** A demo client whose data lives in a Room database. Used on Android and Desktop. */
fun roomClient(
    name: String,
    database: BoardDatabase,
    server: ServerSettings,
    transport: Transport = KtorTransport(server.url, server.token),
    online: Boolean = true,
): DemoClient {
    val store = RoomSyncStore(database, BoardSchema)
    val connectivity = ManualConnectivity(online)
    return DemoClient(
        name = name,
        repository = RoomBoardRepository(database.board()),
        store = store,
        inspector = store,
        engine = SyncEngine(store, transport, connectivity = connectivity),
        connectivity = connectivity,
        server = server,
        background = { scope -> store.startCapturing(scope) },
    )
}
