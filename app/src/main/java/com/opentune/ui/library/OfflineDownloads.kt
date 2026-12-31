package com.opentune.ui.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.opentune.data.download.DownloadEntry
import com.opentune.data.download.Downloads
import com.opentune.data.download.downloadedEpisodes
import com.opentune.data.download.isSpoken
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.theme.Text
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Whether the app has settled on being offline, as the notice at the top says it (see ConnectionBanner). */
object Offline {
    private val _now = MutableStateFlow(false)
    val now: StateFlow<Boolean> = _now.asStateFlow()

    internal fun settled(online: Boolean) { _now.value = !online }
}

/** With no connection, what plays without one: the downloaded songs and podcast episodes, newest first. Nothing while online. */
@Composable
fun OfflineDownloads(actions: SongActions, onShowAll: (() -> Unit)?) {
    val offline by Offline.now.collectAsState()
    if (!offline) return
    val done by Downloads.done.collectAsState(remember { Downloads.doneNow() })
    val hideExplicit = AppSettings.library.collectAsState().value.hideExplicit
    val podcasts = AppSettings.ui.collectAsState().value.podcasts
    val songs = remember(done, hideExplicit) { offlineSongs(done, hideExplicit) }
    val episodes = remember(done, podcasts) { if (podcasts) downloadedEpisodes(done).map { it.song.toSong() } else emptyList() }
    Column {
        // Named as the Downloads page names them, so its Play button knows them as its own.
        if (songs.isNotEmpty()) DownloadRow("Downloaded songs", "Downloads", songs, actions, onShowAll)
        if (episodes.isNotEmpty()) DownloadRow("Podcasts", "Podcasts", episodes, actions, null)
    }
}

internal fun offlineSongs(done: List<DownloadEntry>, hideExplicit: Boolean): List<Song> =
    done.filterNot { isSpoken(it) || (hideExplicit && it.song.explicit == true) }.sortedByDescending { it.addedAt }.map { it.song.toSong() }

/** The newest of [songs]; a tap plays on through all of them. */
@Composable
private fun DownloadRow(title: String, source: String, songs: List<Song>, actions: SongActions, onShowAll: (() -> Unit)?) {
    SectionHeader(title, action = onShowAll?.let { open ->
        { TextButton(onClick = open) { Text("Show all", style = MaterialTheme.typography.labelLarge) } }
    })
    val shown = remember(songs) { songs.take(SHOWN) }
    LazyRow(
        contentPadding = PaddingValues(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        itemsIndexed(shown, key = { _, song -> song.videoId }) { i, song ->
            RecentTile(song, Modifier.width(TILE_WIDTH), current = song.videoId == actions.currentVideoId, playing = actions.isPlaying) {
                actions.playAll(songs, i, false, source)
            }
        }
    }
}

private const val SHOWN = 12
