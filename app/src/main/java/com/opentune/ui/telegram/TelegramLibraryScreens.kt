package com.opentune.ui.telegram

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.unit.dp
import com.opentune.data.model.BrowseType
import com.opentune.data.model.Song
import com.opentune.data.telegram.Telegram
import com.opentune.data.telegram.TelegramLibraryView
import com.opentune.data.telegram.TelegramState
import com.opentune.data.telegram.TgAlbum
import com.opentune.data.telegram.TgArtist
import com.opentune.i18n.Tr
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.Artwork
import com.opentune.ui.components.ItemCard
import com.opentune.ui.components.MessageState
import com.opentune.ui.components.PageHeader
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.components.Shelf
import com.opentune.ui.components.SongListItem
import com.opentune.ui.library.PlayButtons
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.Text

/** Where the Telegram library's pages lead. */
class TelegramNav(
    val album: (String) -> Unit,
    val artist: (String) -> Unit,
    val settings: () -> Unit,
)

private const val SOURCE = "Telegram"
private const val PAGE = 100

/**
 * The music in the chats picked, as a library: search, albums and artists put together from the
 * songs' tags, and every song, newest posted first.
 */
@Composable
fun TelegramLibraryScreen(contentPadding: PaddingValues, actions: SongActions, nav: TelegramNav, onBack: () -> Unit) {
    val state by Telegram.state.collectAsState()
    val library by Telegram.library.collectAsState()
    val syncing by Telegram.syncing.collectAsState()
    val tracks = library.tracks
    val songs = remember(tracks) { TelegramLibraryView.songs(tracks) }
    val albums = remember(tracks) { TelegramLibraryView.albums(tracks) }
    val artists = remember(tracks) { TelegramLibraryView.artists(tracks) }
    var query by rememberSaveable { mutableStateOf("") }
    var shown by remember { mutableIntStateOf(PAGE) }
    val found = remember(tracks, query) { TelegramLibraryView.search(tracks, query) }

    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        item { PageHeader("Telegram", onBack = onBack) }
        if (state !is TelegramState.Ready && tracks.isEmpty()) {
            item {
                MessageState(
                    ImageVector.vectorResource(AppIcons.Send), "Play music from your Telegram chats", Modifier.padding(top = 24.dp),
                    message = "Connect Telegram and pick chats, such as Saved Messages. Their music streams from Telegram as it plays.",
                    action = { Button(onClick = nav.settings) { Text("Connect Telegram") } },
                )
            }
            return@LazyColumn
        }
        item {
            val line = listOfNotNull(
                com.opentune.ui.library.songCount(tracks.size),
                library.sources.size.takeIf { it > 0 }?.let { if (it == 1) Tr.t("from 1 chat") else Tr.f("from {0} chats", it) },
                syncing?.let { Tr.f("reading {0}…", it.chat) },
                if (state !is TelegramState.Ready) Tr.t("not connected") else null,
            ).joinToString(" · ")
            Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp))
        }
        item { com.opentune.ui.browse.ListSearchField(query, { query = it }, { query = "" }, Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) }
        if (tracks.isEmpty()) {
            item {
                MessageState(
                    ImageVector.vectorResource(AppIcons.MusicNote), if (library.sources.isEmpty()) "No chats picked yet" else "No music found yet", Modifier.padding(top = 8.dp),
                    message = if (library.sources.isEmpty()) "Pick the chats to play music from in Telegram's settings." else "Music sent to the chats you picked shows here once it's read.",
                    action = { Button(onClick = nav.settings) { Text("Telegram settings") } },
                )
            }
            return@LazyColumn
        }
        if (query.isNotBlank()) {
            val q = query.trim()
            val matchingAlbums = albums.filter { it.title.contains(q, true) || it.artist.contains(q, true) }
            val matchingArtists = artists.filter { it.name.contains(q, true) }
            if (matchingAlbums.isNotEmpty()) item(key = "s-albums") { AlbumShelf("Albums", matchingAlbums, nav) }
            if (matchingArtists.isNotEmpty()) item(key = "s-artists") { ArtistShelf("Artists", matchingArtists, nav) }
            if (found.isNotEmpty()) {
                item(key = "s-songs") { SectionHeader("Songs") }
                songRows(found, actions, SOURCE, key = "s")
            }
            if (found.isEmpty() && matchingAlbums.isEmpty() && matchingArtists.isEmpty()) {
                item { MessageState(ImageVector.vectorResource(AppIcons.Search), "Nothing found", message = Tr.f("Nothing in your Telegram music matches \"{0}\".", query)) }
            }
            return@LazyColumn
        }
        item {
            PlayButtons(
                onPlay = { actions.playAll(songs, 0, false, SOURCE) },
                onShuffle = { actions.playAll(songs, 0, true, SOURCE) },
                onSmartShuffle = { actions.smartShuffle(songs, SOURCE) },
                showPause = actions.queueSource == SOURCE && actions.currentVideoId != null && actions.isSounding,
                onToggle = if (actions.queueSource == SOURCE && actions.currentVideoId != null) actions.togglePlayPause else null,
                busy = actions.queueSource == SOURCE && actions.currentVideoId != null && actions.isPlaying && !actions.isSounding,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            )
        }
        if (albums.isNotEmpty()) item(key = "albums") { AlbumShelf("Albums", albums, nav) }
        if (artists.size > 1) item(key = "artists") { ArtistShelf("Artists", artists, nav) }
        item(key = "songs-head") { SectionHeader("Songs", subtitle = "Newest first") }
        songRows(songs.take(shown), actions, SOURCE, key = "a", all = songs)
        if (shown < songs.size) item(key = "more") {
            androidx.compose.material3.TextButton(onClick = { shown += PAGE * 2 }, modifier = Modifier.padding(horizontal = 12.dp)) {
                Text(Tr.f("Show more ({0} left)", songs.size - shown))
            }
        }
    }
}

