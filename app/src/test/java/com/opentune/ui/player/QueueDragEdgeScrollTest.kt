package com.opentune.ui.player

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.theme.OpenTuneTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A row held at the bottom of a long queue scrolls the queue under it, and drops far below where it started. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h800dp-mdpi", application = Application::class)
class QueueDragEdgeScrollTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun holdingARowAtTheBottomEdgeScrollsTheQueue() {
        AppSettings.init(ApplicationProvider.getApplicationContext<Application>())
        val queue = mutableStateOf((0..59).map { Song("id$it", "Song $it", "Artist", null) })
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                QueuePane(
                    queue = queue.value, currentIndex = 0, upNext = (1..59).toList(), isPlaying = true, shuffle = false,
                    onPlayIndex = {}, onRemoveIndex = {},
                    onMove = { from, to -> queue.value = queue.value.toMutableList().apply { add(to, removeAt(from)) } },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        compose.waitForIdle()
        val bottom = compose.onRoot().fetchSemanticsNode().boundsInRoot.bottom
        val start = compose.onNodeWithText("Song 3").fetchSemanticsNode().boundsInRoot.center.y
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Song 3").performTouchInput {
            down(center)
            repeat(50) { advanceEventTime(16); moveBy(Offset(0f, 0f)) }
            // Down to the very bottom of the queue, then held there.
            val toEdge = (bottom - 8f) - start
            repeat(10) { advanceEventTime(16); moveBy(Offset(0f, toEdge / 10f)) }
            repeat(90) {
                advanceEventTime(16)
                moveBy(Offset(0f, 0f))
                compose.mainClock.advanceTimeByFrame()
            }
            up()
        }
        repeat(30) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        val at = compose.runOnIdle { queue.value.indexOfFirst { it.title == "Song 3" } }
        // Without the edge scroll it can only reach the last row on screen (about the 14th).
        assertTrue("Song 3 only got to place $at", at > 25)
    }
    /** Held at the top edge of a queue scrolled down, the row is carried up to the first place and dropped there. */
    @Test fun holdingARowAtTheTopEdgeCarriesItToTheTop() {
        AppSettings.init(ApplicationProvider.getApplicationContext<Application>())
        val queue = mutableStateOf((0..59).map { Song("id$it", "Song $it", "Artist", null) })
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                QueuePane(
                    queue = queue.value, currentIndex = 0, upNext = (1..59).toList(), isPlaying = true, shuffle = false,
                    onPlayIndex = {}, onRemoveIndex = {},
                    onMove = { from, to -> queue.value = queue.value.toMutableList().apply { add(to, removeAt(from)) } },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        compose.waitForIdle()
        // Scrolled down the queue, about 30 rows.
        compose.onRoot().performTouchInput { swipeUp(startY = bottom - 10f, endY = top + 10f, durationMillis = 600) }
        compose.waitForIdle()
        compose.onRoot().performTouchInput { swipeUp(startY = bottom - 10f, endY = top + 10f, durationMillis = 600) }
        compose.waitForIdle()
        val held = compose.runOnIdle { queue.value.indices.first { i -> i > 20 && runCatching { compose.onNodeWithText("Song $i").fetchSemanticsNode() }.isSuccess }.let { "Song $it" } }
        val top = compose.onRoot().fetchSemanticsNode().boundsInRoot.top
        val start = compose.onNodeWithText(held).fetchSemanticsNode().boundsInRoot.center.y
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText(held).performTouchInput {
            down(center)
            repeat(50) { advanceEventTime(16); moveBy(Offset(0f, 0f)) }
            val toEdge = (top + 8f) - start
            repeat(10) { advanceEventTime(16); moveBy(Offset(0f, toEdge / 10f)); compose.mainClock.advanceTimeByFrame() }
            repeat(240) {
                advanceEventTime(16)
                moveBy(Offset(0f, 0f))
                compose.mainClock.advanceTimeByFrame()
            }
            up()
        }
        repeat(30) { compose.mainClock.advanceTimeByFrame() }
        compose.waitForIdle()
        val at = compose.runOnIdle { queue.value.indexOfFirst { it.title == held } }
        assertTrue("$held ended at place $at, not carried to the top", at in 1..2)
    }
}
