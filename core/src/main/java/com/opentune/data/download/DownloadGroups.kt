package com.opentune.data.download

import com.opentune.data.library.HiddenList

/**
 * Downloads gathered by artist or by album, for the Downloads page's Artists and Albums tabs.
 *
 * An artist is the first one a song credits (as the rest of the app reads a credit line), so
 * "A, B & C" counts for A; spelling and a leading "The" don't make another artist. An album is
 * its name alone: a film's soundtrack sung by many singers stays one album. Songs with no album
 * on record aren't under any album.
 */
object DownloadGroups {
    data class Group(
        val key: String,
        val title: String,
        /** For an album, who it's by: its one artist, or none when its songs have several. */
        val artist: String?,
        /** Newest first, as the Songs tab lists them. */
        val entries: List<DownloadEntry>,
    ) {
        val done: Int get() = entries.count { it.state == DownloadState.DONE }
        /** A cover for the row: a downloaded song's own file, else its picture online. */
        val art: String? get() = entries.firstNotNullOfOrNull { e -> e.artPath?.let { "file://$it" } } ?: entries.firstNotNullOfOrNull { it.song.thumbnailUrl }
    }

    /** By artist, the most downloaded first, then by name. */
    fun byArtist(entries: List<DownloadEntry>): List<Group> = group(entries) { e ->
        HiddenList.mainArtist(e.song.artist).takeIf { it.isNotBlank() }
    }.map { (key, list) -> Group(key, spelling(list.map { HiddenList.mainArtist(it.song.artist) }), null, list) }
        .sortedWith(compareByDescending<Group> { it.entries.size }.thenBy { it.title.lowercase() })

    /** By album, by name. */
    fun byAlbum(entries: List<DownloadEntry>): List<Group> = group(entries) { e ->
        e.song.albumName?.trim()?.takeIf { it.isNotEmpty() }
    }.map { (key, list) ->
        val artists = list.map { HiddenList.mainArtist(it.song.artist) }.filter { it.isNotBlank() }
        val one = artists.map(HiddenList::normalize).distinct().singleOrNull()?.let { spelling(artists) }
        Group(key, spelling(list.mapNotNull { it.song.albumName?.trim() }), one, list)
    }.sortedBy { it.title.lowercase() }

    /** The group [key] names in [groups], for a tab's page. */
    fun find(groups: List<Group>, key: String): Group? = groups.firstOrNull { it.key == key }

    private fun group(entries: List<DownloadEntry>, name: (DownloadEntry) -> String?): List<Pair<String, List<DownloadEntry>>> {
        val out = LinkedHashMap<String, MutableList<DownloadEntry>>()
        for (e in entries) {
            val n = name(e) ?: continue
            out.getOrPut(HiddenList.normalize(n)) { ArrayList() } += e
        }
        return out.map { it.key to it.value }
    }

    /** The way most of [names] write it. */
    private fun spelling(names: List<String>): String =
        names.filter { it.isNotBlank() }.groupingBy { it.trim() }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
}
