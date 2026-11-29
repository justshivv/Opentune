package com.opentune.ui.player

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.LyricWord
import com.opentune.data.settings.LyricsAnimation
import org.junit.Assert.*
import kotlin.math.abs
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class)
class LyricLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun becomingActiveKeepsTheSameTextNodeAndBounds() {
        val active = mutableStateOf(false)
        val line = line(listOf("A steady ", "line of lyrics"))
        compose.setContent {
            MaterialTheme {
                LyricLineView(line, 0, active.value, LyricsAnimation.MINIMAL, false, { 400L }, {})
            }
        }
        val before = compose.onNodeWithText(line.text, useUnmergedTree = true).fetchSemanticsNode()
        compose.runOnIdle { active.value = true }
        compose.waitForIdle()
        val after = compose.onNodeWithText(line.text, useUnmergedTree = true).fetchSemanticsNode()
        assertEquals("Activation must not replace the text layout", before.id, after.id)
        assertEquals(before.boundsInRoot, after.boundsInRoot)
    }

    @Test fun rtlWordsRunLeftwardsAlongTheStrip() {
        val line = line(listOf("مرحبا ", "بكم ", "هنا"), rtl = true)
        compose.setContent {
            val layout = rememberTextMeasurer().measure(AnnotatedString(line.text), TextStyle(fontSize = 28.sp, textDirection = TextDirection.Rtl), constraints = Constraints(maxWidth = 1000))
            val strip = SweepLayout.of(layout, line, line.text, rtl = true)
            assertEquals(1, strip.rows)
            // Each word starts on the strip where the one before ended (or later), and on screen lies to its left.
            assertTrue((1 until 3).all { strip.wordFrom[it] >= strip.wordTo[it - 1] - 0.5f })
            assertTrue((1 until 3).all { strip.xOn(0, strip.wordFrom[it]) <= strip.xOn(0, strip.wordTo[it - 1]) + 0.5f })
            assertEquals(strip.rowRight[0], strip.xOn(0, 0f), 0.01f)
        }
        compose.waitForIdle()
    }

    @Test fun aWrappedLineIsOneStripRowAfterRow() {
        val line = line(listOf("A very long lyric with ", "several wrapped words"))
        compose.setContent {
            val layout = rememberTextMeasurer().measure(AnnotatedString(line.text), TextStyle(fontSize = 28.sp), constraints = Constraints(maxWidth = 180))
            val strip = SweepLayout.of(layout, line, line.text, rtl = false)
            assertTrue(strip.rows > 1)
            assertEquals(layout.lineCount, strip.rows)
            // Rows follow one another on the strip with nothing between them.
            assertTrue((1 until strip.rows).all { abs(strip.rowStart[it] - (strip.rowStart[it - 1] + strip.rowLength[it - 1])) < 0.01f })
            // The first word, which wraps, starts on the first row and ends on a later one.
            assertEquals(0, strip.rowOf(strip.wordFrom[0]))
            assertTrue(strip.rowOf(strip.wordTo[0] - 0.5f) > 0)
            assertTrue(strip.wordTo[1] <= strip.total + 0.01f)
        }
        compose.waitForIdle()
    }

    private fun line(words: List<String>, rtl: Boolean = false) = LyricLine(0, 4000, words.joinToString(""),
        words.mapIndexed { i, text -> LyricWord(text, i * 1000L, (i + 1) * 1000L) }, true, rtl = rtl)
}
