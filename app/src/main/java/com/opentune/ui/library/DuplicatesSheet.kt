package com.opentune.ui.library

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.Pills
import com.opentune.data.library.Duplicates
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.i18n.Tr
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.ExplicitBadge
import com.opentune.ui.components.FloatingCard
import com.opentune.ui.components.SheetButton
import com.opentune.ui.components.SheetTone
import com.opentune.ui.components.rememberHaptics
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.AppShapes
import com.opentune.ui.theme.Text

/** Past this many songs the list is made as it's scrolled to; it fills the sheet by then anyway. */
private const val LONG_LIST = 8

/**
 * The same song twice in Liked Music: each song in a card of its own, its copies one under the
 * other. The fullest copy starts out kept and the others marked to go; a tap on a copy changes
 * its mark. Nothing leaves Liked Music until the button at the foot is pressed, and that can
 * be undone.
 */
@Composable
internal fun DuplicatesSheet(groups: List<Duplicates.Group>, onDismiss: () -> Unit) {
    var picks by remember { mutableStateOf(emptyMap<String, Set<String>>()) }
    fun kept(group: Duplicates.Group) = picks[group.key]?.takeIf { ids -> group.songs.any { it.videoId in ids } } ?: setOf(group.keep.videoId)
    val extra = groups.flatMap { g -> kept(g).let { ids -> g.songs.filter { it.videoId !in ids } } }
    val long = groups.size > LONG_LIST
    FloatingCard(
        onDismiss = onDismiss,
        title = "Duplicates",
        icon = ImageVector.vectorResource(AppIcons.ContentCopy),
        subtitle = when (groups.size) {
            0 -> Tr.t("No duplicates in Liked Music")
            1 -> Tr.t("1 song appears more than once")
            else -> Tr.f("{0} songs appear more than once", groups.size)
        },
        expandable = groups.isNotEmpty(),
        startExpanded = true,
        fitContent = !long,
        contentPadding = PaddingValues(horizontal = 4.dp),
        actions = {
            if (extra.isEmpty()) SheetButton("Done", onClick = onDismiss, modifier = Modifier.weight(1f), closes = true)
            else SheetButton(
                if (extra.size == 1) Tr.t("Remove 1 copy") else Tr.f("Remove {0} copies", extra.size),
                onClick = {
                    onDismiss()
                    removeCopies(extra)
                },
                modifier = Modifier.weight(1f),
                tone = SheetTone.Primary,
                closes = true,
            )
        },
    ) {
        if (groups.isEmpty()) return@FloatingCard
        val card: @Composable (Duplicates.Group) -> Unit = { group ->
            GroupOfCopies(group, kept(group)) { id -> picks = picks + (group.key to group.toggled(kept(group), id)) }
        }
        if (long) LazyColumn(Modifier.clip(AppShapes.large), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item(key = "hint") { Hint() }
            items(groups, key = { it.key }) { card(it) }
        } else Column(
            Modifier.clip(AppShapes.large).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Hint()
            groups.forEach { card(it) }
        }
    }
}

private fun removeCopies(copies: List<SongRef>) {
    val removed = LibraryStore.removeLikesUndoably(copies.mapTo(HashSet()) { it.videoId }) ?: return
    Pills.withAction(
        if (copies.size == 1) Tr.f("Removed \"{0}\"", copies.first().title) else Tr.f("Removed {0} songs", copies.size),
        "Undo",
    ) { LibraryStore.undoRemoveLikes(removed) }
}

@Composable
private fun Hint() = Text(
    "Tap a copy to keep or remove it",
    Modifier.padding(horizontal = 10.dp),
    style = MaterialTheme.typography.bodyMedium,
    color = MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun GroupOfCopies(group: Duplicates.Group, kept: Set<String>, onToggle: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(AppShapes.large)
            // A film over the sheet, which may be glass or solid.
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
            .padding(vertical = 4.dp),
    ) {
        group.songs.forEach { song -> CopyRow(song, song.videoId in kept) { onToggle(song.videoId) } }
    }
}

@Composable
private fun CopyRow(song: SongRef, kept: Boolean, onToggle: () -> Unit) {
    val haptics = rememberHaptics()
    val state = Tr.t(if (kept) "Keep" else "Remove")
    val shown by animateFloatAsState(if (kept) 1f else 0.55f, label = "copy")
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(kept, role = Role.Checkbox) { haptics.tick(); onToggle() }
            .semantics { stateDescription = state }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Artwork(song.thumbnailUrl.artworkAt(ROW_ART_PX), Modifier.size(48.dp).graphicsLayer { alpha = shown })
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(song.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (song.explicit == true) ExplicitBadge(Modifier.padding(end = 6.dp))
                // What tells the copies apart comes first: the artist, the same for all, is what a narrow screen cuts.
                Text(
                    listOfNotNull(song.durationText, song.albumName, song.artist).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(12.dp))
        Mark(kept, state)
    }
}

/** Whether a copy stays: filled with a tick, or an empty pill. The row says it to TalkBack. */
@Composable
private fun Mark(kept: Boolean, label: String) {
    val scheme = MaterialTheme.colorScheme
    val fill by animateColorAsState(if (kept) scheme.primary.copy(alpha = 0.18f) else Color.Transparent, label = "markFill")
    val ink by animateColorAsState(if (kept) scheme.primary else scheme.onSurfaceVariant, label = "markInk")
    Row(
        Modifier.clearAndSetSemantics {}.widthIn(min = 96.dp).clip(CircleShape).background(fill).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(ImageVector.vectorResource(if (kept) AppIcons.Check else AppIcons.RemoveCircleOutline), null, Modifier.size(16.dp), tint = ink)
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.labelLarge, color = ink, maxLines = 1)
    }
}
