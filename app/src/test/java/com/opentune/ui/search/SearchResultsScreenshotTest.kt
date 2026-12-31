package com.opentune.ui.search

import android.graphics.Bitmap
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import com.opentune.data.model.BrowseItem
import com.opentune.data.model.BrowseType
import com.opentune.data.model.SearchFilter
import com.opentune.data.model.SearchResult
import com.opentune.data.model.Song
import com.opentune.data.model.UiState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Draws the results page to build/screenshots with made-up results (no network, so no covers). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class SearchResultsScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private fun song(id: String, title: String) = Song(id, title, "Tame Impala", null, durationText = "3:43")
    private val rows = listOf(
        SearchResult.Browse(BrowseItem("UC1", "Tame Impala", "Artist • 27M monthly audience", null, BrowseType.ARTIST)),
        SearchResult.Track(song("a", "The Less I Know The Better")),
        SearchResult.Track(song("b", "Loser")),
        SearchResult.Browse(BrowseItem("MPRE1", "Currents", "Album • Tame Impala • 2015", null, BrowseType.ALBUM)),
        SearchResult.Browse(BrowseItem("VL1", "This Is Tame Impala", "Playlist • 50 songs", null, BrowseType.PLAYLIST)),
    )
    private val mine = LibraryFound("tame impala", listOf(song("m", "Borderline")), listOf(LibraryList("pl:1", "Tame Impala nights", "24 songs", null, emptyList(), playlistId = "1")))

    private fun draw(page: ShownPage, onPlay: (Song) -> Unit = {}, onShowAll: (SearchFilter) -> Unit = {}) = compose.setContent {
        MaterialTheme(darkColorScheme(primary = Color(0xFFFF8A65))) {
            Surface(color = Color(0xFF0B0B0E), contentColor = Color(0xFFECE6F0)) { Results(page, PaddingValues(), "b", true, onPlay, {}, {}, {}, {}, onShowAll = onShowAll) }
        }
    }

    @Test fun mixedPage() {
        val asked = mutableListOf<SearchFilter>()
        draw(shownPage(FoundPage("tame impala", SearchFilter.ALL, UiState.Success(rows)), mine) { true }) { asked += it }
        save("search-results")
        compose.onAllNodesWithText("Show all")[0].performClick()
        assertEquals(listOf(SearchFilter.SONGS), asked)
    }

    /** An episode opened an empty page, "0 songs": it plays from its row, and is kept as an episode. */
    @Test fun anEpisodePlaysFromItsRow() {
        val episode = SearchResult.Episode(song("ep1", "Rahen Na Rahen").copy(artist = "Lata Mangeshkar"), "Episode \u2022 Jul 24 \u2022 Lata Mangeshkar", "Jul 24", "MPSP1")
        val played = mutableListOf<Song>()
        draw(shownPage(FoundPage("rahe na rahe", SearchFilter.ALL, UiState.Success(listOf(rows[1], episode, rows[3]))), LibraryFound("rahe na rahe", emptyList())) { true }, onPlay = { played += it })
        save("search-episode")
        compose.onAllNodesWithText("Rahen Na Rahen")[0].performClick()
        assertEquals(listOf("ep1"), played.map { it.videoId })
        assertEquals(true, com.opentune.data.podcasts.Podcasts.isEpisode("ep1"))
    }

    @Test fun offlineStillShowsTheLibrary() {
        draw(shownPage(FoundPage("tame impala", SearchFilter.ALL, UiState.Error("You're offline. Check your connection and try again.")), mine) { true })
        save("search-offline")
        compose.onAllNodesWithText("Borderline")[0].assertExists()
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val dir = File("build/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
