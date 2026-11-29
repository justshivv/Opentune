package com.opentune.playback.mix

import com.opentune.playback.mix.SynthSong.Pattern
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What's read of the two songs and what the plan makes of it, on made-up songs with known answers. */
class AutomixReadingTest {
    private val song = SynthSong(200_000, bpm = 120.0, musicToMs = 192_000, seed = 21)

    @Test fun aReadingThatBrokeOffBeforeTheEndIsNoReading() {
        // The last 45 s asked for, but only 15 s of them were in the cache (a FLAC fetched half a
        // minute ahead): read anyway, the sound "ends" where the reading did, 37 s early.
        val (cut, _) = song.features(155_000, 170_000)
        val wrong = analyzeEnding(cut, song.durationMs)!!
        assertTrue("ends at ${wrong.endMs}", wrong.endMs < 171_000)
        assertFalse(readingCovers(ending = true, fromMs = 155_000, toMs = 200_000, gotToMs = 170_000, brokeOff = true))
        // Read to the end: used, and right.
        assertTrue(readingCovers(ending = true, fromMs = 155_000, toMs = 200_000, gotToMs = 199_200, brokeOff = true))
        assertEquals(192_000.0, song.ending()!!.endMs.toDouble(), 400.0)
        // A file that simply ends early (its stated length was long) is still read.
        assertTrue(readingCovers(ending = true, fromMs = 155_000, toMs = 200_000, gotToMs = 190_000, brokeOff = false))
        // An opening needs only its first seconds: Data saver's 10 s will do, 3 s won't.
        assertTrue(readingCovers(ending = false, fromMs = 0, toMs = 30_000, gotToMs = 10_000, brokeOff = true))
        assertFalse(readingCovers(ending = false, fromMs = 0, toMs = 30_000, gotToMs = 3_000, brokeOff = true))
    }

    @Test fun aQuietTailAfterTheMusicIsLeftOut() {
        // The band stops at 180 s; applause runs on to 186 s, far under the music.
        val live = SynthSong(190_000, bpm = 100.0, musicToMs = 180_000, applauseMs = 6_000, seed = 22)
        val e = live.ending()!!
        assertEquals(180_000.0, e.endMs.toDouble(), 400.0)
        assertNotNull(e.tailToMs)
        assertTrue("tail to ${e.tailToMs}", e.tailToMs!! in 184_000..186_500)
        // A fade-out passes through the same levels, slowly: it's the song, and blended across.
        val faded = SynthSong(240_000, bpm = 124.0, musicToMs = 236_000, fadeOutMs = 12_000, seed = 23).ending()!!
        assertNull(faded.tailToMs)
        assertTrue(faded.outroLengthMs > 2_500)
    }

    @Test fun aFadeIsBlendedFromWhereItBegins() {
        val faded = SynthSong(240_000, bpm = 124.0, firstBeatMs = 100.0, musicToMs = 236_000, fadeOutMs = 12_000, seed = 23)
        val e = faded.ending()!!
        // The fade begins at 224 s; it was found where it was already 6 dB down, near 226 s.
        assertEquals(224_000.0, e.outroMs.toDouble(), 1_200.0)
        val plan = automixPlan(faded.durationMs, e, SynthSong(200_000, bpm = 124.0, seed = 24).opening())
        // On the bar line at or before it.
        assertTrue("mix at ${plan.mixAtMs}", plan.mixAtMs in 222_000..224_100)
        assertTrue(plan.outFades)
    }

    @Test fun aSongAtHalfTheTempoIsInStepEveryOtherBeat() {
        val beat = Beat(857.1, 100.0, 3f, downbeatMs = 100.0, groupBeats = 4)
        val pulse = samePulse(beat, 428.6)
        assertEquals(428.55, pulse.periodMs, 0.1)
        assertEquals(4, pulse.groupBeats)
        assertEquals(beat, samePulse(beat, 850.0))
        // Planned: 140 into a half-time 140 read as 70 is kept in step, with no stretch.
        val plan = automixPlan(200_000, Ending(196_000, 196_000, Beat(428.6, 0.0, 3f)), Opening(500, false, beat))
        assertNotNull(plan.beatMs)
        assertEquals(1f, plan.outSpeed, 0.002f)
    }

