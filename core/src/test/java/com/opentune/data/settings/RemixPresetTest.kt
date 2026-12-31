package com.opentune.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The player names a remix only when something of it can be heard. */
class RemixPresetTest {
    @Test fun aReverbThatIsOffIsNoRemixHoweverItsSlidersWereLeft() {
        val left = SoundSettings(reverbAmount = 0.6f, reverbPreDelayMs = 45f)
        assertTrue(left.isDefault)
        assertEquals(RemixPreset.NORMAL, RemixPreset.matching(left))
        assertEquals(RemixPreset.NIGHTCORE, RemixPreset.matching(left.copy(speed = 1.25f, pitch = 1.25f)))
    }

    @Test fun whatIsHeardIsStillNamed() {
        val hall = SoundSettings(reverb = ReverbLevel.LARGE_HALL, reverbAmount = 0.6f)
        assertFalse(hall.isDefault)
        assertNull(RemixPreset.matching(hall))
        assertFalse(SoundSettings(speed = 1.05f).isDefault)
        assertFalse(SoundSettings(bassBoost = 10).isDefault)
        RemixPreset.entries.forEach { assertEquals(it, RemixPreset.matching(it.sound)) }
    }
}
