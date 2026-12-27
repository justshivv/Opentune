package com.opentune.data.download

import com.opentune.data.isYouTubeId
import com.opentune.data.model.Song

/** A playlist can contain duplicates, device files, completed songs and pending jobs. */
data class DownloadSelection(
    val wanted: List<Song>,
    val stored: Set<String>,
    val active: Set<String>,
    val complete: Set<String>,
    /** Requested IDs map to the actual rows to cancel or remove. */
    val owners: Map<String, String> = emptyMap(),
)

fun downloadSelection(songs: List<Song>, entries: Map<String, DownloadEntry>): DownloadSelection {
    val index = DownloadCopies(entries.values)
    return downloadSelection(songs, entries, index)
}

internal fun downloadSelection(songs: List<Song>, entries: Map<String, DownloadEntry>, index: DownloadCopies): DownloadSelection {
    val wanted = songs.filter { isYouTubeId(it.videoId) }.distinctBy { it.videoId }
    val matched = wanted.mapNotNull { song ->
        index.find(com.opentune.data.library.SongRef.of(song), entries)?.let { song.videoId to it }
    }.toMap()
    return DownloadSelection(wanted, matched.keys,
        matched.filterValues { it.state == DownloadState.QUEUED || it.state == DownloadState.DOWNLOADING }.keys,
        matched.filterValues { it.state == DownloadState.DONE }.keys,
        matched.mapValues { it.value.song.videoId })
}
