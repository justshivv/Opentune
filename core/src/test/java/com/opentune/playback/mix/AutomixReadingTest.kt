package com.opentune.playback.mix

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What's read of a song, on made-up songs with known answers. */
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
}
