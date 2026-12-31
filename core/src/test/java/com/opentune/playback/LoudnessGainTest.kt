package com.opentune.playback

import com.opentune.data.settings.VolumeLevel
import org.junit.Assert.assertEquals
import org.junit.Test

class LoudnessGainTest {
    @Test fun normalBringsSongsToTheReference() {
        // A loud modern master, 7 dB over YouTube's reference, comes down 7 dB.
        assertEquals(-7.0, loudnessGainDb(7.0, VolumeLevel.NORMAL, speakerHold = false), 1e-9)
        // A quiet one is lifted, but only by 3 dB.
        assertEquals(3.0, loudnessGainDb(-6.0, VolumeLevel.NORMAL, speakerHold = false), 1e-9)
    }

    @Test fun loudSitsFiveDecibelsHigher() {
        assertEquals(-2.0, loudnessGainDb(7.0, VolumeLevel.LOUD, speakerHold = false), 1e-9)
        assertEquals(5.0, loudnessGainDb(0.0, VolumeLevel.LOUD, speakerHold = false), 1e-9)
        // Lifts stop at 9 dB however quiet the master.
        assertEquals(9.0, loudnessGainDb(-12.0, VolumeLevel.LOUD, speakerHold = false), 1e-9)
    }

    @Test fun quietSitsFiveDecibelsLower() {
        assertEquals(-12.0, loudnessGainDb(7.0, VolumeLevel.QUIET, speakerHold = false), 1e-9)
    }

    @Test fun theSpeakerOnlyEverLifts() {
        assertEquals(0.0, loudnessGainDb(7.0, VolumeLevel.LOUD, speakerHold = true), 1e-9)
        assertEquals(7.0, loudnessGainDb(-2.0, VolumeLevel.LOUD, speakerHold = true), 1e-9)
    }

    @Test fun aMeasuredPeakDecidesHowFarNormalLifts() {
        // -20 LUFS (6 dB under the reference) with peaks at -5 dBTP: lifted 4 dB, to the -1 dBTP ceiling.
        assertEquals(4.0, loudnessGainDb(-6.0, VolumeLevel.NORMAL, speakerHold = false, truePeakDb = -5.0), 1e-9)
        // With room to spare it reaches the reference, past the 3 dB an unmeasured song gets.
        assertEquals(5.0, loudnessGainDb(-5.0, VolumeLevel.NORMAL, speakerHold = false, truePeakDb = -9.0), 1e-9)
    }

    @Test fun aPeakAtTheCeilingIsNeverLiftedNorCutForIt() {
        assertEquals(0.0, loudnessGainDb(-6.0, VolumeLevel.NORMAL, speakerHold = false, truePeakDb = 0.5), 1e-9)
        // Bringing a loud master down doesn't depend on its peaks.
        assertEquals(-7.0, loudnessGainDb(7.0, VolumeLevel.NORMAL, speakerHold = false, truePeakDb = 0.5), 1e-9)
    }

    @Test fun quietUsesThePeakToo() {
        assertEquals(2.0, loudnessGainDb(-7.0, VolumeLevel.QUIET, speakerHold = false, truePeakDb = -3.0), 1e-9)
    }

    @Test fun loudKeepsItsOwnCapAndLimiter() {
        assertEquals(9.0, loudnessGainDb(-12.0, VolumeLevel.LOUD, speakerHold = false, truePeakDb = -2.0), 1e-9)
    }

    @Test fun theSpeakerRuleHoldsWithAPeak() {
        assertEquals(0.0, loudnessGainDb(7.0, VolumeLevel.NORMAL, speakerHold = true, truePeakDb = -9.0), 1e-9)
        assertEquals(4.0, loudnessGainDb(-6.0, VolumeLevel.NORMAL, speakerHold = true, truePeakDb = -5.0), 1e-9)
    }
}
