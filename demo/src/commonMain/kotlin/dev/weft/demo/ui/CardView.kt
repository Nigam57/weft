package dev.weft.demo.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.weft.compose.PendingBadge
import dev.weft.demo.BoardNames
import dev.weft.demo.BoardRepository
import dev.weft.demo.Card
import kotlinx.coroutines.delay

/** Tracks one card drag: where it started, how far it has moved, and where it would land. */
internal class DragController {
    var origin = Offset.Zero
    val cardBounds = HashMap<String, Rect>()
    val listBounds = HashMap<String, Rect>()

    var dragging by mutableStateOf<Card?>(null)
        private set
    var start by mutableStateOf(Rect.Zero)
        private set
    var offset by mutableStateOf(Offset.Zero)

    private val pointer: Offset get() = start.center + offset

    fun begin(card: Card) {
        start = cardBounds[card.id] ?: return
        offset = Offset.Zero
        dragging = card
    }

    /** The list under the dragged card, or the nearest one if it is between lists. */
    fun targetList(): String? {
        val x = pointer.x
        return listBounds.entries.firstOrNull { x >= it.value.left && x <= it.value.right }?.key
            ?: listBounds.entries.minByOrNull { minOf(kotlin.math.abs(x - it.value.left), kotlin.math.abs(x - it.value.right)) }?.key
    }

    /** Ends the drag and returns the destination list and index, or null if nothing was dragged. */
    fun finish(cardsByList: Map<String, List<Card>>): Pair<String, Int>? {
        val card = dragging ?: return null
        val list = targetList()
        val y = pointer.y
        val index = cardsByList[list].orEmpty().filter { it.id != card.id }.count { (cardBounds[it.id]?.center?.y ?: Float.MAX_VALUE) < y }
        dragging = null
        return list?.let { it to index }
    }

    fun cancel() {
        dragging = null
    }
}

@Composable
internal fun CardView(
    card: Card,
    pending: Boolean,
    drag: DragController,
    act: (suspend BoardRepository.() -> Unit) -> Unit,
    onDrop: (listId: String, index: Int) -> Unit,
    cardsByList: Map<String, List<Card>>,
    previousList: String?,
    nextList: String?,
    indexInList: Int,
    lastInList: Boolean,
) {
    var expanded by remember { mutableStateOf(false) }
    val currentCard by rememberUpdatedState(card)
    val currentCards by rememberUpdatedState(cardsByList)
    val currentDrop by rememberUpdatedState(onDrop)
    DisposableEffect(card.id) { onDispose { drag.cardBounds.remove(card.id) } }

    Column(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { drag.cardBounds[card.id] = it.boundsInRoot() }
            .alpha(if (drag.dragging?.id == card.id) 0.3f else 1f),
    ) {
        CardSummary(
            card = card,
            pending = pending,
            onToggleDone = { act { setDone(card.id, !card.done) } },
            onClick = { expanded = !expanded },
            handle = {
                DragHandle(
                    Modifier.pointerInput(card.id) {
                        detectDragGestures(
                            onDragStart = { drag.begin(currentCard) },
                            onDrag = { change, amount -> change.consume(); drag.offset += amount },
                            onDragEnd = { drag.finish(currentCards)?.let { (list, index) -> currentDrop(list, index) } },
                            onDragCancel = { drag.cancel() },
                        )
                    },
                )
            },
            footer = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    OutlinedButton(onClick = { act { vote(card.id, 1) } }, modifier = Modifier.semantics { contentDescription = "Vote up" }) { Text("+1") }
                    Text("${card.votes} votes", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(horizontal = 6.dp))
                    TextButton(onClick = { act { vote(card.id, -1) } }, modifier = Modifier.semantics { contentDescription = "Vote down" }) { Text("-1") }
                }
            },
            details = if (!expanded) null else ({
                CardEditor(card, act, previousList, nextList, indexInList, lastInList, onClose = { expanded = false })
            }),
        )
    }
}

