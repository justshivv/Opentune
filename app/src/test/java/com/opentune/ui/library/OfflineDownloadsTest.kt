package com.opentune.ui.library

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.download.DownloadEntry
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.library.SongRef
import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.settings.AppSettings
import com.opentune.ui.browse.SongActions
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Offline, Home and Library first list what's downloaded; online they don't. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OfflineDownloadsTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var played: Triple<List<String>, Int, String?>? = null
    private val actions = SongActions(null, false, { songs, at, _, source -> played = Triple(songs.map { it.videoId }, at, source) }, {}, {})
    private val episode = PodcastFeeds.episodeId("https://example.invalid/a.mp3")

    @Before fun setUp() {
        AppSettings.init(ApplicationProvider.getApplicationContext())
        downloads(
            entry("old", "Older song", 1), entry("new", "Newer song", 3), entry("rude", "Explicit song", 2, explicit = true),
            entry("coming", "Still coming", 4, state = DownloadState.DOWNLOADING), entry(episode, "An episode", 5),
        )
    }

    @After fun tearDown() {
        downloads()
        Offline.settled(online = true)
        AppSettings.updateUi { it.copy(podcasts = true) }
        AppSettings.updateLibrary { it.copy(hideExplicit = false) }
    }

    private fun entry(id: String, title: String, at: Long, explicit: Boolean? = null, state: DownloadState = DownloadState.DONE) =
        DownloadEntry(SongRef(id, title, "Tavi Rune", explicit = explicit), state, addedAt = at)

    /** Puts [list] in Downloads as it stands (test fixture only). */
    private fun downloads(vararg list: DownloadEntry) {
        val field = Downloads::class.java.getDeclaredField("_entries").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        (field.get(Downloads) as MutableStateFlow<Map<String, DownloadEntry>>).value = list.associateBy { it.song.videoId }
    }

    private fun show() = compose.setContent { MaterialTheme { OfflineDownloads(actions, onShowAll = null) } }

    @Test fun shownOnlyWhileOffline() {
        show()
        compose.onNodeWithText("Newer song").assertDoesNotExist()
        Offline.settled(online = false)
        compose.waitForIdle()
        compose.onNodeWithText("Newer song").assertIsDisplayed()
        compose.onNodeWithText("An episode").assertIsDisplayed()
        compose.onNodeWithText("Still coming").assertDoesNotExist()
        Offline.settled(online = true)
        compose.waitForIdle()
        compose.onNodeWithText("Newer song").assertDoesNotExist()
    }

    @Test fun aSongPlaysOnThroughTheSongsAndAnEpisodeThroughTheEpisodes() {
        Offline.settled(online = false)
        show()
        compose.onNodeWithText("Explicit song").performClick()
        assertEquals(Triple(listOf("new", "rude", "old"), 1, "Downloads"), played)
        compose.onNodeWithText("An episode").performClick()
        assertEquals(Triple(listOf(episode), 0, "Podcasts"), played)
    }

    @Test fun leavesOutWhatSettingsHide() {
        Offline.settled(online = false)
        AppSettings.updateUi { it.copy(podcasts = false) }
        AppSettings.updateLibrary { it.copy(hideExplicit = true) }
        show()
        compose.onNodeWithText("Newer song").assertIsDisplayed()
        compose.onNodeWithText("Explicit song").assertDoesNotExist()
        compose.onNodeWithText("An episode").assertDoesNotExist()
    }
}
