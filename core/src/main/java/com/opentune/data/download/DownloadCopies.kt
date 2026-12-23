package com.opentune.data.download

import com.opentune.data.isYouTubeId
import com.opentune.data.library.SongRef
import com.opentune.data.podcasts.Podcasts

/** A lookup aid only. The download, work request and files always belong to the original ID. */
internal class DownloadCopies(rows: Collection<DownloadEntry> = emptyList()) {
    private data class Recording(val title: String, val artist: String, val explicit: Boolean?)
    private data class Copy(val song: SongRef, val seconds: Int)
    private val copies = mutableMapOf<Recording, MutableList<Copy>>()

    init { rows.forEach { add(it.song) } }

    fun add(song: SongRef) {
        val seconds = duration(song.durationText) ?: return
        val key = recording(song) ?: return
        copies.getOrPut(key) { mutableListOf() }.add(Copy(song, seconds))
    }

    fun find(song: SongRef, entries: Map<String, DownloadEntry>): DownloadEntry? {
        entries[song.videoId]?.let { return it }
        val seconds = duration(song.durationText) ?: return null
        val candidates = copies[recording(song) ?: return null] ?: return null
        return candidates.asSequence()
            .filter { kotlin.math.abs(it.seconds - seconds) <= 2 }
            .mapNotNull { copy ->
                // The background index can lag a removal or replacement. Never return the old row.
                entries[copy.song.videoId]?.takeIf { it.song == copy.song && it.state != DownloadState.FAILED }
            }
            .minWithOrNull(compareBy({ it.state != DownloadState.DONE }, { it.song.videoId }))
    }

    private fun recording(song: SongRef): Recording? {
        if (song.videoId.isBlank() || !isYouTubeId(song.videoId) || Podcasts.isEpisode(song.videoId)) return null
        // Keep punctuation and every version label, including anything in parentheses.
        val title = clean(song.title)
        val artist = credit.split(clean(song.artist), limit = 2).first().trim()
        if (title.isBlank() || artist.isBlank() || artist in setOf("song", "video", "unknown artist")) return null
        return Recording(title, artist, song.explicit)
    }

    private companion object {
        val whitespace = Regex("\\s+")
        val credit = Regex(",\\s+| (?:feat\\.?|ft\\.?|featuring|&|x) ")
        val clock = Regex("(?:[0-9]{1,3}:)?[0-9]{1,3}:[0-5][0-9]")
        fun clean(text: String) = text.trim().lowercase().replace(whitespace, " ")
        fun duration(text: String?): Int? {
            val value = text?.trim()?.takeIf(clock::matches) ?: return null
            val parts = value.split(':').map { it.toInt() }
            if (parts.size == 3 && parts[1] >= 60) return null
            return parts.fold(0) { n, part -> n * 60 + part }.takeIf { it > 0 }
        }
    }
}
