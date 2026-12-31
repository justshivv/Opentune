package com.opentune.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song

/** What was opened or picked lately: Liked songs, playlists, albums and single songs. This computer's own. */
internal object Recents {
    enum class Kind { LIKED, PLAYLIST, PAGE, SONG }
    data class Entry(val kind: Kind, val id: String, val title: String = "", val subtitle: String = "", val cover: String = "")

    private val prefs = java.util.prefs.Preferences.userRoot().node("com/opentune/desktop")
    private val state = mutableStateOf(decode(prefs.get("homeRecents", "")))
    val all: List<Entry> get() = state.value

    fun add(entry: Entry) {
        state.value = added(state.value, entry)
        prefs.put("homeRecents", encode(state.value))
    }

    /** Newest first, once each, eight at most. */
    fun added(list: List<Entry>, entry: Entry): List<Entry> =
        (listOf(entry) + list.filterNot { it.kind == entry.kind && it.id == entry.id }).take(8)

    // Preferences keeps 8,192 characters a value, so each field is held short enough for eight.
    fun encode(list: List<Entry>): String = list.joinToString("\n") { e ->
        listOf(e.kind.name, e.id, e.title.take(80), e.subtitle.take(80), e.cover.takeIf { it.length <= 600 }.orEmpty())
            .joinToString("\t") { it.replace('\t', ' ').replace('\n', ' ') }
    }

    fun decode(text: String): List<Entry> = text.split("\n").mapNotNull { line ->
        val f = line.split("\t")
        val kind = Kind.entries.firstOrNull { it.name == f[0] }
        if (kind == null || f.size != 5) null else Entry(kind, f[1], f[2], f[3], f[4])
    }
}

/** The tiles at the top of Home: recent things first, then Liked songs and playlists to fill the eight. */
@Composable
internal fun RecentGrid(onOpen: (ShelfItem) -> Unit, onOpenAny: (Any) -> Unit, onShelf: (Shelf) -> Unit) {
    val playlists by Library.playlists.collectAsState()
    val filler = listOf(Recents.Entry(Recents.Kind.LIKED, "liked")) +
        playlists.map { Recents.Entry(Recents.Kind.PLAYLIST, it.id) }
    val shown = (Recents.all + filler).distinctBy { it.kind to it.id }
        // A deleted playlist drops out.
        .filter { e -> e.kind != Recents.Kind.PLAYLIST || playlists.any { it.id == e.id } }
        .take(8)
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = LocalGutter.current)) {
        val columns = if (maxWidth >= 820.dp) 4 else 2
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            shown.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { e ->
                        val playlist = playlists.firstOrNull { e.kind == Recents.Kind.PLAYLIST && it.id == e.id }
                        val title = when (e.kind) {
                            Recents.Kind.LIKED -> "Liked songs"
                            Recents.Kind.PLAYLIST -> playlist?.name.orEmpty()
                            else -> e.title
                        }
                        Tile(title, Modifier.weight(1f), onClick = {
                            when (e.kind) {
                                Recents.Kind.LIKED -> onShelf(Shelf.LIKED)
                                Recents.Kind.PLAYLIST -> onOpenAny(PlaylistKey(e.id))
                                Recents.Kind.PAGE -> onOpen(ShelfItem(e.title, e.subtitle, e.cover.ifBlank { null }, null, e.id))
                                Recents.Kind.SONG -> Player.startRadio(Song(videoId = e.id, title = e.title, artist = e.subtitle, thumbnailUrl = e.cover.ifBlank { null }))
                            }
                        }) {
                            when {
                                e.kind == Recents.Kind.LIKED -> Box(
                                    Modifier.size(64.dp).background(Brush.linearGradient(listOf(Color(0xFF5B3CFF), Color(0xFFB7A6FF)))),
                                    contentAlignment = Alignment.Center,
                                ) { Icon(Glyph.HeartFilled, null, Modifier.size(24.dp), tint = Color.White) }
                                playlist != null -> Mosaic(playlist.covers, Modifier.size(64.dp), RectangleShape)
                                else -> Cover(e.cover.ifBlank { null }, 64.dp, RectangleShape)
                            }
                        }
                    }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun Tile(title: String, modifier: Modifier, onClick: () -> Unit, art: @Composable () -> Unit) {
    Row(
        modifier.height(64.dp).clip(RoundedCornerShape(6.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        art()
        Text(
            title, Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}
