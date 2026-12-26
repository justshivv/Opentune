package com.opentune.data.download

import com.opentune.data.isYouTubeId
import com.opentune.data.library.SongRef
import com.opentune.data.podcasts.Podcasts

/** A lookup aid only. The download, work request and files always belong to the original ID. */
internal class DownloadCopies(rows: Collection<DownloadEntry> = emptyList()) {
    private data class Recording(val title: String, val artist: String, val explicit: Boolean?)
    private data class Copy(val song: SongRef, val durationMs: Long)

    private val copies = mutableMapOf<Recording, MutableList<Copy>>()

    init { rows.forEach { add(it.song, it.fileDurationMs) } }

    fun add(song: SongRef, fileDurationMs: Long? = null) {
        val length = duration(song.durationText) ?: fileDurationMs?.takeIf { it > 0 } ?: return
        val key = recording(song) ?: return
        copies.getOrPut(key) { mutableListOf() }.add(Copy(song, length))
    }

    fun find(song: SongRef, entries: Map<String, DownloadEntry>): DownloadEntry? {
        val exact = entries[song.videoId]
        if (exact?.state == DownloadState.DONE) return exact
        // One not finished, or failed, doesn't hide a finished copy under the other ID.
        val copy = match(song, entries)
        return if (exact == null || copy?.state == DownloadState.DONE) copy else exact
    }

    private fun match(song: SongRef, entries: Map<String, DownloadEntry>): DownloadEntry? {
        val length = duration(song.durationText) ?: return null
        val candidates = copies[recording(song) ?: return null] ?: return null
        return candidates.asSequence()
            .filter { kotlin.math.abs(it.durationMs - length) <= 2_000L && sameRelease(song, it.song) }
            .mapNotNull { copy ->
                // The background index can lag a removal or replacement. Never return the old row.
                entries[copy.song.videoId]?.takeIf {
                    it.song == copy.song && it.state != DownloadState.FAILED &&
                        (duration(it.song.durationText) ?: it.fileDurationMs) == copy.durationMs
                }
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

    /**
     * Whether the albums leave room for these to be one recording: a title many albums have is told
     * apart by its album alone, and some albums say in their own name what version their songs are.
     */
    private fun sameRelease(a: SongRef, b: SongRef): Boolean {
        val (one, other) = clean(a.albumName.orEmpty()) to clean(b.albumName.orEmpty())
        if (one == other && one.isNotEmpty()) return true
        return clean(a.title) !in COMMON && versions(one) == versions(other)
    }

    private fun versions(album: String) = version.findAll(album).map { it.groupValues.drop(1).joinToString("").replace("a cap", "acap").replace("pp", "p") }.toSet()

    companion object {
        private val COMMON = setOf("intro", "outro", "interlude", "skit", "untitled", "prelude", "introduction", "bonus track")
        private val version = Regex("\\b(?:(live|acoustic|karaoke|sped up|slowed|nightcore|unplugged|clean|a ?cap+ella)|(instrumental|demo)s?|(remix)(?:es|ed)?)\\b")
        private val whitespace = Regex("\\s+")
        private val credit = Regex(",\\s+| (?:feat\\.?|ft\\.?|featuring|&|x) ")
        private val clock = Regex("(?:[0-9]{1,3}:)?[0-9]{1,3}:[0-5][0-9]")
        private fun clean(text: String) = text.trim().lowercase().replace(whitespace, " ")
        fun duration(text: String?): Long? {
            val value = text?.trim()?.takeIf(clock::matches) ?: return null
            val parts = value.split(':').map { it.toInt() }
            if (parts.size == 3 && parts[1] >= 60) return null
            return parts.fold(0L) { n, part -> n * 60 + part }.takeIf { it > 0 }?.times(1000L)
        }
    }
}
