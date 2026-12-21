package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI

class OrbitTurnTest {
    @Test
    fun phaseReadsExactInEitherDirectionFromTheAnchor() {
        // Anchor ahead of the ear, as the output lead leaves it:
        // reading back to where the sound is heard is exact, and
        // so is reading forward past the anchor.
        OrbitTurn.publish(
            songUs = 20_000_000L,
            phase = PI,
            tiltPhase = PI / 3,
            periodSeconds = 10f,
            rate = 1.0,
        )
        val into = DoubleArray(2)
        OrbitTurn.phaseAt(20_000L, 10f, into)
        assertEquals(PI, into[0], 1e-9)
        assertEquals(PI / 3, into[1], 1e-9)
        // A quarter period behind the anchor: right ear to front.
        OrbitTurn.phaseAt(17_500L, 10f, into)
        assertEquals(PI / 2, into[0], 1e-9)
        OrbitTurn.phaseAt(22_500L, 10f, into)
        assertEquals(3 * PI / 2, into[0], 1e-9)
    }

    @Test
    fun rateCarriesPlaybackSpeed() {
        // At 1.5x the song position advances half again as fast as
        // the turn, so one period of turning spans 15 song-seconds.
        OrbitTurn.publish(
            songUs = 0L,
            phase = 0.0,
            tiltPhase = 0.0,
            periodSeconds = 10f,
            rate = 1.5,
        )
        val into = DoubleArray(2)
        OrbitTurn.phaseAt(15_000L, 10f, into)
        assertEquals(2 * PI, into[0], 1e-9)
        assertEquals(1.5, OrbitTurn.rate(), 1e-9)
    }

    @Test
    fun anotherPeriodFallsBackToTheSongsHead() {
        // The anchor was turning at a different period — a switch
        // the DSP hasn't processed yet. The picture turns from the
        // song's head rather than waiting dim.
        OrbitTurn.publish(
            songUs = 20_000_000L,
            phase = PI,
            tiltPhase = PI / 3,
            periodSeconds = 10f,
            rate = 1.0,
        )
        val into = DoubleArray(2)
        OrbitTurn.phaseAt(2_500L, 10f, into)
        assertEquals(PI / 2 + PI, into[0], 1e-9)
        OrbitTurn.phaseAt(1_250L, 5f, into)
        assertEquals(PI / 2, into[0], 1e-9)
    }
}
