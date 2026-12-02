package dev.weft.demo

import dev.weft.core.EntityKey
import dev.weft.core.textOrNull
import dev.weft.engine.Entity
import dev.weft.engine.MemoryStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * The board on Weft's document-style [MemoryStore]. Used by the browser client. It writes the
 * same collections and field names as the Room tables, so all three platforms share one board.
 */
class MemoryBoardRepository(private val store: MemoryStore) : BoardRepository {

    override val lists: Flow<List<BoardList>> = store.observe(BoardNames.LISTS).map { entities ->
        entities.mapNotNull(::toList).sortedWith(compareBy({ it.position }, { it.id }))
    }

    override val cards: Flow<List<Card>> = store.observe(BoardNames.CARDS).map { entities ->
        entities.mapNotNull(::toCard).sortedWith(compareBy({ it.position }, { it.id }))
    }

    override suspend fun addList(title: String) {
        val last = store.list(BoardNames.LISTS).mapNotNull(::toList).maxOfOrNull { it.position }
        writeList(BoardList(newId("list"), title, positionAt(listOfNotNull(last), 1)))
    }

    override suspend fun renameList(id: String, title: String) {
        store.write { set(list(id), BoardNames.TITLE, title) }
    }

    override suspend fun deleteList(id: String) {
        val orphans = store.list(BoardNames.CARDS).mapNotNull(::toCard).filter { it.listId == id }
        store.write {
            orphans.forEach { delete(card(it.id)) }
            delete(list(id))
        }
    }

    override suspend fun addCard(listId: String, title: String) {
        val last = cardsIn(listId).lastOrNull()?.position
        writeCard(Card(newId("card"), listId, title, false, positionAt(listOfNotNull(last), 1), 0, emptyList(), emptyList()))
    }

    override suspend fun renameCard(id: String, title: String) {
        store.write { set(card(id), BoardNames.TITLE, title) }
    }

    override suspend fun setDone(id: String, done: Boolean) {
        // Stored as 0/1, the way SQLite stores booleans, so Room clients read it natively.
        store.write { set(card(id), BoardNames.DONE, if (done) 1L else 0L) }
    }

    override suspend fun vote(id: String, delta: Long) {
        store.write { increment(card(id), BoardNames.VOTES, delta) }
    }

    override suspend fun toggleLabel(id: String, label: String) = toggle(id, BoardNames.LABELS, label)

    override suspend fun toggleAssignee(id: String, person: String) = toggle(id, BoardNames.ASSIGNEES, person)

    override suspend fun setNotes(id: String, notes: String) {
        store.write { editText(card(id), BoardNames.NOTES, notes) }
    }

    override suspend fun moveCard(id: String, toListId: String, index: Int) {
        val others = cardsIn(toListId).filter { it.id != id }.map { it.position }
        val position = positionAt(others, index)
        store.write {
            set(card(id), BoardNames.LIST_ID, toListId)
            set(card(id), BoardNames.POSITION, position)
        }
    }

    override suspend fun deleteCard(id: String) {
        store.write { delete(card(id)) }
    }

    private suspend fun toggle(id: String, field: String, element: String) {
        store.write {
            val present = read(card(id))?.strings(field)?.contains(element) == true
            if (present) remove(card(id), field, element) else add(card(id), field, element)
        }
    }

    private suspend fun cardsIn(listId: String): List<Card> =
        store.list(BoardNames.CARDS).mapNotNull(::toCard).filter { it.listId == listId }.sortedWith(compareBy({ it.position }, { it.id }))

    private suspend fun writeList(list: BoardList) {
        store.write {
            set(list(list.id), BoardNames.TITLE, list.title)
            set(list(list.id), BoardNames.POSITION, list.position)
        }
    }

    private suspend fun writeCard(card: Card) {
        store.write {
            val key = card(card.id)
            set(key, BoardNames.LIST_ID, card.listId)
            set(key, BoardNames.TITLE, card.title)
            set(key, BoardNames.DONE, if (card.done) 1L else 0L)
            set(key, BoardNames.POSITION, card.position)
            card.labels.forEach { add(key, BoardNames.LABELS, it) }
            card.assignees.forEach { add(key, BoardNames.ASSIGNEES, it) }
            if (card.notes.isNotEmpty()) editText(key, BoardNames.NOTES, card.notes)
        }
    }

    private fun list(id: String) = EntityKey(BoardNames.LISTS, id)

    private fun card(id: String) = EntityKey(BoardNames.CARDS, id)

    /** Rows whose mandatory fields have not all arrived yet are skipped, as the Room store does. */
    private fun toList(entity: Entity): BoardList? {
        return BoardList(entity.id, entity.text(BoardNames.TITLE) ?: return null, entity.text(BoardNames.POSITION) ?: return null)
    }

    private fun toCard(entity: Entity): Card? = Card(
        id = entity.id,
        listId = entity.text(BoardNames.LIST_ID) ?: return null,
        title = entity.text(BoardNames.TITLE) ?: return null,
        done = entity.bool(BoardNames.DONE) ?: false,
        position = entity.text(BoardNames.POSITION) ?: return null,
        votes = entity.counter(BoardNames.VOTES),
        labels = entity.set(BoardNames.LABELS).mapNotNull { it.textOrNull }.sorted(),
        assignees = entity.set(BoardNames.ASSIGNEES).mapNotNull { it.textOrNull }.sorted(),
        notes = entity.mergedText(BoardNames.NOTES),
    )
}
