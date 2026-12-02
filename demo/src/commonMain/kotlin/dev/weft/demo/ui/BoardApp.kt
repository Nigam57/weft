package dev.weft.demo.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import dev.weft.compose.SyncInspector
import dev.weft.compose.SyncStatusIndicator
import dev.weft.compose.collectAsSyncState
import dev.weft.compose.collectPendingEntities
import dev.weft.compose.collectRecentOps
import dev.weft.demo.BoardList
import dev.weft.demo.BoardRepository
import dev.weft.demo.Card
import dev.weft.demo.DemoClient
import dev.weft.demo.cardKey
import dev.weft.engine.SyncState
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/** The whole demo screen for one client. */
@Composable
fun BoardApp(client: DemoClient, dark: Boolean? = null, inspectorInitiallyOpen: Boolean = false) {
    val scope = rememberCoroutineScope()
    val lists by client.repository.lists.collectAsState(emptyList())
    val cards by client.repository.cards.collectAsState(emptyList())
    val sync by client.engine.collectAsSyncState()
    val pending by client.inspector.collectPendingEntities()
    val online by client.connectivity.online.collectAsState()
    var showInspector by remember { mutableStateOf(inspectorInitiallyOpen) }
    val act: (suspend BoardRepository.() -> Unit) -> Unit = { block -> scope.launch { client.repository.block() } }

    val themed: @Composable (@Composable () -> Unit) -> Unit = { content -> if (dark == null) BoardTheme(content = content) else BoardTheme(dark, content) }
    themed {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize()) {
                TopBar(
                    name = client.name,
                    sync = sync,
                    offline = !online,
                    onOffline = { client.connectivity.setOnline(!it) },
                    inspectorOpen = showInspector,
                    onInspector = { showInspector = !showInspector },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                BoxWithConstraints(Modifier.fillMaxSize()) {
                    val wide = maxWidth >= 840.dp
                    Row(Modifier.fillMaxSize()) {
                        if (wide || !showInspector) {
                            Board(
                                lists = lists,
                                cards = cards,
                                pendingCards = pending.filter { it.collection == cardKey("").collection }.mapTo(HashSet()) { it.entity },
                                act = act,
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                        if (showInspector) {
                            InspectorPanel(client, sync, if (wide) Modifier.width(400.dp).fillMaxHeight() else Modifier.fillMaxSize())
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TopBar(name: String, sync: SyncState, offline: Boolean, onOffline: (Boolean) -> Unit, inspectorOpen: Boolean, onInspector: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column {
            Text("Weft Board", style = MaterialTheme.typography.titleLarge)
            Text(name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        SyncStatusIndicator(sync, onClick = onInspector)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Switch(checked = offline, onCheckedChange = onOffline, modifier = Modifier.semantics { contentDescription = "Work offline" })
            Text("Work offline", style = MaterialTheme.typography.labelLarge)
        }
        TextButton(onClick = onInspector) { Text(if (inspectorOpen) "Hide inspector" else "Inspector") }
    }
}

@Composable
private fun Board(lists: List<BoardList>, cards: List<Card>, pendingCards: Set<String>, act: (suspend BoardRepository.() -> Unit) -> Unit, modifier: Modifier) {
    val drag = remember { DragController() }
    val density = LocalDensity.current
    val byList = remember(cards) { cards.groupBy { it.listId } }
    val target = drag.dragging?.let { drag.targetList() }

    Box(modifier.onGloballyPositioned { drag.origin = it.positionInRoot() }) {
        Row(
            Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.Top,
        ) {
            lists.forEachIndexed { index, list ->
                key(list.id) {
                    val inList = byList[list.id].orEmpty()
                    Column(
                        Modifier
                            .width(300.dp)
                            .onGloballyPositioned { drag.listBounds[list.id] = it.boundsInRoot() }
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f), RoundedCornerShape(14.dp))
                            .border(
                                2.dp,
                                if (target == list.id) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Transparent,
                                RoundedCornerShape(14.dp),
                            )
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ListHeader(list, inList.size, onRename = { title -> act { renameList(list.id, title) } }, onDelete = { act { deleteList(list.id) } })
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            inList.forEachIndexed { position, card ->
                                key(card.id) {
                                    CardView(
                                        card = card,
                                        pending = card.id in pendingCards,
                                        drag = drag,
                                        act = act,
                                        onDrop = { listId, at -> act { moveCard(card.id, listId, at) } },
                                        cardsByList = byList,
                                        previousList = lists.getOrNull(index - 1)?.id,
                                        nextList = lists.getOrNull(index + 1)?.id,
                                        indexInList = position,
                                        lastInList = position == inList.lastIndex,
                                    )
                                }
                            }
                        }
                        AddField("Add a card", onAdd = { title -> act { addCard(list.id, title) } })
                    }
                }
            }
            Column(Modifier.width(260.dp)) { AddField("Add a list", onAdd = { title -> act { addList(title) } }) }
        }

        // The card being dragged is drawn here, above everything, so the lists' scrolling cannot clip it.
        drag.dragging?.let { card ->
            Box(
                Modifier
                    .offset { IntOffset((drag.start.left - drag.origin.x + drag.offset.x).roundToInt(), (drag.start.top - drag.origin.y + drag.offset.y).roundToInt()) }
                    .width(with(density) { drag.start.width.toDp() })
                    .zIndex(10f)
                    .shadow(12.dp, RoundedCornerShape(10.dp)),
            ) { CardSummary(card, pending = false, handle = {}, onToggleDone = {}, onClick = {}) }
        }
    }
}

@Composable
private fun ListHeader(list: BoardList, count: Int, onRename: (String) -> Unit, onDelete: () -> Unit) {
    var editing by remember { mutableStateOf(false) }
    if (editing) {
        var text by remember(list.title) { mutableStateOf(list.title) }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedTextField(text, { text = it }, singleLine = true, label = { Text("List name") }, modifier = Modifier.fillMaxWidth())
            Row {
                TextButton(onClick = { if (text.isNotBlank()) onRename(text.trim()); editing = false }) { Text("Save") }
                TextButton(onClick = { editing = false }) { Text("Cancel") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { editing = false; onDelete() }) { Text("Delete list", color = MaterialTheme.colorScheme.error) }
            }
        }
    } else {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(list.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text("$count", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { editing = true }) { Text("Edit") }
        }
    }
}

@Composable
private fun AddField(label: String, onAdd: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    val submit = {
        if (text.isNotBlank()) {
            onAdd(text.trim())
            text = ""
        }
    }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        singleLine = true,
        label = { Text(label) },
        trailingIcon = { if (text.isNotBlank()) TextButton(onClick = submit) { Text("Add") } },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { submit() }),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun InspectorPanel(client: DemoClient, sync: SyncState, modifier: Modifier) {
    val ops by client.inspector.collectRecentOps()
    val node by produceState("...", client) { value = client.node().value }
    val cursor by produceState(0L, sync, ops.size) { value = client.cursor() }
    Surface(modifier, color = MaterialTheme.colorScheme.surface, tonalElevation = 1.dp) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Inspector", style = MaterialTheme.typography.titleLarge)
            Column(
                Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(10.dp)).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text("Conflict playground", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onPrimaryContainer)
                Text(
                    "1. Open a second client.\n2. Switch on \"Work offline\" in both.\n3. Edit the same card in each: title, notes, votes, labels.\n4. Switch it off again and watch both converge.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                )
            }
            SyncInspector(sync, ops, header = listOf("node" to node, "server" to client.server.url, "cursor" to cursor.toString()))
        }
    }
}