    @Test fun theBeatIsFoundToWithinAFewMilliseconds() {
        // Bhangra-like hits off the beat, swing, a straight four: the beat, and where it falls.
        for (s in listOf(
            SynthSong(200_000, bpm = 96.0, firstBeatMs = 37.0, pattern = Pattern.BHANGRA, seed = 25),
            SynthSong(200_000, bpm = 118.0, firstBeatMs = 13.0, swing = 0.33, seed = 26),
            SynthSong(200_000, bpm = 128.0, firstBeatMs = 3.0, seed = 27),
        )) {
            val e = s.ending()!!
            val beat = e.beat!!
            assertEquals(s.bpm, beat.bpm, s.bpm * 0.002)
            val t = 180_000L
            val truth = s.grid(t - 1_000.0, t + 1_000.0).minBy { abs(it - t) }
            assertTrue("${s.bpm}: beat at ${beat.nearest(t)} for $truth", abs(beat.nearest(t) - truth) <= 6)
        }
    }

    @Test fun aQuietIntroReadFromItsFirstTenSecondsIsStillQuiet() {
        // Data saver fetches 10 s of the next song: 8 s of quiet intro and 2 s of its body.
        val s = SynthSong(200_000, bpm = 120.0, firstBeatMs = 8_400.0, musicFromMs = 400, introMs = 8_000, seed = 6)
        val o = s.features(0, 10_000).let { (f, c) -> analyzeOpening(f, c) }!!
        assertTrue(o.quietIntro)
        assertEquals(8_400.0, o.bodyAtMs!!.toDouble(), 600.0)
        // Its beat came from the intro alone, a little off, and drifting a bar's worth over the
        // intro: the two aren't kept in step by it, nor stretched.
        assertTrue(o.beatOfIntro)
        val plan = automixPlan(200_000, Ending(192_150, 192_150, Beat(500.0, 0.0, 3f)), o)
        assertNull(plan.beatMs)
        assertEquals(1f, plan.outSpeed, 0f)
        // All 30 s read, the beat is the drums'.
        assertFalse(s.opening()!!.beatOfIntro)
    }

    @Test fun theBlendFillsWhatAFadeLeaves() {
        // An equal-power blend over a song fading on its own dipped by the fade: the incoming song is
        // brought up by what the fade takes away, so the two together stay at a song's level.
        val fading = LevelCurve(100_000, 100, FloatArray(101) { k -> Math.pow(10.0, -2.0 * k / 100).toFloat() })
        val plan = MixPlan(mixAtMs = 100_000, outEndMs = 110_000, inFromMs = 0, blendMs = 10_000, outFades = true, outLevels = fading)
        for (i in 0..20) {
            val q = i / 20f
            val (go, gi) = mixGains(plan, q, 100_000 + (q * 10_000).toLong(), (q * 10_000).toLong())
            val heard = (go * fading.at(100_000 + (q * 10_000).toLong())).let { it * it } + gi * gi
            // Within a decibel and a half: what's that near full isn't filled (see outgoingLevel).
            assertTrue("at $q: $heard", heard >= 0.69f && heard <= 1.03f)
        }
        // Nothing quiet on either side: the equal-power blend as it was.
        val plain = plan.copy(outLevels = null, outFades = false)
        assertEquals(blendGains(0.3f), mixGains(plain, 0.3f, 103_000, 3_000))
    }

