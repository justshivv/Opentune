package com.opentune.ui.player

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The lyric playhead as the frame loop drives it: it advances on every frame between
 * the player's reports (however seldom they come), takes a report that disagrees
 * without a jump, snaps to a seek, and sits exactly on the player when paused.
 */
class LyricClockDriverTest {
    private val frameMs = 1000.0 / 60

    /** A player reporting every [everyMs] (0: every frame), at [speed]x from [startMs]. */
    private class Player(val startMs: Long, val everyMs: Double, val speed: Double = 1.0) {
        var lastReportAt = 0.0
        var reading = startMs
        fun truth(nowMs: Double) = startMs + (nowMs * speed).toLong()
        fun read(nowMs: Double): Long {
            if (everyMs <= 0.0 || nowMs - lastReportAt >= everyMs) { reading = truth(nowMs); lastReportAt = nowMs }
            return reading
        }
    }

    /** Frames from [fromMs] to [toMs]; returns when the last one was. */
    private fun run(driver: LyricClockDriver, player: Player, fromMs: Double, toMs: Double, seek: Long = 0, each: (Double, Long) -> Unit = { _, _ -> }): Double {
        var now = fromMs
        var last = now
        while (now <= toMs) {
            driver.frame(now, player.read(now), true, seek)
            each(now, driver.shownMs)
            last = now
            now += frameMs
        }
        return last
    }

    @Test fun aPlayerThatReportsFourTimesASecondStillMovesTheWordsEveryFrame() {
        val player = Player(30_000, everyMs = 250.0)
        val driver = LyricClockDriver(30_000)
        var last = -1L
        var steps = 0
        var still = 0
        run(driver, player, 0.0, 6_000.0) { now, shown ->
            if (now > 1_500) {
                val step = shown - last
                steps++
                if (step <= 0) still++
                assertTrue("step $step at $now", step in 0..30)
                assertTrue("off by ${shown - player.truth(now)} at $now", abs(shown - player.truth(now)) < 60)
            }
            last = shown
        }
        // Not one frame held still waiting for the next report.
        assertEquals(0, still)
        assertTrue(steps > 250)
    }

    @Test fun aReportThatDisagreesIsAbsorbedWithoutAJump() {
        val player = Player(10_000, everyMs = 0.0)
        val driver = LyricClockDriver(10_000)
        val end = run(driver, player, 0.0, 2_000.0)
        // The session's next report puts the song 150 ms further on than the words are.
        val ahead = Player(10_150, everyMs = 0.0)
        var last = driver.shownMs
        var worst = 0L
        run(driver, ahead, end + frameMs, 4_000.0) { _, shown ->
            worst = maxOf(worst, shown - last)
            assertTrue(shown >= last)
            last = shown
        }
        // Never more than a quarter faster than the music for a frame (17 ms frames: 21 ms at most, plus rounding).
        assertTrue("largest step $worst", worst <= 23)
        assertTrue("caught up: ${ahead.truth(4_000.0) - last}", abs(ahead.truth(4_000.0) - last) < 25)
    }

    @Test fun aSeekIsTakenAtOnce() {
        val player = Player(20_000, everyMs = 0.0)
        val driver = LyricClockDriver(20_000)
        run(driver, player, 0.0, 1_000.0)
        val after = Player(80_000, everyMs = 0.0)
        driver.frame(1_000.0 + frameMs, after.read(1_000.0 + frameMs), true, 1)
        driver.frame(1_000.0 + 2 * frameMs, after.read(1_000.0 + 2 * frameMs), true, 1)
        assertTrue(abs(driver.shownMs - after.truth(1_000.0 + 2 * frameMs)) < 40)
    }

    @Test fun pausedTheWordsSitOnThePlayer() {
        val player = Player(5_000, everyMs = 0.0)
        val driver = LyricClockDriver(5_000)
        run(driver, player, 0.0, 1_000.0)
        val stopped = player.truth(1_000.0)
        // A few frames for the stillness to show, then it's a pause.
        var moving = true
        var now = 1_000.0
        repeat(20) { now += frameMs; moving = driver.frame(now, stopped, false, 0) }
        assertFalse(moving)
        assertEquals(stopped, driver.shownMs)
    }

    @Test fun aPlayerAtOneAndAHalfIsFollowedAtItsSpeed() {
        val player = Player(0, everyMs = 250.0, speed = 1.5)
        val driver = LyricClockDriver(0)
        var last = 0L
        run(driver, player, 0.0, 8_000.0) { now, shown ->
            if (now > 3_000) assertTrue("off by ${shown - player.truth(now)}", abs(shown - player.truth(now)) < 80)
            last = shown
        }
        assertTrue(last > 11_500)
    }
}
