package com.opentune.data

import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import java.text.Normalizer

/**
 * The All page of a search. YouTube Music's mixed page alone often misses the song: it lists three
 * or four, a well-known one may be only among the suggestions or on the Songs page, and one that is
 * there only as a video was left out whenever any other song was found.
 */
internal object MixedSearch {
    /** Songs on the page, at least, where the Songs page has that many. */
    const val SONGS = 8
    private const val VIDEOS = 5

    /**
     * [page]'s rows with the songs it misses: those [suggested] for these words before its own,
     * then more of the Songs page ([songs]) after them. Its videos are added when no song found is
     * what was asked for, and its top result, a video, whenever no song found is the same one.
     */
    fun merged(query: String, page: InnertubeParser.SearchPage, suggested: List<Song>, songs: List<Song>): List<SearchResult> {
        // A song an artist put up as an "episode" gives its place to the song proper, where there is one.
        fun proper(upload: Song): Song? = (suggested + page.rows.mapNotNull { (it as? SearchResult.Track)?.song } + songs)
            .firstOrNull { it.videoId !in page.uploads && !it.isVideo && covers(it, upload) }
            ?.let { s -> songs.firstOrNull { it.videoId == s.videoId || same(it, s) } ?: s }
        val top = page.rows.take(page.cards).map { row ->
            if (row is SearchResult.TopTrack && row.song.videoId in page.uploads) SearchResult.TopTrack(proper(row.song) ?: row.song) else row
        }
        val topIds = top.mapNotNullTo(HashSet()) { (it as? SearchResult.TopTrack)?.song?.videoId }
        val rest = page.rows.drop(page.cards).filterNot { row ->
            row is SearchResult.Track && (row.song.videoId in topIds || row.song.videoId in page.uploads && proper(row.song) != null)
        }
        val own = rest.mapNotNull { (it as? SearchResult.Track)?.song }
        val listed = (top.mapNotNull { (it as? SearchResult.TopTrack)?.song } + own).toMutableList()
        val known = listed + songs
        // The same song from the other pages says more (its length, its album) than a suggestion does.
        val first = suggested.filter { answers(it, query) }
            .map { s -> known.firstOrNull { it.videoId == s.videoId } ?: known.firstOrNull { same(it, s) } ?: s }
            .distinctBy { it.videoId }
            .filter { it.videoId !in topIds }
        val firstIds = first.mapTo(HashSet()) { it.videoId }
        listed += first.filter { s -> listed.none { it.videoId == s.videoId } }
        val more = songs.filter { s -> listed.none { it.videoId == s.videoId } }.distinctBy { it.videoId }
            .take((SONGS - listed.size).coerceAtLeast(0))
        listed += more

        val found = listed.any { answers(it, query) }
        val topVideo = page.topVideo?.takeUnless { v -> listed.any { covers(it, v) } }
        val videos = (listOfNotNull(topVideo) + if (found) emptyList() else page.videos).distinctBy { it.videoId }.take(VIDEOS).map(SearchResult::Track)

        val body = rest.filterNot { it is SearchResult.Track && it.song.videoId in firstIds }
        val start = body.indexOfFirst { it is SearchResult.Track }
        val end = body.indexOfLast { it is SearchResult.Track } + 1
        val before = if (start < 0) emptyList() else body.take(start)
        val inner = if (start < 0) emptyList() else body.subList(start, end)
        val after = if (start < 0) body else body.drop(end)
        val songRows = first.map(SearchResult::Track) + inner + more.map(SearchResult::Track)
        return top + before + (if (found) songRows + videos else videos + songRows) + after
    }

    /** Whether [song] is one that [query] could mean: each of its words starts one of the song's. */
    fun answers(song: Song, query: String): Boolean {
        val asked = words(query)
        val has = words("${song.title} ${song.artist} ${song.albumName.orEmpty()}")
        return asked.isNotEmpty() && asked.all { a -> has.any { it.startsWith(a) } }
    }

    /** Whether [video] is [song] under a longer name: "Kesariya - Lyrics | Pritam | Arijit Singh". */
    private fun covers(song: Song, video: Song): Boolean {
        val has = words("${video.title} ${video.artist}").toSet()
        val title = words(song.title.replace(BRACKETS, " "))
        val artist = words(song.artist)
        return title.isNotEmpty() && title.all { it in has } && artist.any { it.length > 1 && it in has }
    }

    private fun same(a: Song, b: Song) = words(a.title) == words(b.title) && words(a.artist) == words(b.artist)

    /** Small letters without accents. Vowel signs (Hindi, Bengali…) are part of their word and stay. */
    private fun words(text: String): List<String> =
        Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD).replace(ACCENTS, "").split(BREAKS).filter { it.isNotEmpty() }

    private val ACCENTS = Regex("[\\u0300-\\u036F]")
    private val BREAKS = Regex("[^\\p{L}\\p{M}\\p{N}]+")
    private val BRACKETS = Regex("[(\\[][^)\\]]*[)\\]]")
}
