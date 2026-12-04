package com.opentune.data

import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Issue #141: where YouTube Music offers no song catalogue (no Songs chip on the site), a Songs
 * search answers "No results" while the same search's videos are there. The Songs tab shows
 * those videos then, rather than nothing. Both responses are YouTube Music's own, trimmed.
 */
class SongsSearchFallbackTest {
    private fun fixture(name: String): JsonObject =
        Json.parseToJsonElement(javaClass.getResourceAsStream("/innertube/$name")!!.bufferedReader().use { it.readText() }).jsonObject

    private val empty = InnertubeParser.parseSearchPage(fixture("search-songs-no-results.json"))

    @Test fun anEmptySongsSearchShowsTheSameSearchsVideos() = runBlocking {
        assertTrue(empty.rows.isEmpty())
        var asked = 0
        val page = MusicRepository.songsOrVideos("shape of you", SearchFilter.SONGS, empty) { asked++; fixture("search-videos-only-shape-of-you.json") }
        assertEquals(1, asked)
        val songs = page.rows.mapNotNull { (it as? SearchResult.Track)?.song }
        assertTrue("rows ${page.rows}", songs.size >= 3)
        assertTrue(songs.all { it.videoId.isNotBlank() })
        assertTrue(songs.any { it.title.contains("Shape of You", ignoreCase = true) })
    }

    @Test fun songsThatCameBackAndOtherTabsAreLeftAlone() = runBlocking {
        val found = InnertubeParser.SearchPage(listOf(SearchResult.Track(com.opentune.data.model.Song("x", "Song", "Artist", null))), null)
        assertSame(found, MusicRepository.songsOrVideos("q", SearchFilter.SONGS, found) { error("not asked") })
        assertSame(empty, MusicRepository.songsOrVideos("q", SearchFilter.ALBUMS, empty) { error("not asked") })
    }

    @Test fun aFailedVideoSearchLeavesTheEmptyPage() = runBlocking {
        assertSame(empty, MusicRepository.songsOrVideos("q", SearchFilter.SONGS, empty) { throw java.io.IOException("offline") })
    }
}
