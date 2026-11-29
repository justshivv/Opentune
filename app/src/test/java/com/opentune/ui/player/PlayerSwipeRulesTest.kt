package com.opentune.ui.player

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.HistoricalChange
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The finger's speed as a phone hands the samples over (one move a frame, the panel's samples
 * since the last as its history), and the lines a swipe down has to cross to close the player.
 */
class PlayerSwipeRulesTest {
    private val density = 3f
    private val dismissPx = 140f * density

    /**
     * Feeds a finger moving along [y] (px at ms) for [ms], sampled at [touchHz] and handed over
     * once a frame at [frameHz], with or without the history, then lifted [liftAfterMs] after
     * the last sample.
     */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun read(ms: Int, touchHz: Int = 240, frameHz: Int = 120, history: Boolean = true, liftAfterMs: Long = 1L, y: (Double) -> Double): Float {
        val speed = FingerSpeed()
        val id = PointerId(1)
        val t0 = 10_000L
        fun change(t: Long, at: Float, pressed: Boolean, prevT: Long, prevAt: Float, hist: List<HistoricalChange>) =
            PointerInputChange(id, t, Offset(0f, at), pressed, prevT, Offset(0f, prevAt), true, false, PointerType.Touch)
                .let { if (hist.isEmpty()) it else it.copy(historical = hist) }
        speed.down(change(t0, 0f, true, t0, 0f, emptyList()))
        val step = 1_000.0 / touchHz
        val frame = 1_000.0 / frameHz
        val samples = generateSequence(step) { it + step }.takeWhile { it <= ms + 0.01 }.map { it to y(it) }.toList()
        var prevT = t0
        var prevAt = 0f
        var sent = 0
        var f = frame
        while (sent < samples.size) {
            val batch = samples.drop(sent).takeWhile { it.first <= f + 0.01 }
            f += frame
            if (batch.isEmpty()) continue
            val last = batch.last()
            val hist = if (history) batch.dropLast(1).map { HistoricalChange(t0 + it.first.toLong(), Offset(0f, it.second.toFloat())) } else emptyList()
            val t = t0 + last.first.toLong()
            speed.add(change(t, last.second.toFloat(), true, prevT, prevAt, hist))
            prevT = t
            prevAt = last.second.toFloat()
            sent += batch.size
        }
        speed.add(change(prevT + liftAfterMs, prevAt, false, prevT, prevAt, emptyList()))
        return speed.velocity()
    }

    @Test fun aSteadyFlickReadsItsSpeed() {
        // 80 dp in 100 ms: 2,400 px a second.
        val v = read(100) { t -> 240.0 * t / 100.0 }
        assertEquals(2_400f, v, 120f)
    }

    @Test fun withoutTheHistoryItStillReadsASteadyFlick() {
        val v = read(100, history = false) { t -> 240.0 * t / 100.0 }
        assertEquals(2_400f, v, 120f)
    }

    @Test fun aFlickThatSpeedsUpReadsHowFastItWasGoingAsItLetGo() {
        // 70 dp in 90 ms from rest, speeding up all the way: twice its average as it lets go.
        val v = read(90) { t -> 210.0 * (t / 90.0) * (t / 90.0) }
        val asItLetGo = 2 * 210f / 0.09f
        assertTrue("read $v px/s, letting go at $asItLetGo", v > asItLetGo * 0.85f && v < asItLetGo * 1.15f)
    }

    @Test fun aSixtyHertzPhoneReadsTheSame() {
        val v = read(100, touchHz = 120, frameHz = 60) { t -> 240.0 * t / 100.0 }
        assertEquals(2_400f, v, 150f)
    }

    @Test fun heldStillBeforeLiftingReadsNoSpeed() {
        val v = read(100, liftAfterMs = 60L) { t -> 240.0 * t / 100.0 }
        assertEquals(0f, v, 0.01f)
    }

    @Test fun theLinesForClosing() {
        val dp = { x: Float -> x * density }
        // Past the line, however slowly.
        assertEquals(CloseRule.DISTANCE, closeRule(dp(141f), 0f, dismissPx, density))
        // Fast, however short (as before).
        assertEquals(CloseRule.SPEED, closeRule(dp(10f), 2_100f, dismissPx, density))
        // A short quick flick: 60 dp, letting go at 500 dp a second.
        assertEquals(CloseRule.FLICK, closeRule(dp(60f), dp(500f), dismissPx, density))
        // An easing-off swipe: 80 dp, letting go at 320 dp a second.
        assertEquals(CloseRule.FLICK, closeRule(dp(80f), dp(320f), dismissPx, density))
        // Easing off below a flick's speed: settles, wherever short of the line.
        assertEquals(CloseRule.NONE, closeRule(dp(120f), dp(250f), dismissPx, density))
        // A tiny flick, past the slop by a few dp, letting go at 420 dp a second.
        assertEquals(CloseRule.FLICK, closeRule(dp(8f), dp(420f), dismissPx, density))
        // A slide of a tap: settles.
        assertEquals(CloseRule.NONE, closeRule(dp(3f), dp(330f), dismissPx, density))
        // Held still, or moving up, as it let go: settles.
        assertEquals(CloseRule.NONE, closeRule(dp(130f), 0f, dismissPx, density))
        assertEquals(CloseRule.NONE, closeRule(dp(130f), dp(-600f), dismissPx, density))
    }

    /** The cover page kept built under the lyrics is taken off the map, so the lyrics are named. */
    @Test fun theLogNamesTheSmallestPartThereOfThoseInSight() {
        val regions = SwipeRegions()
        regions.set("lyrics", androidx.compose.ui.geometry.Rect(0f, 300f, 1_000f, 2_000f))
        regions.set("cover", androidx.compose.ui.geometry.Rect(0f, 300f, 1_000f, 1_500f))
        assertEquals("cover", regions.at(Offset(500f, 800f)))
        regions.remove("cover")
        assertEquals("lyrics", regions.at(Offset(500f, 800f)))
        assertEquals("background", regions.at(Offset(500f, 100f)))
    }

    /** Lyrics with nothing of their own to scroll (loading, none found) leave a swipe down to the player. */
    @Test fun lyricsLeaveASwipeDownToThePlayerUnlessTheySayOtherwise() {
        val reach = LyricsReach()
        assertTrue(reach.swipeDownIsPlayers())
        assertTrue(reach.atTop())
        reach.swipeDownIsPlayers = { false }
        reach.atTop = { false }
        reach.reset()
        assertTrue(reach.swipeDownIsPlayers())
        assertTrue(reach.atTop())
    }

    @Test fun theLogLineSaysWhereFromHowFarHowFastAndWhatCameOfIt() {
        val line = swipeLogLine(
            "seek bar", "cover", early = true, distancePx = 171f, ms = 96,
            end = SwipeEnd(velocity = 1_830.4f, finger = 2_212.6f, ms = 96, early = true, cancelled = false),
            rule = CloseRule.SPEED, result = "closed", density = density,
        )
        assertEquals(
            "swipe down from seek bar on cover, taken first: 57 dp in 96 ms, card 1830 px/s, finger 2213 px/s (738 dp/s) -> closed (speed)",
            line,
        )
        assertEquals(
            "swipe down from cover on lyrics taken by the cover: 120 dp down, 30 dp sideways -> not closed",
            takenLogLine("cover", "lyrics", Offset(-90f, 360f), density),
        )
    }
}
