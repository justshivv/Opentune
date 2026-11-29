package com.opentune.ui.player

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The list's follow spring and the rows' trailing wave, frame by frame. */
class LyricFollowMotionTest {
    private val dt = 1f / 60

    @Test fun theFollowSpringSetsOffSoftlyAndLandsWithoutOvershoot() {
        val out = FloatArray(2)
        var error = 240f
        var velocity = 0f
        var t = 0f
        var firstStep = 0f
        var biggest = 0f
        while (t < 1f) {
            followSpring(error, velocity, dt, 13f, out)
            val step = error - out[0]
            if (t == 0f) firstStep = step
            biggest = maxOf(biggest, step)
            assertTrue("overshot at $t", out[0] >= -1e-3f)
            assertTrue("went back at $t", step >= -1e-3f)
            error = out[0]; velocity = out[1]; t += dt
        }
        assertTrue("soft start: $firstStep of $biggest", firstStep < biggest * 0.35f)
        assertTrue(error < 0.5f)
    }

    @Test fun aNewTargetMidMoveKeepsTheSpeedItHad() {
        val out = FloatArray(2)
        var error = 200f
        var velocity = 0f
        repeat(8) { followSpring(error, velocity, dt, 13f, out); error = out[0]; velocity = out[1] }
        followSpring(error, velocity, dt, 13f, out)
        val stepBefore = error - out[0]
        error = out[0]; velocity = out[1]
        // The next line arrives: the target is now 180 px further down.
        followSpring(error + 180f, velocity, dt, 13f, out)
        val stepAfter = error + 180f - out[0]
        // The list doesn't stop and start again: the next frame moves at least as far.
        assertTrue("before $stepBefore after $stepAfter", stepAfter >= stepBefore * 0.95f)
    }

    @Test fun rowsTrailTheListByTheirDelayAndCatchUp() {
        val trail = ScrollTrail()
        var now = 0L
        val frame = 16_666_667L
        // The list moves 10 px a frame for 20 frames.
        repeat(20) { now += frame; trail.record(now, 10f) }
        // A row 2 frames late is 20 px behind; a row with no delay isn't.
        assertEquals(0f, trail.lag(0f), 0.01f)
        assertEquals(20f, trail.lag(33.333f), 0.2f)
        assertEquals(10f, trail.lag(16.667f), 0.2f)
        assertTrue(!trail.settled())
        // Then it stops: the rows catch up, and the trail settles.
        repeat(12) { now += frame; trail.tick(now) }
        assertEquals(0f, trail.lag(100f), 0.01f)
        assertTrue(trail.settled())
    }
}
