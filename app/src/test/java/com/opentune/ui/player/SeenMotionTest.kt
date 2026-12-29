package com.opentune.ui.player

import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import com.opentune.ui.components.DRIFT_MS
import com.opentune.ui.components.driftFrame
import com.opentune.ui.components.rememberStepped
import com.opentune.ui.components.stepped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What creeps along with the song is drawn when it has moved far enough to see, not on every frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SeenMotionTest {
    @get:Rule val compose = createComposeRule()

    @Test fun stepsAreNeverFurtherOffThanHalfAStep() {
        for (i in 0..1_000) assertEquals(i / 1_000f, stepped(i / 1_000f, 300), 0.5f / 300 + 1e-6f)
        assertEquals(0f, stepped(0f, 300), 0f)
        assertEquals(1f, stepped(1f, 300), 0f)
        assertEquals("before the size is known", 0.12345f, stepped(0.12345f, 0), 0f)
    }

    @androidx.compose.runtime.Composable private fun Reader(read: () -> Unit) = read()

    @Test fun aLineIsDrawnAgainOnlyWhenItHasMoved() {
        val at = mutableFloatStateOf(0f)
        val steps = mutableIntStateOf(100)
        var drawn = 0
        var last = -1f
        compose.setContent {
            val shown = rememberStepped({ steps.intValue }) { at.floatValue }
            // Read while composing, which counts the same as reading while drawing and runs in a test.
            Reader { last = shown(); drawn++ }
        }
        compose.waitForIdle()
        val before = drawn
        // A second of a three-minute song, frame by frame.
        repeat(60) { compose.runOnIdle { at.floatValue += 1f / (180 * 60) }; compose.waitForIdle() }
        assertTrue("drawn ${drawn - before} times", drawn - before <= 1)
        compose.runOnIdle { at.floatValue = 0.5f }
        compose.waitForIdle()
        assertEquals(0.5f, last, 0f)
    }

    @Test fun aDriftStepsAtItsOwnPace() {
        compose.mainClock.autoAdvance = false
        var steps = 0
        compose.setContent {
            androidx.compose.runtime.LaunchedEffect(Unit) { while (true) { driftFrame(DRIFT_MS); steps++ } }
        }
        compose.mainClock.advanceTimeBy(2_000)
        assertTrue("$steps steps in 2 s", steps in 15..60)
    }

    @Test fun parkedLyricsStandBetweenTheirSteps() {
        val at = androidx.compose.runtime.mutableLongStateOf(0L)
        val parked = androidx.compose.runtime.mutableStateOf(true)
        val seen = mutableSetOf<Long>()
        compose.mainClock.autoAdvance = false
        compose.setContent {
            // Once a second while parked, as the player hands it over.
            val clock = rememberLyricsClock({ if (parked.value) at.longValue / 1_000 * 1_000 else at.longValue }, { true }, { 0L }, Unit, { parked.value })
            Reader { seen += clock() }
        }
        fun play(frames: Int) = repeat(frames) {
            compose.runOnIdle { at.longValue += 16 }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
        play(300) // 4.8 s
        assertEquals(setOf(0L, 1_000L, 2_000L, 3_000L, 4_000L), seen)
        compose.runOnIdle { parked.value = false }
        play(60)
        assertTrue("in sight they run again: ${seen.size}", seen.size > 40)
        assertEquals(at.longValue.toFloat(), seen.last().toFloat(), 60f)
    }

    @Test fun aWaveIsDrawnAgainOnceItHasMovedEnoughToSee() {
        // The clock at its slowest, a 120 Hz frame at a time, in a quiet passage: far less than a pixel.
        assertTrue(waveMoved(13f, 2.4f, 0.3f / 120, 0f, 0f) < 0.02f)
        // A hit that lifts the wave by a tenth of its height is seen at once.
        assertTrue(waveMoved(13f, 2.4f, 0f, 0.2f, 0.3f) > 1f)
        // Never an underestimate: no point of the wave moves further than it says.
        fun y(phase: Double, level: Float) = (0.5 + 0.5 * kotlin.math.sin(phase)) * 13 * (0.32 + 0.95 * level)
        for (i in 0..200) {
            val phase = i * 0.05
            val moved = kotlin.math.abs(y(phase, 0.4f) - y(phase - 2 * Math.PI / 2.4 * 0.05, 0.55f))
            assertTrue(moved <= waveMoved(13f, 2.4f, 0.05f, 0.4f, 0.55f) + 1e-4)
        }
    }

    @Test fun theLightOnTheBadgeRestsBetweenItsPasses() {
        compose.mainClock.autoAdvance = false
        val seen = mutableListOf<Float>()
        compose.setContent {
            val at = rememberRestingSweep()
            Reader { seen += at.value }
        }
        fun run(ms: Long): Int {
            val before = seen.size
            repeat((ms / 16).toInt()) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
            return seen.size - before
        }
        assertTrue("it crosses", run(3_000) > 100)
        assertEquals("gone past the end", 1.15f, seen.last(), 0f)
        assertEquals("nothing moves while it rests", 0, run(SWEEP_REST_MS - 1_000))
        assertTrue("and it comes again", run(2_500) > 50)
        assertTrue(seen.last() < 1.15f)
    }
}
