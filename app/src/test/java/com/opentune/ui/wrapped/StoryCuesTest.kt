package com.opentune.ui.wrapped

import androidx.compose.animation.core.LinearEasing
import com.opentune.ui.components.Haptics.Cue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A story page's feels: each moment plays once, when the page's clock reaches it, however
 * often it's asked; a count ticks no faster than every 50ms and clicks as it lands; and a
 * held page plays nothing until it's let go, then picks up where it was.
 */
class StoryCuesTest {
    /** Runs [cues] on a clock framed every [frameMs] up to [endMs], holding where [held] says; what played, and when. */
    private fun run(endMs: Int, frameMs: Long = 16, held: (Long) -> Boolean = { false }, cues: StoryCues.() -> Unit): List<Pair<Float, Cue>> {
        val plan = StoryCues().apply(cues)
        val clock = StoryClock(endMs.toFloat())
        val played = mutableListOf<Pair<Float, Cue>>()
        var frame = 0L
        while (!clock.done && frame < 60_000) {
            val paused = held(frame)
            val t = clock.frame(frame, paused)
            plan.advance(t, paused)?.let { played += t to it }
            frame += frameMs
        }
        return played
    }

    @Test fun aMomentPlaysOnceWhenTheClockReachesIt() {
        val played = run(2_000) { at(900, Cue.THUD) }
        assertEquals(1, played.size)
        assertEquals(Cue.THUD, played.single().second)
        // On the first frame at or after 900ms, not before.
        assertTrue(played.single().first in 900f..916f)
    }

    @Test fun askingAgainAtTheSameMomentPlaysNothingMore() {
        val plan = StoryCues().apply { at(0, Cue.SOFT); at(500, Cue.CLICK) }
        assertEquals(Cue.SOFT, plan.advance(0f))
        // A recomposition asks again with the same time: nothing.
        assertNull(plan.advance(0f))
        assertNull(plan.advance(0f))
        assertEquals(Cue.CLICK, plan.advance(500f))
        assertNull(plan.advance(500f))
        assertNull(plan.advance(2_000f))
    }

    @Test fun twoMomentsInOneFramePlayAsTheHeavier() {
        val plan = StoryCues().apply { at(0, Cue.SOFT); at(0, Cue.RUMBLE); at(10, Cue.TICK) }
        assertEquals(Cue.RUMBLE, plan.advance(16f))
        assertNull(plan.advance(32f))
    }

    @Test fun aCountTicksNoFasterThanTheLimitAndClicksAsItLands() {
        // Forty notches in 400ms would be a tick every 10ms: far too many.
        val played = run(1_000, frameMs = 8) { count(0, 400, notches = 40, easing = LinearEasing) }
        val ticks = played.filter { it.second == Cue.TICK }.map { it.first }
        assertTrue("ticked ${ticks.size} times", ticks.size in 6..9)
        ticks.zipWithNext().forEach { (a, b) -> assertTrue("$a then $b", b - a >= StoryCues.MIN_GAP_MS) }
        // The landing is a click, at the end, even right after a tick.
        assertEquals(Cue.CLICK, played.last().second)
        assertTrue(played.last().first in 400f..408f)
        assertEquals(1, played.count { it.second == Cue.CLICK })
    }

    @Test fun anEasedCountTicksFastThenSlowsAsItSettles() {
        val ticks = run(3_000) { count(0, 2_200, notches = 24) }.filter { it.second == Cue.TICK }.map { it.first }
        val firstHalf = ticks.count { it < 1_100f }
        val secondHalf = ticks.count { it >= 1_100f }
        assertTrue("$firstHalf then $secondHalf", firstHalf > secondHalf)
    }

    @Test fun heavyFeelsAreNotHeldBackByTheLimit() {
        val plan = StoryCues().apply { at(0, Cue.TICK); at(20, Cue.THUD); at(30, Cue.TICK) }
        assertEquals(Cue.TICK, plan.advance(0f))
        assertEquals(Cue.THUD, plan.advance(20f))
        // A light one right after is still within the limit of the last light one.
        assertNull(plan.advance(30f))
    }

    @Test fun aHeldPagePlaysNothingAndPicksUpWhereItWas() {
        // Held from 200ms to 1,700ms of real time: the clock stands at about 200ms meanwhile.
        val played = run(2_000, held = { it in 200L until 1_700L }) { at(600, Cue.THUD); each(300, 100, 3) }
        assertEquals(listOf(Cue.TICK, Cue.TICK, Cue.TICK, Cue.THUD), played.map { it.second })
        // Each at its own place on the page's clock, which stood still through the hold
        // (192ms when it began, going on from there once let go): none while it was held.
        assertEquals(listOf(304f, 400f, 512f, 608f), played.map { it.first })
    }

    @Test fun nothingPlaysWhileHeld() {
        val frames = mutableListOf<Long>()
        val plan = StoryCues().apply { at(300, Cue.CLICK); each(320, 50, 4) }
        val clock = StoryClock(2_000f)
        var frame = 0L
        while (!clock.done) {
            val paused = frame in 250L until 1_250L
            plan.advance(clock.frame(frame, paused), paused)?.let { frames += frame }
            frame += 16
        }
        assertTrue(frames.isNotEmpty())
        frames.forEach { assertTrue("played at frame $it", it !in 250L until 1_250L) }
    }

    @Test fun aHeldClockStandsStill() {
        val clock = StoryClock(1_000f)
        clock.frame(0, false)
        assertEquals(100f, clock.frame(100, false), 0f)
        assertEquals(100f, clock.frame(500, true), 0f)
        assertEquals(100f, clock.frame(900, true), 0f)
        assertEquals(150f, clock.frame(950, false), 0f)
        assertEquals(1_000f, clock.frame(5_000, false), 0f)
        assertTrue(clock.done)
    }

    @Test fun aPausedAdvancePlaysNothingAndKeepsWhatsDue() {
        val plan = StoryCues().apply { at(100, Cue.CLICK) }
        assertNull(plan.advance(150f, paused = true))
        assertEquals(Cue.CLICK, plan.advance(150f))
    }
}
