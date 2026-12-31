package com.opentune.ui.search

import com.opentune.data.model.BrowseItem
import com.opentune.data.model.BrowseType
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import com.opentune.data.model.UiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SearchSectionsTest {
    private fun song(id: String, title: String = "Song $id", length: String? = "3:20", explicit: Boolean = false) =
        Song(id, title, "Artist", null, durationText = length, isExplicit = explicit)
    private fun track(id: String, title: String = "Song $id", length: String? = "3:20", explicit: Boolean = false) = SearchResult.Track(song(id, title, length, explicit))
    private fun browse(id: String, title: String, type: BrowseType) = SearchResult.Browse(BrowseItem(id, title, "", null, type))
    private fun sections(rows: List<SearchResult>, query: String, filter: SearchFilter = SearchFilter.ALL, library: LibraryFound? = null) =
        searchSections(rows, query, filter, library) { true }

    @Test fun anArtistLookedForByNameIsTheTopResult() {
        val rows = listOf(browse("UC1", "Beyoncé", BrowseType.ARTIST), track("a"), browse("UC2", "Beyonce Covers", BrowseType.ARTIST))
        val found = sections(rows, "beyonce")
        assertEquals(listOf(TOP_RESULT, "Songs", "Artists"), found.map { it.title })
        assertEquals(listOf(rows[0]), found[0].rows)
        assertEquals(listOf(rows[2]), found[2].rows)
        // Something else first isn't the answer to what was asked.
        assertEquals("Artists", sections(rows, "halo")[0].title)
        // A page of one kind has no top result.
        assertEquals(listOf("Artists"), sections(listOf(rows[0]), "beyonce", SearchFilter.ARTISTS).map { it.title })
    }

    @Test fun eachKindOfTheMixedPageOpensItsOwn() {
        val rows = listOf(track("a"), browse("MPRE1", "Album", BrowseType.ALBUM))
        assertEquals(listOf(SearchFilter.SONGS, SearchFilter.ALBUMS), sections(rows, "x").map { it.all })
        assertNull(sections(rows.take(1), "x", SearchFilter.SONGS)[0].all)
    }

    @Test fun whatTheLibraryHasFollowsTheSongs() {
        val rows = listOf(SearchResult.TopTrack(song("t")), track("a"), browse("MPRE1", "Album", BrowseType.ALBUM))
        val mine = LibraryFound("x", listOf(song("a"), song("m1"), song("m2"), song("m3"), song("m4")))
        val found = sections(rows, "x", library = mine)
        assertEquals(listOf(TOP_RESULT, "Songs", FROM_LIBRARY, "Albums"), found.map { it.title })
        // "a" is listed above already.
        assertEquals(listOf("m1", "m2", "m3"), found[2].rows.map { it.song()!!.videoId })
        assertEquals(listOf(FROM_LIBRARY), sections(emptyList(), "x", library = mine).map { it.title })
    }

    @Test fun theLibraryOfAnotherSearchIsNotShown() {
        val page = FoundPage("new", SearchFilter.ALL, UiState.Error("offline"))
        assertNull(shownPage(page, LibraryFound("old", listOf(song("m")))) { true }.library)
        assertEquals("m", shownPage(page, LibraryFound("new", listOf(song("m")))) { true }.library!!.rows.single().song()!!.videoId)
        assertNull(shownPage(page.copy(filter = SearchFilter.SONGS), LibraryFound("new", listOf(song("m")))) { true }.library)
    }

    @Test fun episodesComeAfterEverythingAndAreNeverTheTopResult() {
        val episode = SearchResult.Episode(song("e"), "Episode • Jul 24 • Show")
        val rows = listOf(episode, track("a"), browse("MPRE1", "Album", BrowseType.ALBUM))
        val found = sections(rows, "Song e")
        assertEquals(listOf("Songs", "Albums", EPISODES), found.map { it.title })
        assertEquals(listOf(episode), found.last().rows)
        assertNull(found.last().all)
    }

    @Test fun theSameRecordingIsListedOnce() {
        val rows = listOf(track("a", "Halo", "4:21"), track("b", "Halo", "4:22"), track("c", "Halo", "3:02"), track("d", "Halo", "4:21", explicit = true), track("e", "Halo", null))
        assertEquals(listOf("a", "c", "d", "e"), withoutCopies(rows).map { it.song()!!.videoId })
    }

    @Test fun hiddenSongsAreLeftOut() {
        val rows = listOf(SearchResult.TopTrack(song("ai")), track("a"))
        assertEquals(listOf("a"), searchSections(rows, "x", SearchFilter.ALL, null) { it.videoId != "ai" }.flatMap { it.rows }.map { it.song()!!.videoId })
    }

    @Test fun yourOwnSearchesComeBackWhileTyping() {
        val recent = listOf("Beyoncé halo", "adele", "best of beyonce", "beyonce", "beyonce live")
        assertEquals(listOf("Beyoncé halo", "best of beyonce"), recentFor("beyonce", recent))
        assertEquals(emptyList<String>(), recentFor(" ", recent))
    }
}
