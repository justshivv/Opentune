package com.opentune.desktop

import com.opentune.data.model.Song
import java.util.concurrent.ConcurrentHashMap

/** A music video's audio comes from the official song, when YouTube Music has the very same one. */
object SongVersion {
    private val videos = ConcurrentHashMap<String, Song>()
    private val found = ConcurrentHashMap<String, String>()

    /** Synced and saved songs lose [Song.isVideo], but keep a video's frame as their cover. */
    fun note(song: Song) {
        if (song.isVideo || song.thumbnailUrl?.contains("i.ytimg.com") == true) videos[song.videoId] = song
    }

    suspend fun idFor(videoId: String): String {
        found[videoId]?.let { return it }
        val video = videos[videoId] ?: return videoId
        val results = runCatching { Pages.search("${video.title} ${video.artist}") }.getOrNull() ?: return videoId
        return (match(video, results) ?: videoId).also { found[videoId] = it }
    }

    /** Same title once the upload's labels are off, by an artist the video names. Twin of PlaylistMatch.songVersion. */
    fun match(video: Song, candidates: List<Song>): String? {
        // Listed among the songs itself: it already is the official one, not another edit's stand-in.
        if (candidates.any { it.videoId == video.videoId && !it.isVideo }) return video.videoId
        val credits = key(video.artist + video.title)
        return candidates.firstOrNull { c ->
            val artist = key(c.artist.split(",", "&").first())
            !c.isVideo && artist.isNotEmpty() && artist in credits && name(c.title, artist) == name(video.title, artist)
        }?.videoId
    }

    private val labels = Regex("""[(\[](?![^)\]]*(live|remix|version|slowed|sped|cover|acoustic|instrumental))[^)\]]*(official|video|lyric|visuali[sz]er|audio|\bmv\b|\bhd\b|\b4k\b|\bfeat\b|\bft\b)[^)\]]*[)\]]""")
    private val tail = Regex("""\s(ft|feat)\.? .*$|\|.*$""")

    private fun name(title: String, artist: String): String =
        title.lowercase().replace(labels, "").replace(tail, "").split(" - ")
            .filterNot { artist in key(it) }.joinToString("") { key(it) }

    private fun key(s: String) = s.lowercase().filter { it.isLetterOrDigit() }
}