@Composable
fun TelegramAlbumScreen(id: String, contentPadding: PaddingValues, actions: SongActions, nav: TelegramNav, onBack: () -> Unit) {
    val library by Telegram.library.collectAsState()
    val album = remember(library.tracks, id) { TelegramLibraryView.album(library.tracks, id) }
    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        if (album == null) {
            item { PageHeader("", onBack = onBack) }
            item { MessageState(ImageVector.vectorResource(AppIcons.Album), "This album isn't in your Telegram music any more") }
            return@LazyColumn
        }
        item { PageHeader(album.title, onBack = onBack) }
        item {
            Row(Modifier.padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Artwork(album.art, Modifier.size(132.dp), MaterialTheme.shapes.large)
                Column(Modifier.padding(start = 16.dp)) {
                    Text(album.artist, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.clickable { TelegramLibraryView.artists(library.tracks).firstOrNull { it.name == album.artist }?.let { nav.artist(it.id) } })
                    Text(listOfNotNull(album.year?.toString(), com.opentune.ui.library.songCount(album.songs.size)).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        item { ListButtons(album.songs, album.title, actions) }
        songRows(album.songs, actions, album.title, key = "t")
    }
}

@Composable
fun TelegramArtistScreen(id: String, contentPadding: PaddingValues, actions: SongActions, nav: TelegramNav, onBack: () -> Unit) {
    val library by Telegram.library.collectAsState()
    val artist = remember(library.tracks, id) { TelegramLibraryView.artist(library.tracks, id) }
    LazyColumn(contentPadding = contentPadding, modifier = Modifier.fillMaxSize()) {
        if (artist == null) {
            item { PageHeader("", onBack = onBack) }
            item { MessageState(ImageVector.vectorResource(AppIcons.Person), "This artist isn't in your Telegram music any more") }
            return@LazyColumn
        }
        item { PageHeader(artist.name, onBack = onBack) }
        item { ListButtons(artist.songs, artist.name, actions) }
        if (artist.albums.isNotEmpty()) item(key = "albums") { AlbumShelf("Albums", artist.albums, nav) }
        item(key = "songs-head") { SectionHeader("Songs") }
        songRows(artist.songs, actions, artist.name, key = "t")
    }
}

@Composable
private fun ListButtons(songs: List<Song>, source: String, actions: SongActions) {
    PlayButtons(
        onPlay = { actions.playAll(songs, 0, false, source) },
        onShuffle = { actions.playAll(songs, 0, true, source) },
        showPause = actions.queueSource == source && actions.currentVideoId != null && actions.isSounding,
        onToggle = if (actions.queueSource == source && actions.currentVideoId != null) actions.togglePlayPause else null,
        busy = actions.queueSource == source && actions.currentVideoId != null && actions.isPlaying && !actions.isSounding,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
    )
}

/** Song rows that play the list they're in (or [all], when only part of it is shown) from the one tapped. */
private fun LazyListScope.songRows(songs: List<Song>, actions: SongActions, source: String, key: String, all: List<Song> = songs) {
    itemsIndexed(songs, key = { _, s -> "$key:${s.videoId}" }) { i, song ->
        SongListItem(
            song = song,
            onClick = { actions.playAll(all, i, false, source) },
            isCurrent = song.videoId == actions.currentVideoId,
            isPlaying = actions.isPlaying,
            onPlayNext = { actions.playNext(song) },
            onAddToQueue = { actions.addToQueue(song) },
        )
    }
}

@Composable
private fun AlbumShelf(title: String, albums: List<TgAlbum>, nav: TelegramNav) {
    Shelf(title = title, items = albums) { a ->
        ItemCard(a.title, a.artist, a.art, BrowseType.ALBUM, onClick = { nav.album(a.id) })
    }
}

@Composable
private fun ArtistShelf(title: String, artists: List<TgArtist>, nav: TelegramNav) {
    Shelf(title = title, items = artists) { a ->
        ItemCard(a.name, com.opentune.ui.library.songCount(a.songs.size), a.art, BrowseType.ARTIST, onClick = { nav.artist(a.id) })
    }
}
