package com.opentune.ui.home

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.history.History
import com.opentune.data.model.HomeShelf
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.ui.ScreenCache
import com.opentune.ui.browse.SongActions
import com.opentune.ui.library.ListeningHistoryScreen
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A song from what was played lately plays with its radio after it, as a song from Quick picks
 * does: the songs listed around it were only played around the same time, and queued after it
 * they had nothing to do with the song playing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi", application = android.app.Application::class)
class RecentsPlayTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var played: Pair<Song, String?>? = null
    private var listed: List<Song>? = null
    private val actions = SongActions(
        null, false,
        playAll = { songs, _, _, _ -> listed = songs },
        playNext = {}, addToQueue = {},
        playSong = { song, source -> played = song to source },
    )

    @Before fun listens() {
        History.init(ApplicationProvider.getApplicationContext())
        val now = System.currentTimeMillis()
        History.importJson(JsonArray((0 until 6).map { i ->
            buildJsonObject {
                put("videoId", "recent0000$i"); put("title", "Heard $i"); put("artist", "Artist $i")
                put("playedAt", now - i * 60_000L); put("listenedMs", 200_000L)
            }
        }))
    }

    // History is one for the whole run: these listens would show on other tests' pages.
    @After fun forget() = History.clear()

    @Test fun homeRecentsPlaysTheSongWithItsRadio() {
        ScreenCache.put(homeCacheKey(), listOf(HomeShelf("Recommended for you", (1..8).map { ShelfItem("Song $it", "Artist", null, "id$it", null) })))
        compose.setContent {
            MaterialTheme(darkColorScheme()) { Surface { HomeScreen(PaddingValues(), actions, {}, {}, {}) } }
        }
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Recently played").performClick()
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Heard 2")).fetchSemanticsNodes().isNotEmpty() }
        // The row in Recents (Speed dial, made from the same listens, shows the song too).
        compose.onNode(hasText("Heard 2") and hasText("Artist 2")).performClick()
        compose.waitForIdle()

        assertNull("the rest of Recents isn't queued after it", listed)
        assertEquals("recent00002", played?.first?.videoId)
        assertEquals("Recents", played?.second)
    }

    @Test fun listeningHistoryPlaysTheSongWithItsRadio() {
        compose.setContent { ListeningHistoryScreen(PaddingValues(), actions, onBack = {}) }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Heard 3")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Heard 3").performClick()
        compose.waitForIdle()

        assertNull("the songs played before it aren't queued after it", listed)
        assertEquals("recent00003", played?.first?.videoId)
        assertEquals("Listening history", played?.second)
    }
}
