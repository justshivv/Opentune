package com.opentune.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which forms read the audio add-on catalog: the TV as much as the phone. */
class CoreTest {
    @Test fun tvReadsTheAudioAddonsAsThePhoneDoes() {
        assertTrue(Core.usesAudioAddons("phone"))
        assertTrue(Core.usesAudioAddons("tv"))
        assertFalse(Core.usesAudioAddons("watch"))
    }
}
