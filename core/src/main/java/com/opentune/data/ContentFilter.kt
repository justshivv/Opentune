package com.opentune.data

import com.opentune.data.history.PlayRecord
import com.opentune.data.model.ArtistPage
import com.opentune.data.model.HomeShelf
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings

/**
 * "Hide explicit content": songs, albums and cards YouTube Music badges "E"
 * are left out of Home, search, album and artist pages, of the listener's own
 * lists, and of what plays (see [allowed]). Only what's marked is caught, so a
 * track the catalogue doesn't label still shows.
 */
object ContentFilter {
    val hideExplicit: Boolean get() = AppSettings.library.value.hideExplicit

    /** The listener's own songs, less the explicit ones while those are hidden. */
    fun allowed(list: List<Song>, hide: Boolean = hideExplicit): List<Song> = if (hide) list.filterNot { it.isExplicit == true } else list

    /** What was played, less the explicit songs while those are hidden. */
    fun records(list: List<PlayRecord>, hide: Boolean = hideExplicit): List<PlayRecord> = if (hide) list.filterNot { it.explicit == true } else list

    fun songs(list: List<Song>, hide: Boolean = hideExplicit): List<Song> {
        val mode = AppSettings.playback.value.aiShield
        return list.filter { song ->
            !(hide && song.isExplicit == true) &&
                    com.opentune.data.library.AiShield.shows(
                        com.opentune.data.library.AiShield.judge(
                            song.title, song.artist, markedByYouTube = song.videoId in com.opentune.data.library.AiShieldStore.marked.value,
                            hiddenChannels = com.opentune.data.library.AiShieldStore.hidden.value,
                            allowed = com.opentune.data.library.AiShieldStore.allowed.value,
                            videoId = song.videoId,
                        ), mode)
        }
    }

    fun shelves(list: List<HomeShelf>, hide: Boolean = hideExplicit): List<HomeShelf> =
        if (!hide) list else list.map { s -> s.copy(items = s.items.filterNot { it.explicit }) }.filter { it.items.isNotEmpty() }

    fun results(list: List<SearchResult>, hide: Boolean = hideExplicit): List<SearchResult> =
        if (!hide) list else list.filterNot {
            when (it) {
                is SearchResult.Track -> it.song.isExplicit == true
                is SearchResult.TopTrack -> it.song.isExplicit == true
                is SearchResult.Browse -> it.item.explicit
                is SearchResult.Episode -> it.song.isExplicit == true
            }
        }

    fun artist(page: ArtistPage, hide: Boolean = hideExplicit): ArtistPage =
        if (!hide) page else page.copy(songs = songs(page.songs, true), sections = shelves(page.sections, true))
}
