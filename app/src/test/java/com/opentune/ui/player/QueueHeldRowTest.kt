package com.opentune.ui.player

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.theme.OpenTuneTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A row held and let go where it was, while the queue moved on under it: Up next shows the
 * queue as it is now, not as it was when the row was picked up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = Application::class)
class QueueHeldRowTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun theSongThatStartedWhileARowWasHeldLeavesUpNext() {
        AppSettings.init(ApplicationProvider.getApplicationContext<Application>())
        val queue = (0..6).map { Song("id$it", "Song $it", "Artist", null) }
        // Song 1 playing (Song 0 played, folded away), Songs 2 to 6 to come.
        val current = mutableIntStateOf(1)
        val upNext = mutableStateOf((2..6).toList())
        var moves = 0
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                QueuePane(
                    queue = queue, currentIndex = current.intValue, upNext = upNext.value, isPlaying = true, shuffle = false,
                    onPlayIndex = {}, onRemoveIndex = {}, onMove = { _, _ -> moves++ },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        compose.waitForIdle()
        // Held, the row keeps a frame loop running (it scrolls the list near an edge): frames by hand.
        compose.mainClock.autoAdvance = false
        fun frames(n: Int) = repeat(n) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
        compose.onNodeWithText("Song 4").performTouchInput { down(center) }
        // Past the long press: the row is picked up, and carried a little, less than a row.
        frames(50)
        compose.onNodeWithText("Song 4").performTouchInput { repeat(5) { moveBy(androidx.compose.ui.geometry.Offset(0f, 4f)) } }
        frames(5)
        // Song 1 ends while the row is held: Song 2 plays, Songs 3 to 6 are to come.
        compose.runOnUiThread {
            current.intValue = 2
            upNext.value = (3..6).toList()
        }
        frames(5)
        // Held, the rows stay as they were (a drag moves them itself): Song 2 is shown playing and still to come.
        assertEquals("the row was picked up", 2, compose.onAllNodesWithText("Song 2").fetchSemanticsNodes().size)
        // Let go short of the next row: it stays where it was.
        compose.onNodeWithText("Song 4").performTouchInput { up() }
        frames(30)

        assertEquals(0, moves)
        // Song 2 is listed once, as Now playing, not again under Up next.
        assertEquals(1, compose.onAllNodesWithText("Song 2").fetchSemanticsNodes().size)
        fun top(name: String) = compose.onNodeWithText(name).fetchSemanticsNode().boundsInRoot.top
        assertEquals(listOf("Song 2", "Song 3", "Song 4", "Song 5", "Song 6"), (2..6).map { "Song $it" }.sortedBy { top(it) })
    }
}
