package com.opentune.desktop

import com.opentune.data.model.Song
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/** Home's recommendations from Liked songs: more by the artists in them, features included. */
internal object LikedPicks {
    private val featured = Regex("""[(\[](?:feat|ft)\.? ([^)\]]+)[)\]]""", RegexOption.IGNORE_CASE)
    private val joins = Regex(""", | & """)

    /** The artists liked most, credited or featured; ties go to the one liked later. */
    fun artists(liked: List<Song>, limit: Int = 8): List<String> = liked
        .flatMap { song -> (listOf(song.artist) + featured.findAll(song.title).map { it.groupValues[1] }).flatMap { it.split(joins) }.map { it.trim() }.distinct() }
        .filter { it.isNotEmpty() }
        .groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.take(limit).map { it.key }

    /** A row for each artist: their songs not liked yet. One that finds nothing is left out. */
    suspend fun rows(artists: List<String>, liked: List<Song>): List<Pair<String, List<Song>>> = coroutineScope {
        val have = liked.mapTo(HashSet()) { it.videoId }
        artists.map { name ->
            async {
                name to runCatching { Pages.search(name) }.getOrDefault(emptyList())
                    .filter { it.videoId !in have && (it.artist.contains(name, true) || it.title.contains(name, true)) }
            }
        }.awaitAll().filter { it.second.isNotEmpty() }
    }
}
