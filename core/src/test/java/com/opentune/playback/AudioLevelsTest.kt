package com.opentune.playback

import kotlin.math.PI
import kotlin.math.sin
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AudioLevelsTest {
    private val rate = 44_100

    @Before fun on() { AudioLevels.flush(); AudioLevels.listening = true }
    @After fun off() { AudioLevels.listening = false; AudioLevels.flush() }

    /** [seconds] of a stereo tone at [hz], [amplitude] loud, starting at [atMs] in the song. */
    private fun tone(atMs: Long, hz: Double, amplitude: Float, seconds: Double) {
        val frames = (rate * seconds).toInt()
        AudioLevels.measure(atMs * 1_000L, frames, 2, rate) { i -> amplitude * sin(2 * PI * hz * (i / 2) / rate).toFloat() }
    }

    @Test fun soundIsReadAtItsOwnPosition() {
        tone(0L, 60.0, 0.8f, 1.0)
        val heard = AudioLevels.at(500L)
        assertNotNull(heard)
        assertTrue("level ${heard!!.level}", heard.level > 0.4f)
        // Before the song starts, and long past the measured second: nothing.
        assertNull(AudioLevels.at(-1_000L))
        assertNull(AudioLevels.at(5_000L))
    }

    @Test fun smoothReadsGlideBetweenSlices() {
        tone(0L, 60.0, 0.1f, 1.0)
        tone(1_000L, 60.0, 0.9f, 1.0)
        val quiet = AudioLevels.atSmooth(500L)!!
        val seam = AudioLevels.atSmooth(1_000L)!!
        val loud = AudioLevels.atSmooth(1_500L)!!
        assertTrue("seam ${seam.level} between ${quiet.level} and ${loud.level}", seam.level > quiet.level && seam.level < loud.level)
        // The loud section's attack is a hit and dances; the same loudness
        // held steady settles — the dance answers hits, not loudness.
        // The dance rises over a few slices rather than in one (no lunge), so the attack is
        // its peak over the hit's first 100 ms.
        val attack = peak(1_000L) { it.dance }
        assertTrue("attack dance $attack", attack > 0.3f)
        assertTrue("settled dance ${loud.dance}", loud.dance < attack)
    }

    /** The highest [of] reads over the first 100 ms from [startMs], 10 ms apart. */
    private fun peak(startMs: Long, of: (AudioLevels.Level) -> Float): Float =
        (10L..100L step 10L).maxOf { of(AudioLevels.at(startMs + it)!!) }

    @Test fun highNotesCarryLittleBass() {
        tone(0L, 4_000.0, 0.8f, 1.0)
        val heard = AudioLevels.at(500L)!!
        assertTrue("level ${heard.level}", heard.level > 0.4f)
        assertTrue("bass ${heard.bass}", heard.bass < 0.1f)
    }

    @Test fun nothingIsMeasuredUnlessSomethingListens() {
        AudioLevels.listening = false
        tone(0L, 60.0, 0.8f, 1.0)
        assertNull(AudioLevels.at(500L))
    }

    @Test fun nothingIsMeasuredWhileTheAppIsOffScreen() {
        // The player's effects keep their hold while the app is in the background (the screen
        // stays composed); the audio thread must still skip the work then.
        AudioLevels.hold()
        AppOnScreen.shown.value = false
        try {
            assertTrue(AudioLevels.listening)
            assertTrue(!AudioLevels.measuring)
            tone(0L, 60.0, 0.8f, 1.0)
            assertNull(AudioLevels.at(500L))
            // Back on screen: measured again from the next sound.
            AppOnScreen.shown.value = true
            tone(1_000L, 60.0, 0.8f, 1.0)
            assertNotNull(AudioLevels.at(1_500L))
        } finally {
            AppOnScreen.shown.value = true
            AudioLevels.release()
        }
    }

    @Test fun aReadOnTheSystemClockFindsNothing() {
        // Levels are kept on the song's own clock: a read at System.nanoTime() (what the
        // ambient lights did) is hours past any song, so it never found a level.
        tone(0L, 60.0, 0.8f, 1.0)
        assertNotNull(AudioLevels.at(500L))
        assertNull(AudioLevels.at(System.nanoTime()))
    }

    @Test fun aSeekForgetsWhatWasQueued() {
        tone(0L, 60.0, 0.8f, 1.0)
        AudioLevels.flush()
        assertNull(AudioLevels.at(500L))
    }

    @Test fun aSnareHitsAsSurelyAsAKick() {
        // A quiet verse first, so each band's recent level settles low.
        tone(0L, 200.0, 0.05f, 1.0)
        // A snare-like burst: energy in the middle band, none in the bass.
        tone(1_000L, 1_200.0, 0.85f, 0.1)
        val snare = AudioLevels.at(1_010L)!!
        assertTrue("hit ${snare.hit}", snare.hit > 0.35f)
        // And a kick burst after quiet hits through the bass band.
        tone(2_000L, 200.0, 0.05f, 1.0)
        tone(3_000L, 55.0, 0.9f, 0.1)
        val kick = AudioLevels.at(3_010L)!!
        assertTrue("hit ${kick.hit}", kick.hit > 0.35f)
        val low = peak(3_000L) { it.low }
        assertTrue("kick low $low", low > 0.35f)
    }

    @Test fun steadyLoudnessIsNotAHit() {
        tone(0L, 200.0, 0.7f, 2.0)
        val later = AudioLevels.at(1_800L)!!
        assertTrue("hit ${later.hit}", later.hit < 0.2f)
    }

    @Test fun aQuietClapStillDancesOverALoudPad() {
        // A loud sustained pad, and twice a soft clap over it — a thirtieth
        // of the pad's power, in a band the pad never touches. The old
        // analysis heard only the pad; the clap must move the mids anyway.
        val frames = rate * 2
        AudioLevels.measure(0L, frames, 2, rate) { i ->
            val t = (i / 2).toDouble() / rate
            var s = 0.35 * sin(2 * PI * 200.0 * t) + 0.35 * sin(2 * PI * 400.0 * t)
            for (hitAt in doubleArrayOf(1.0, 1.5)) {
                val dt = t - hitAt
                if (dt >= 0.0 && dt < 0.03) s += 0.15 * sin(2 * PI * 2_000.0 * t) * kotlin.math.exp(-dt / 0.008)
            }
            s.toFloat()
        }
        val before = AudioLevels.at(900L)!!
        val clap = AudioLevels.at(1_010L)!!
        assertTrue("mid ${before.mid} -> ${clap.mid}", clap.mid > before.mid + 0.15f)
    }

    @Test fun aQuietKickStillDancesUnderLoudHats() {
        // The mirror image: a soft kick under a loud pad and hats must
        // still move the lows, in proportion to its own strength.
        val frames = rate * 2
        AudioLevels.measure(0L, frames, 2, rate) { i ->
            val t = (i / 2).toDouble() / rate
            var s = 0.4 * sin(2 * PI * 300.0 * t) + 0.25 * sin(2 * PI * 6_000.0 * t)
            for (hitAt in doubleArrayOf(1.0, 1.5)) {
                val dt = t - hitAt
                if (dt >= 0.0 && dt < 0.09) s += 0.2 * sin(2 * PI * 55.0 * t) * kotlin.math.exp(-dt / 0.03)
            }
            s.toFloat()
        }
        val before = AudioLevels.at(900L)!!
        val kick = AudioLevels.at(1_010L)!!
        assertTrue("low ${before.low} -> ${kick.low}", kick.low > before.low + 0.15f)
    }

    @Test fun anotherSongMeasuredElsewherePoisonsNothing() {
        tone(0L, 60.0, 0.8f, 1.0)
        val alone = AudioLevels.at(500L)!!
        // A second song decoded far ahead, at its own positions (a preload
        // racing through a download): the first song's reads are untouched.
        tone(60_000L, 4_000.0, 0.8f, 1.0)
        val heard = AudioLevels.at(500L)!!
        assertEquals(alone, heard)
        assertTrue("level ${heard.level}", heard.level > 0.4f)
    }
}
