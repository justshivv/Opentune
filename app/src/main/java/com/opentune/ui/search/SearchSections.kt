package com.opentune.ui.search

import com.opentune.data.model.BrowseType
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import com.opentune.data.model.UiState
import java.text.Normalizer
import kotlin.math.abs

/** One part of the results page, under its own heading. */
internal data class SearchSection(
    val title: String,
    val rows: List<SearchResult> = emptyList(),
    /** What "Show all" turns the page to; null where there's nothing more to show. */
    val all: SearchFilter? = null,
    /** Playlists and saved albums, in the library's own part. */
    val lists: List<LibraryList> = emptyList(),
)

/** What a search found in the library, for the page of [query]. */
internal data class LibraryFound(val query: String, val songs: List<Song> = emptyList(), val lists: List<LibraryList> = emptyList())

/** A search as YouTube Music answered it. The words and the filter travel with the answer, so one is never drawn as another's. */
internal data class FoundPage(val query: String, val filter: SearchFilter, val state: UiState<List<SearchResult>>)

/** [FoundPage] ready to draw. */
internal data class ShownPage(
    val query: String,
    val filter: SearchFilter,
    val state: UiState<List<SearchSection>>,
    /** What the library has, for when YouTube Music couldn't be asked. */
    val library: SearchSection? = null,
    /** Rows read so far, shown or not: the next page is asked for once per count. */
    val read: Int = 0,
)

internal const val TOP_RESULT = "Top result"
internal const val EPISODES = "Episodes"
internal const val FROM_LIBRARY = "From your library"

internal fun SearchResult.song(): Song? = when (this) {
    is SearchResult.TopTrack -> song
    is SearchResult.Track -> song
    is SearchResult.Browse, is SearchResult.Episode -> null
}

/** [page] cut into its sections, with the songs [shows] turns down left out. */
internal fun shownPage(page: FoundPage, library: LibraryFound, shows: (Song) -> Boolean): ShownPage {
    val mine = library.takeIf { page.filter == SearchFilter.ALL && it.query == page.query }
    return when (val state = page.state) {
        is UiState.Loading -> ShownPage(page.query, page.filter, state)
        is UiState.Error -> ShownPage(page.query, page.filter, state, mine?.let { librarySection(it, emptySet()) })
        is UiState.Success -> ShownPage(page.query, page.filter, UiState.Success(searchSections(state.data, page.query, page.filter, mine, shows)), read = state.data.size)
    }
}

/**
 * The results in sections, in the order YouTube Music gives them. The mixed page starts with
 * its best answer, whatever kind it is, and has the library's own matches after the songs.
 */
internal fun searchSections(rows: List<SearchResult>, query: String, filter: SearchFilter, library: LibraryFound?, shows: (Song) -> Boolean): List<SearchSection> {
    val left = withoutCopies(rows.filter { r -> r.song()?.let(shows) ?: true })
    val mixed = filter == SearchFilter.ALL
    val top = left.firstOrNull()?.takeIf { it is SearchResult.TopTrack || mixed && it is SearchResult.Browse && named(it.item.title, query) }
    val (episodes, others) = (if (top == null) left else left.drop(1)).partition { it is SearchResult.Episode }
    val sections = others.groupBy(::kindOf)
        .map { (kind, found) -> SearchSection(kind?.label ?: "More", found, kind.takeIf { mixed }) }.toMutableList()
    if (library != null) {
        // A song YouTube Music already lists here isn't listed twice.
        librarySection(library, left.mapNotNullTo(HashSet()) { it.song()?.videoId })
            ?.let { sections.add(sections.indexOfFirst { s -> s.all == SearchFilter.SONGS } + 1, it) }
    }
    if (episodes.isNotEmpty()) sections += SearchSection(EPISODES, episodes)
    if (top != null) sections.add(0, SearchSection(TOP_RESULT, listOf(top)))
    return sections
}

private fun librarySection(found: LibraryFound, listed: Set<String>): SearchSection? {
    val songs = found.songs.filter { it.videoId !in listed }.take(LIBRARY_SONGS)
    val lists = found.lists.take(LIBRARY_LISTS)
    return if (songs.isEmpty() && lists.isEmpty()) null else SearchSection(FROM_LIBRARY, songs.map(SearchResult::Track), lists = lists)
}

private fun kindOf(r: SearchResult): SearchFilter? = when (r) {
    is SearchResult.TopTrack -> SearchFilter.SONGS
    is SearchResult.Track -> if (r.song.isVideo) SearchFilter.VIDEOS else SearchFilter.SONGS
    is SearchResult.Browse -> when (r.item.type) {
        BrowseType.ARTIST -> SearchFilter.ARTISTS
        BrowseType.ALBUM -> SearchFilter.ALBUMS
        BrowseType.PLAYLIST -> SearchFilter.PLAYLISTS
        else -> null
    }
    is SearchResult.Episode -> null
}

/**
 * [rows] with each recording once. A song is often there from its single and again from the album,
 * the same row twice to read. A clean and an explicit copy are told apart by their mark and both stay.
 */
internal fun withoutCopies(rows: List<SearchResult>): List<SearchResult> {
    val seen = HashMap<String, MutableList<Long>>()
    return rows.filter { r ->
        val song = r.song()?.takeIf { !it.isVideo } ?: return@filter true
        val length = seconds(song.durationText) ?: return@filter true
        val lengths = seen.getOrPut("${folded(song.title)}|${folded(song.artist)}|${song.isExplicit == true}") { mutableListOf() }
        if (lengths.any { abs(it - length) <= 1 }) false else lengths.add(length)
    }
}

private fun named(title: String, query: String): Boolean {
    val name = folded(title)
    val words = folded(query).trim()
    return name.isNotEmpty() && words.isNotEmpty() && (words in name || name in words)
}

private fun seconds(text: String?): Long? =
    text?.split(':')?.takeIf { it.size in 2..3 }?.fold(0L) { sum, part -> sum * 60 + (part.trim().toLongOrNull() ?: return null) }

private val marks = Regex("\\p{Mn}+")

/** [text] for looking words up in: small letters, no accents, so "beyonce" finds "Beyoncé". */
internal fun folded(text: String): String {
    val small = text.lowercase()
    return if (small.all { it.code < 128 }) small else Normalizer.normalize(small, Normalizer.Form.NFD).replace(marks, "")
}

/** The searches made before that hold what's typed so far, first among the ways to finish it. */
internal fun recentFor(typed: String, recent: List<String>): List<String> {
    val words = folded(typed.trim())
    return if (words.isEmpty()) emptyList() else recent.filter { folded(it).let { r -> words in r && r != words } }.take(RECENT_WHILE_TYPING)
}

private const val LIBRARY_SONGS = 3
private const val LIBRARY_LISTS = 2
private const val RECENT_WHILE_TYPING = 2
