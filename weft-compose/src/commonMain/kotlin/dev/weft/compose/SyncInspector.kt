package dev.weft.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.weft.core.Change
import dev.weft.core.Hlc
import dev.weft.core.MergeDecision
import dev.weft.core.Value
import dev.weft.engine.OpLogEntry
import dev.weft.engine.OpSource
import dev.weft.engine.OpStatus
import dev.weft.engine.SyncState

/** Formats a timestamp for people: `14:03:22.118 +0 @node`, time of day in UTC. */
public fun Hlc.display(): String {
    val ofDay = wallMillis % 86_400_000L
    fun two(n: Long) = n.toString().padStart(2, '0')
    val time = "${two(ofDay / 3_600_000)}:${two(ofDay / 60_000 % 60)}:${two(ofDay / 1_000 % 60)}.${(ofDay % 1_000).toString().padStart(3, '0')}"
    return "$time +$counter @${node.value}"
}

/** A one-line description of what an op does, such as `title = "Ship it"` or `votes: +5 −1`. */
public fun Change.display(): String = when (this) {
    is Change.Assign -> "$field = ${value.display()}"
    Change.Delete -> "delete"
    Change.Restore -> "restore"
    is Change.CounterTotals -> "$field totals +$positive −$negative"
    is Change.SetAdd -> "$field add ${element.display()}"
    is Change.SetRemove -> "$field remove ${tags.size} tag${if (tags.size == 1) "" else "s"}"
    is Change.MvAssign -> "$field = ${value.display()}" + if (replaces.isEmpty()) "" else " (replaces ${replaces.size})"
    is Change.TextInsert -> "$field insert \"${if (text.length > 24) text.take(24) + "…" else text}\""
    is Change.TextRemove -> spans.sumOf { it.length }.let { "$field remove $it character${if (it == 1) "" else "s"}" }
}

private fun Value.display(): String = when (this) {
    Value.Null -> "null"
    is Value.Bool -> value.toString()
    is Value.Int64 -> value.toString()
    is Value.Real -> value.toString()
    is Value.Text -> "\"$value\""
    is Value.Bytes -> "<$size bytes>"
}

/**
 * A debugging panel: the sync state, then the store's recent ops with their timestamps and what
 * each merge decided. Use it behind a debug menu to see exactly how a conflict was resolved.
 *
 * @param state the engine's state.
 * @param ops recent ops, newest last, usually from [collectRecentOps]. Shown newest first.
 * @param header optional lines shown above the log, such as the node id and cursor.
 */
@Composable
public fun SyncInspector(
    state: SyncState,
    ops: List<OpLogEntry>,
    modifier: Modifier = Modifier,
    header: List<Pair<String, String>> = emptyList(),
    colors: SyncColors = SyncColors(),
) {
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SyncStatusIndicator(state, colors = colors)
        for ((name, value) in header + listOfNotNull(state.lastError?.let { "last error" to it })) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(name, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(value, style = mono, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        HorizontalDivider()
        Text("Op log (${ops.size}, newest first)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (ops.isEmpty()) {
            Text("No ops yet. Edit something to see it here.", style = MaterialTheme.typography.bodySmall)
        }
        LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(ops.asReversed(), key = { "${it.op.id}/${it.source}" }) { entry ->
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f), RoundedCornerShape(6.dp))
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Tag(if (entry.source == OpSource.Local) "local" else "remote", MaterialTheme.colorScheme.onSurfaceVariant)
                        Tag(entry.status.name.lowercase(), statusColor(entry.status, colors))
                        Tag(decisionLabel(entry), decisionColor(entry.decision, colors))
                    }
                    Text("${entry.op.collection}/${entry.op.entity}  ${entry.op.change.display()}", style = mono, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(entry.op.id.display(), style = mono, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    entry.winner?.let { Text("lost to ${it.display()}", style = mono, color = colors.warning) }
                }
            }
        }
    }
}

@Composable
private fun Tag(text: String, color: Color) {
    Text(
        text,
        Modifier.background(color.copy(alpha = 0.14f), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 1.dp),
        style = MaterialTheme.typography.labelSmall,
        color = color,
    )
}

private fun decisionLabel(entry: OpLogEntry): String = when (entry.decision) {
    MergeDecision.Applied -> "applied"
    MergeDecision.Superseded -> "superseded"
    MergeDecision.NoChange -> "no change"
}

private fun decisionColor(decision: MergeDecision, colors: SyncColors): Color = when (decision) {
    MergeDecision.Applied -> colors.good
    MergeDecision.Superseded -> colors.warning
    MergeDecision.NoChange -> colors.paused
}

private fun statusColor(status: OpStatus, colors: SyncColors): Color = when (status) {
    OpStatus.Pending -> colors.busy
    OpStatus.Synced, OpStatus.Received -> colors.good
    OpStatus.Rejected -> colors.error
}