    @Test fun theGuardNeverLetsBothGoQuiet() {
        // The outgoing song silent early, for longer than any break in it: the incoming one all the way up.
        assertEquals(1f, guardGains(0.9f, 0.2f, 0.2f, outSilentMs = GUARD_FULL_MS, inSilentMs = 0, outEnded = false).second, 0f)
        // A break in it (a stop on the beat, a breath): left as planned.
        assertEquals(0.2f, guardGains(0.9f, 0.2f, 0.2f, outSilentMs = GUARD_SILENT_MS, inSilentMs = 0, outEnded = false).second, 0f)
        // Over the time between, a step up, not a jump.
        val half = guardGains(0.9f, 0.2f, 0.2f, outSilentMs = (GUARD_SILENT_MS + GUARD_FULL_MS) / 2, inSilentMs = 0, outEnded = false).second
        assertTrue("$half", half in 0.5f..0.7f)
        // Ended: at once.
        assertEquals(1f, guardGains(0.9f, 0.2f, 0.2f, outSilentMs = 0, inSilentMs = 0, outEnded = true).second, 0f)
        // At the end its reading found, a moment's silence is its end.
        assertEquals(1f, guardGains(0.9f, 0.2f, 0.2f, outSilentMs = 400, inSilentMs = 0, outEnded = false, nearEnd = true).second, 0f)
        // The incoming one silent (a silent start not read): the outgoing one kept up, until late.
        assertEquals(1f, guardGains(0.6f, 0.7f, 0.5f, outSilentMs = 0, inSilentMs = GUARD_FULL_MS, outEnded = false).first, 0f)
        assertEquals(0.1f, guardGains(0.1f, 0.9f, 0.98f, outSilentMs = 0, inSilentMs = GUARD_FULL_MS, outEnded = false).first, 0f)
        // Both sounding: as planned.
        assertEquals(0.6f to 0.7f, guardGains(0.6f, 0.7f, 0.5f, 0, 0, false))
    }

    @Test fun eachBandIsSetDownFromTheVolumeNeverUp() {
        val plan = MixPlan(mixAtMs = 0, outEndMs = 8_000, inFromMs = 0, blendMs = 8_000, bassSwap = true, swapAt = 0.5f, swapWidth = 0.05f)
        for (i in 0..40) {
            val q = i / 40f
            val t = blendTargets(plan, q, (q * 8_000).toLong(), (q * 8_000).toLong())
            for ((b, r) in listOf(t.outBands, t.inBands)) assertTrue(b in 0f..1f && r in 0f..1f)
            assertEquals(maxOf(t.outBass, t.outRest), t.outVolume, 0f)
            // Before the swap the bass is the outgoing song's alone, after it the incoming one's.
            if (q < 0.47f) { assertEquals(0f, t.inBass, 1e-6f); assertTrue(t.outBass > 0.99f) }
            if (q > 0.53f) { assertEquals(0f, t.outBass, 1e-6f); assertTrue(t.inBass > 0.99f) }
        }
    }

    @Test fun theLogSaysWhatWasPlannedAndWhy() {
        val a = SynthSong(200_000, bpm = 120.0, musicToMs = 192_000, seed = 1)
        val b = SynthSong(200_000, bpm = 122.0, firstBeatMs = 2_600.0, musicFromMs = 2_500, seed = 2)
        val e = a.ending()!!
        val o = b.opening()!!
        val line = MixLog.plan("aaa", "bbb", e, o, automixPlan(a.durationMs, e, o))
        assertTrue(line, line.startsWith("Automix aaa → bbb: out 120.0 BPM (sure "))
        for (part in listOf("bars of 4", "ends 3:12.", "in 122.0 BPM", "sound from 0:02.", "| mix 3:08.000 → 3:12.", "on its bar, bar on bar", "stretch -1.6%", "bass swap at"))
            assertTrue("$part in $line", part in line)
        val blind = MixLog.plan("aaa", "bbb", null, null, automixPlan(200_000, null, null))
        assertTrue(blind, "out not read | in not read" in blind && "notes: ending not read; opening not read" in blind)
        assertEquals("3:07.994", MixLog.time(187_994))
        val start = MixLog.start("aaa", "bbb", automixPlan(a.durationMs, e, o), 188_000, 188_012, 41.3, 62, MixLog.Step(37, 4, true), false, false)
        assertTrue(start, "41.3 s buffered; heard after 62 ms; 37 ms behind the beat, moved to 4 ms" in start)
    }
}
