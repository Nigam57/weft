package dev.weft.compose

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.weft.core.EntityKey
import dev.weft.engine.OpLogEntry
import dev.weft.engine.OpLogInspector
import dev.weft.engine.SyncEngine
import dev.weft.engine.SyncState
import dev.weft.engine.SyncStatus

/** Collects the engine's [SyncState] as Compose state. */
@Composable
public fun SyncEngine.collectAsSyncState(): State<SyncState> = state.collectAsState()

/** Collects a store's recent ops as Compose state, newest last. */
@Composable
public fun OpLogInspector.collectRecentOps(): State<List<OpLogEntry>> = recentOps.collectAsState(emptyList())

/** Collects the entities that still have changes waiting to upload. */
@Composable
public fun OpLogInspector.collectPendingEntities(): State<Set<EntityKey>> = pendingEntities.collectAsState(emptySet())

/** How a sync state is presented: a short label and the kind of attention it deserves. */
public enum class SyncTone {
    /** Everything is uploaded and up to date. */
    Good,

    /** Work is in progress or queued; nothing is wrong. */
    Busy,

    /** Not connected, by choice or circumstance. Local work continues. */
    Paused,

    /** Something failed and is being retried. */
    Warning,

    /** Something failed and needs attention. */
    Error,
}

/** The tone of this state, for choosing a colour or icon. */
public val SyncState.tone: SyncTone
    get() = when (status) {
        SyncStatus.Idle -> if (rejected > 0) SyncTone.Warning else if (pending > 0) SyncTone.Busy else SyncTone.Good
        SyncStatus.Syncing -> SyncTone.Busy
        SyncStatus.Offline, SyncStatus.Stopped -> SyncTone.Paused
        SyncStatus.Retrying -> SyncTone.Warning
        SyncStatus.Failed -> SyncTone.Error
    }

/** A short human-readable summary, such as "Synced", "Offline · 3 pending" or "Retrying". */
public val SyncState.label: String
    get() {
        val base = when (status) {
            SyncStatus.Idle -> if (pending > 0) "Saving" else if (live) "Synced · live" else "Synced"
            SyncStatus.Syncing -> "Syncing"
            SyncStatus.Offline -> "Offline"
            SyncStatus.Stopped -> "Sync off"
            SyncStatus.Retrying -> "Reconnecting"
            SyncStatus.Failed -> "Sync failed"
        }
        val extras = buildList {
            if (pending > 0) add("$pending pending")
            if (rejected > 0) add("$rejected rejected")
        }
        return if (extras.isEmpty()) base else "$base · ${extras.joinToString(" · ")}"
    }

/** Colours for each [SyncTone]. */
public data class SyncColors(
    public val good: Color = Color(0xFF2E7D4F),
    public val busy: Color = Color(0xFF2B6CB0),
    public val paused: Color = Color(0xFF6B7280),
    public val warning: Color = Color(0xFFB7791F),
    public val error: Color = Color(0xFFC53030),
) {
    /** The colour for [tone]. */
    public fun of(tone: SyncTone): Color = when (tone) {
        SyncTone.Good -> good
        SyncTone.Busy -> busy
        SyncTone.Paused -> paused
        SyncTone.Warning -> warning
        SyncTone.Error -> error
    }
}

/**
 * A compact chip that shows what sync is doing: a coloured dot and a label such as
 * "Synced · live" or "Offline · 3 pending".
 *
 * @param state the engine's state, usually from [collectAsSyncState].
 * @param onClick invoked when the chip is tapped, for example to open an inspector or retry.
 */
@Composable
public fun SyncStatusIndicator(
    state: SyncState,
    modifier: Modifier = Modifier,
    colors: SyncColors = SyncColors(),
    onClick: (() -> Unit)? = null,
) {
    val color = colors.of(state.tone)
    val shape = RoundedCornerShape(50)
    Surface(
        modifier = modifier
            .clip(shape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .semantics { contentDescription = "Sync status: ${state.label}" },
        shape = shape,
        color = color.copy(alpha = 0.12f),
        contentColor = color,
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(8.dp).background(color, CircleShape))
            Text(state.label, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/**
 * A small marker for an item whose latest changes have not reached the server yet.
 * Draws nothing when [pending] is false.
 */
@Composable
public fun PendingBadge(pending: Boolean, modifier: Modifier = Modifier, colors: SyncColors = SyncColors()) {
    if (!pending) return
    Row(
        modifier.semantics { contentDescription = "Not uploaded yet" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(Modifier.size(6.dp).background(colors.busy, CircleShape))
        Text("pending", style = MaterialTheme.typography.labelSmall, color = colors.busy)
    }
}
