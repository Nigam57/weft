package dev.weft.demo

import dev.weft.core.EntityKey
import dev.weft.core.Hlc
import dev.weft.core.NodeId
import dev.weft.core.Op
import dev.weft.core.Ops
import dev.weft.core.Value
import dev.weft.core.crdt.FractionalIndex
import kotlin.random.Random
import kotlinx.coroutines.flow.Flow

/** A column of the board. */
data class BoardList(val id: String, val title: String, val position: String)

/** A card on the board. */
data class Card(
    val id: String,
    val listId: String,
    val title: String,
    val done: Boolean,
    val position: String,
    val votes: Long,
    val labels: List<String>,
    val assignees: List<String>,
    val notes: String = "",
)

/** Names shared by every client so that Room tables and in-memory collections line up. */
object BoardNames {
    const val LISTS = "lists"
    const val CARDS = "cards"
    const val TITLE = "title"
    const val POSITION = "position"
    const val LIST_ID = "list_id"
    const val DONE = "done"
    const val VOTES = "votes"
    const val LABELS = "labels"
    const val ASSIGNEES = "assignees"
    const val NOTES = "notes"

    val LABEL_CHOICES = listOf("bug", "feature", "urgent", "design")
    val PEOPLE = listOf("Ada", "Grace", "Linus")
}

/**
 * Everything the UI does to the board. Implemented once on Room (Android, Desktop) and once on
 * the in-memory store (browser); the UI cannot tell them apart.
 */
interface BoardRepository {
    /** Lists in display order. */
    val lists: Flow<List<BoardList>>

    /** All cards in display order. */
    val cards: Flow<List<Card>>

    suspend fun addList(title: String)
    suspend fun renameList(id: String, title: String)
    suspend fun deleteList(id: String)
    suspend fun addCard(listId: String, title: String)
    suspend fun renameCard(id: String, title: String)
    suspend fun setDone(id: String, done: Boolean)
    suspend fun vote(id: String, delta: Long)
    suspend fun toggleLabel(id: String, label: String)
    suspend fun toggleAssignee(id: String, person: String)

    /**
     * Makes the card's notes read [notes]. Notes are collaborative text: only the part that
     * changed is recorded, so edits made elsewhere to other parts of the notes are kept.
     */
    suspend fun setNotes(id: String, notes: String)

    /** Moves a card to position [index] of [toListId], counting the other cards of that list. */
    suspend fun moveCard(id: String, toListId: String, index: Int)
    suspend fun deleteCard(id: String)
}

/**
 * The starter board. Every client applies the same ops, with the same fixed ids and timestamps
 * from the dawn of time, so seeding is idempotent, needs no server, and loses to any real edit.
 */
object Seed {
    private val node = NodeId("seed")

    /** The ops that create the starter board. */
    val ops: List<Op> by lazy {
        var counter = 0
        fun stamp() = Hlc(1, counter++, node)
        buildList {
            for (list in lists) {
                val key = EntityKey(BoardNames.LISTS, list.id)
                add(Ops.assign(stamp(), key, BoardNames.TITLE, Value.Text(list.title)))
                add(Ops.assign(stamp(), key, BoardNames.POSITION, Value.Text(list.position)))
            }
            for (card in cards) {
                val key = EntityKey(BoardNames.CARDS, card.id)
                add(Ops.assign(stamp(), key, BoardNames.LIST_ID, Value.Text(card.listId)))
                add(Ops.assign(stamp(), key, BoardNames.TITLE, Value.Text(card.title)))
                add(Ops.assign(stamp(), key, BoardNames.DONE, Value.Int64(0)))
                add(Ops.assign(stamp(), key, BoardNames.POSITION, Value.Text(card.position)))
                card.labels.forEach { add(Ops.add(stamp(), key, BoardNames.LABELS, Value.Text(it))) }
                card.assignees.forEach { add(Ops.add(stamp(), key, BoardNames.ASSIGNEES, Value.Text(it))) }
                if (card.notes.isNotEmpty()) add(Ops.insertText(stamp(), key, BoardNames.NOTES, 0, card.notes, null))
            }
        }
    }

    val lists = FractionalIndex.nBetween(null, null, 3).let { keys ->
        listOf(BoardList("list-todo", "To do", keys[0]), BoardList("list-doing", "Doing", keys[1]), BoardList("list-done", "Done", keys[2]))
    }
    val cards = FractionalIndex.nBetween(null, null, 3).let { keys ->
        listOf(
            Card("card-welcome", "list-todo", "Drag me to another list", false, keys[0], 0, listOf("feature"), emptyList(), "Notes are collaborative text."),
            Card("card-offline", "list-todo", "Switch on \"Work offline\", edit, then reconnect", false, keys[1], 0, emptyList(), emptyList()),
            Card("card-inspect", "list-doing", "Open the inspector to watch ops merge", false, keys[2], 0, listOf("design"), listOf("Ada")),
        )
    }
}

internal fun newId(prefix: String, random: Random = Random.Default): String =
    prefix + "-" + buildString(12) { repeat(12) { append("0123456789abcdefghijklmnopqrstuvwxyz"[random.nextInt(36)]) } }

/**
 * The order key for a card dropped at [index] among [others], the destination list's cards
 * without the moved one. Jitter keeps two devices dropping at the same spot from colliding.
 */
internal fun positionAt(others: List<String>, index: Int, random: Random = Random.Default): String {
    val at = index.coerceIn(0, others.size)
    val before = others.getOrNull(at - 1)
    val after = others.getOrNull(at)
    // Two cards can end up with the same key after a concurrent insert; nothing fits between
    // equal keys, so extend the shared key instead. The id tie-break keeps the order stable.
    if (before != null && after != null && before >= after) return before + "V"
    return FractionalIndex.between(before, after, random)
}
