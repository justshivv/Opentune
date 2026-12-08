package com.opentune.data.settings

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackDefaultsTest {
    @Test fun newInstallsStartWithAutoplayOnAndNoSkipping() {
        val pb = PlaybackSettings()
        assertTrue(pb.autoplay)
        assertFalse(pb.skipSilence)
        assertFalse(pb.sponsorBlock)
    }

    @Test fun choicesSavedUnderTheOldNamesAreSetOnce() {
        // Saved before: skip silence and skip non-music parts on, autoplay off.
        val saved = """{"skipSilence":true,"sponsorBlock":true,"autoplay":false}"""
        val pb = AppSettings.json.decodeFromString(PlaybackSettings.serializer(), saved)
        assertTrue(pb.autoplay)
        assertFalse(pb.skipSilence)
        assertFalse(pb.sponsorBlock)
    }

    @Test fun choicesMadeAfterAreKept() {
        val chosen = PlaybackSettings(autoplay = false, skipSilence = true, sponsorBlock = true)
        val back = AppSettings.json.decodeFromString(PlaybackSettings.serializer(), AppSettings.json.encodeToString(PlaybackSettings.serializer(), chosen))
        assertFalse(back.autoplay)
        assertTrue(back.skipSilence)
        assertTrue(back.sponsorBlock)
    }
}
