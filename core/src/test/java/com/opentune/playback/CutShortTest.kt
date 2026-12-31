package com.opentune.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CutShortTest {
    @Test fun halfAMinuteOfALongerSongIsAPreview() {
        // "Gilles", 2:03, played 29 seconds from its middle.
        assertTrue(CutShort.isPreview(123_000, 29_000))
        assertTrue(CutShort.isPreview(240_000, 90_000))
        // A short song ending a little early, an edit, a video with a long outro.
        assertFalse(CutShort.isPreview(45_000, 29_000))
        assertFalse(CutShort.isPreview(123_000, 120_000))
        assertFalse(CutShort.isPreview(600_000, 200_000))
    }

    @Test fun nothingIsSaidWhereALengthIsntKnown() {
        assertFalse(CutShort.isPreview(0, 29_000))
        assertFalse(CutShort.isPreview(123_000, 0))
        assertFalse(CutShort.isPreview(123_000, Long.MIN_VALUE + 1))
    }
}
