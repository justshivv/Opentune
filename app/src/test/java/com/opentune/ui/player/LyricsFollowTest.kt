package com.opentune.ui.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.LyricWord
import com.opentune.data.lyrics.Lyrics
import com.opentune.ui.LyricsState
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The synced page while a song plays, with the clock driven by hand: a hand on the list
 * pauses the follow, which picks up again a few seconds after the list comes to rest (or
 * at once on "Back to the music"), and the list itself doesn't recompose as the words
 * are swept. The lines are made up.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class LyricsFollowTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val lines = (0 until 30).map { i ->
        val start = 1_000L + i * 2_600L
        val words = listOf("Line ", "number ", "$i ", "of ", "the ", "harbour ", "song")
        var t = start
        LyricLine(start, start + 2_400, words.joinToString(""), words.map { w -> LyricWord(w, t, t + 300).also { t += 300 } }, true)
    }
    private val now = longArrayOf(0L)

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Box(Modifier.fillMaxSize().testTag("page")) {
                    LyricsView(LyricsState.Found(Lyrics.Synced(lines, "Test")), position = { now[0] }, onSeek = {}, playing = { true })
                }
            }
        }
        frames(3)
    }

    private fun frames(n: Int) = repeat(n) { now[0] += 16; compose.mainClock.advanceTimeBy(16) }

    private fun playTo(ms: Long) { while (now[0] < ms) frames(1) }

    /** How far the top of line [i] is below the page's top, in dp. */
    private fun topOf(i: Int): Float {
        val page = compose.onNodeWithTag("page").getUnclippedBoundsInRoot()
        val line = compose.onNodeWithText(lines[i].text, useUnmergedTree = true).getUnclippedBoundsInRoot()
        return (line.top - page.top).value
    }

    @Test fun theSungLineIsHeldAtTheSameAnchorLineAfterLine() {
        show()
        val tops = (4..7).map { i ->
            playTo(lines[i].startMs + 900)
            topOf(i)
        }
        assertTrue("tops $tops", tops.zipWithNext().all { (a, b) -> abs(a - b) < 1f })
    }

    @Test fun aHandOnTheListPausesTheFollowUntilItHasRestedAWhile() {
        show()
        playTo(lines[5].startMs + 900)
        val anchored = topOf(5)
        compose.onNodeWithTag("page").performTouchInput { swipeDown(startY = centerY - 300f, endY = centerY + 500f, durationMillis = 300) }
        frames(60)
        compose.onNodeWithText("Back to the music").assertExists()
        // Still paused a moment later, even as the song moves on a line.
        playTo(lines[6].startMs + 900)
        compose.onNodeWithText("Back to the music").assertExists()
        assertTrue(abs(topOf(6) - anchored) > 40f)
        // A few seconds at rest: it picks up again, gliding back to the line being sung.
        frames(260)
        assertEquals(0, compose.onAllNodes(androidx.compose.ui.test.hasText("Back to the music")).fetchSemanticsNodes().size)
        val line = lines.indexOfLast { it.startMs <= now[0] + 150 } + 1
        playTo(lines[line].startMs + 900)
        assertEquals(anchored, topOf(line), 1.5f)
    }

    @Test fun backToTheMusicResumesAtOnce() {
        show()
        playTo(lines[5].startMs + 300)
        val anchored = topOf(5)
        compose.onNodeWithTag("page").performTouchInput { swipeDown(startY = centerY - 300f, endY = centerY + 500f, durationMillis = 300) }
        frames(30)
        assertTrue(abs(topOf(5) - anchored) > 40f)
        // Still well inside line 5 when the list has glided back.
        compose.onNodeWithText("Back to the music").performClick()
        frames(45)
        assertEquals(anchored, topOf(5), 1.5f)
    }

    @Test fun theListDoesNotRecomposeAsTheWordsAreSwept() {
        show()
        playTo(lines[5].startMs + 200)
        frames(40)
        val recomposer = Recomposer.runningRecomposers.value.first()
        val before = recomposer.changeCount
        // About two seconds inside line 5: every frame sweeps its words, none changes the line.
        playTo(lines[5].startMs + 2_200)
        val during = recomposer.changeCount - before
        println("Recompositions in 2 s of sweeping inside one line: $during")
        assertTrue("recomposed $during times", during <= 2)
    }
}
