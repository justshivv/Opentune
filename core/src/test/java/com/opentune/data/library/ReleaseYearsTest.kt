package com.opentune.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseYearsTest {
    @Test fun yearFromTheHeaderLine() {
        assertEquals(2019, ReleaseYears.yearOf("Sela • Album • 2019"))
        assertEquals(2024, ReleaseYears.yearOf("EP • 2024"))
        assertNull(ReleaseYears.yearOf("Playlist • 146 songs"))
        assertNull(ReleaseYears.yearOf("Album • 1975 Band"))
        assertNull(ReleaseYears.yearOf("Album • 0042"))
    }

    @Test fun onlyAlbumPagesAreAsked() {
        assertTrue(ReleaseYears.askable("MPREb_abc"))
        assertFalse(ReleaseYears.askable("OLAK5uy_abc"))
        assertFalse(ReleaseYears.askable(null))
    }
}
