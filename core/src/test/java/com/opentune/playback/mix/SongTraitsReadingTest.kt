package com.opentune.playback.mix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SongTraitsReadingTest {
    @Test fun aDrivingSongReadsAsMoreEnergeticThanAQuietOne() {
        val dance = SynthSong(durationMs = 60_000, bpm = 128.0)
        val (f, chroma) = dance.features(10_000, 40_000)
        val busy = traitsOf(f, estimateKey(chroma))
        assertNotNull(busy)
        assertEquals(128.0, busy!!.bpm!!.toDouble(), 3.0)

        // A slow half-time song, softer.
        val slow = SynthSong(durationMs = 60_000, bpm = 75.0, pattern = SynthSong.Pattern.HALF_TIME, level = 0.4)
        val (g, gChroma) = slow.features(10_000, 40_000)
        val calm = traitsOf(g, estimateKey(gChroma))
        assertNotNull(calm)
        assertTrue("busy ${busy.energy} vs calm ${calm!!.energy}", busy.energy > calm.energy + 0.15f)
        assertEquals(75.0, calm.bpm!!.toDouble(), 3.0)

        // Only the pad and hats, far down: busy, but not energetic.
        val hush = SynthSong(durationMs = 60_000, bpm = 70.0, introMs = 60_000, introLevel = 0.1, level = 0.3)
        val (h, hChroma) = hush.features(10_000, 40_000)
        val quiet = traitsOf(h, estimateKey(hChroma))
        assertNotNull(quiet)
        assertTrue("busy ${busy.energy} vs quiet ${quiet!!.energy}", busy.energy > quiet.energy + 0.15f)
    }

    @Test fun tooLittleSaysNothing() {
        val (f, _) = SynthSong(durationMs = 60_000, bpm = 120.0).features(10_000, 13_000)
        assertNull(traitsOf(f, null))
    }

    @Test fun hitsASecondCountClearPeaksOnly() {
        // A hit every 250 ms over 10 s of 10 ms hops: four a second.
        val onset = FloatArray(1_000) { if (it % 25 == 0) 1f else 0.01f }
        assertEquals(4.0, onsetsPerSecond(onset, 10.0), 0.2)
        assertEquals(0.0, onsetsPerSecond(FloatArray(1_000) { 0.5f }, 10.0), 0.0)
    }
}