/** The card as shown on the board. Also used, without interaction, as the image that follows a drag. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CardSummary(
    card: Card,
    pending: Boolean,
    handle: @Composable () -> Unit,
    onToggleDone: () -> Unit,
    onClick: () -> Unit,
    footer: (@Composable () -> Unit)? = null,
    details: (@Composable () -> Unit)? = null,
) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(10.dp)),
    ) {
        Column(Modifier.padding(start = 4.dp, end = 10.dp, top = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = card.done, onCheckedChange = { onToggleDone() })
                Text(
                    card.title,
                    style = MaterialTheme.typography.bodyLarge,
                    textDecoration = if (card.done) TextDecoration.LineThrough else null,
                    color = if (card.done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f).clickable(onClickLabel = "Edit card", onClick = onClick).padding(vertical = 6.dp),
                )
                handle()
            }
            if (card.notes.isNotBlank()) {
                Text(
                    card.notes,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 12.dp),
                )
            }
            if (card.labels.isNotEmpty() || card.assignees.isNotEmpty() || pending) {
                FlowRow(Modifier.padding(start = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    card.labels.forEach { Pill(it, labelColor(it)) }
                    card.assignees.forEach { Pill("@$it", MaterialTheme.colorScheme.onSurfaceVariant) }
                    PendingBadge(pending, Modifier.padding(vertical = 2.dp))
                }
            }
            if (footer != null) Box(Modifier.padding(start = 8.dp)) { footer() }
            if (details != null) {
                HorizontalDivider(Modifier.padding(start = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Box(Modifier.padding(start = 8.dp)) { details() }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CardEditor(
    card: Card,
    act: (suspend BoardRepository.() -> Unit) -> Unit,
    previousList: String?,
    nextList: String?,
    indexInList: Int,
    lastInList: Boolean,
    onClose: () -> Unit,
) {
    var title by remember(card.title) { mutableStateOf(card.title) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(title, { title = it }, label = { Text("Title") }, modifier = Modifier.fillMaxWidth())
        if (title.trim() != card.title && title.isNotBlank()) {
            TextButton(onClick = { act { renameCard(card.id, title.trim()) } }) { Text("Save title") }
        }
        NotesField(card, act)
        Text("Labels", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BoardNames.LABEL_CHOICES.forEach { label ->
                FilterChip(selected = label in card.labels, onClick = { act { toggleLabel(card.id, label) } }, label = { Text(label) })
            }
        }
        Text("Assignees", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            BoardNames.PEOPLE.forEach { person ->
                FilterChip(selected = person in card.assignees, onClick = { act { toggleAssignee(card.id, person) } }, label = { Text(person) })
            }
        }
        // Everything a drag can do is also available as buttons, for keyboards and screen readers.
        Text("Move", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            TextButton(enabled = indexInList > 0, onClick = { act { moveCard(card.id, card.listId, indexInList - 1) } }) { Text("Up") }
            TextButton(enabled = !lastInList, onClick = { act { moveCard(card.id, card.listId, indexInList + 1) } }) { Text("Down") }
            TextButton(enabled = previousList != null, onClick = { act { moveCard(card.id, previousList!!, Int.MAX_VALUE) } }) { Text("Previous list") }
            TextButton(enabled = nextList != null, onClick = { act { moveCard(card.id, nextList!!, Int.MAX_VALUE) } }) { Text("Next list") }
        }
        Row {
            TextButton(onClick = onClose) { Text("Close") }
            Spacer(Modifier.weight(1f))
            TextButton(onClick = { act { deleteCard(card.id) } }) { Text("Delete card", color = MaterialTheme.colorScheme.error) }
        }
    }
}

/**
 * Notes are saved on every keystroke rather than with a button. Each save is diffed against the
 * text as it then stands on this device, so saving promptly is what keeps an edit from another
 * device from being mistaken for something this user deleted.
 */
@Composable
private fun NotesField(card: Card, act: (suspend BoardRepository.() -> Unit) -> Unit) {
    var field by remember(card.id) { mutableStateOf(TextFieldValue(card.notes)) }
    // The latest text written here that the store has not yet shown back.
    var awaiting by remember(card.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(card.notes, awaiting) {
        val expected = awaiting
        if (expected != null) {
            // Older keystrokes echo back first; wait for the latest, but not for ever, because a
            // merge with an edit from another device can mean the store never shows exactly this text.
            if (card.notes != expected) delay(800)
            awaiting = null
        }
        if (card.notes != field.text) {
            val cursor = field.selection.end.coerceAtMost(card.notes.length)
            field = TextFieldValue(card.notes, TextRange(cursor))
        }
    }
    OutlinedTextField(
        value = field,
        onValueChange = { next ->
            val changed = next.text != field.text
            field = next
            if (changed) {
                awaiting = next.text
                act { setNotes(card.id, next.text) }
            }
        },
        label = { Text("Notes (merged as you type)") },
        minLines = 2,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun Pill(text: String, color: Color) {
    Text(
        text,
        Modifier.background(color.copy(alpha = 0.14f), RoundedCornerShape(50)).padding(horizontal = 8.dp, vertical = 2.dp),
        style = MaterialTheme.typography.labelSmall,
        color = color,
    )
}

/** Six dots, drawn rather than typed so the handle looks the same with any font. */
@Composable
private fun DragHandle(modifier: Modifier) {
    val color = MaterialTheme.colorScheme.outline
    Canvas(modifier.size(width = 28.dp, height = 36.dp).semantics { contentDescription = "Drag to move" }) {
        val radius = 1.6.dp.toPx()
        val gapX = 7.dp.toPx()
        val gapY = 7.dp.toPx()
        val left = center.x - gapX / 2
        for (row in -1..1) {
            for (column in 0..1) drawCircle(color, radius, Offset(left + column * gapX, center.y + row * gapY))
        }
    }
}
