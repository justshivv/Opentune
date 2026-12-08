package com.opentune.data.telegram

import com.opentune.data.model.Song

/** An album put together from the songs' tags: same album title by the same album artist. */
data class TgAlbum(val id: String, val title: String, val artist: String, val year: Int?, val art: String?, val songs: List<Song>)

/** An artist with their albums and every song credited to them. */
data class TgArtist(val id: String, val name: String, val art: String?, val albums: List<TgAlbum>, val songs: List<Song>)

/**
 * Songs, albums and artists from the Telegram library, grouped the way the phone's own music is
 * named: an album is its title with its album artist (or the artist when there's none), in disc
 * and track order; an artist is everyone credited as album artist or artist.
 */
object TelegramLibraryView {
    /** Every song, newest posted first. */
    fun songs(tracks: List<TgTrack>): List<Song> = tracks.sortedByDescending { it.addedAt }.map { it.toSong() }

    fun albums(tracks: List<TgTrack>): List<TgAlbum> =
        tracks.filter { !it.info.album.isNullOrBlank() }
            .groupBy { albumKey(it) }
            .map { (key, list) ->
                val sorted = list.sortedWith(compareBy<TgTrack>({ it.info.discNumber ?: 1 }, { it.info.trackNumber ?: Int.MAX_VALUE }, { it.info.title.orEmpty().lowercase() }))
                val first = sorted.first()
                TgAlbum(
                    id = key,
                    title = first.info.album.orEmpty(),
                    artist = albumArtistOf(first),
                    year = sorted.firstNotNullOfOrNull { it.info.year },
                    art = sorted.firstNotNullOfOrNull { it.art },
                    songs = sorted.map { it.toSong() },
                )
            }
            .sortedBy { it.title.lowercase() }

    fun artists(tracks: List<TgTrack>): List<TgArtist> {
        val albums = albums(tracks)
        return tracks.groupBy { artistKey(albumArtistOf(it)) }
            .map { (key, list) ->
                val name = list.groupingBy { albumArtistOf(it) }.eachCount().maxByOrNull { it.value }!!.key
                val theirs = albums.filter { artistKey(it.artist) == key }
                TgArtist(
                    id = key,
                    name = name,
                    art = theirs.firstNotNullOfOrNull { it.art } ?: list.firstNotNullOfOrNull { it.art },
                    albums = theirs,
                    songs = list.sortedBy { it.info.title.orEmpty().lowercase() }.map { it.toSong() },
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    /** Songs whose title, artist or album has [query] in it. */
    fun search(tracks: List<TgTrack>, query: String): List<Song> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return tracks.filter { t ->
            listOfNotNull(t.info.title, t.info.artist, t.info.album, t.info.albumArtist, t.fileName).any { it.contains(q, ignoreCase = true) }
        }.map { it.toSong() }
    }

    fun album(tracks: List<TgTrack>, id: String): TgAlbum? = albums(tracks).firstOrNull { it.id == id }
    fun artist(tracks: List<TgTrack>, id: String): TgArtist? = artists(tracks).firstOrNull { it.id == id }

    private fun albumArtistOf(t: TgTrack): String = t.info.albumArtist?.takeIf { it.isNotBlank() } ?: t.info.artist ?: TelegramMetadata.UNKNOWN_ARTIST
    private fun artistKey(name: String) = name.trim().lowercase()
    private fun albumKey(t: TgTrack) = artistKey(albumArtistOf(t)) + "\u0001" + t.info.album.orEmpty().trim().lowercase()
}
