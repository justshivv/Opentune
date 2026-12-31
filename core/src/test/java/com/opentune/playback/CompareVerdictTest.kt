package com.opentune.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CompareVerdictTest {
    private fun report(correlation: Double, nullDb: Double, gainDb: Double = 0.0) =
        AudioCompare.Report(0, correlation, nullDb, gainDb)

    @Test
    fun `identical and level matched read plainly`() {
        assertEquals("Identical audio", CompareVerdict.describe(report(1.0, 90.0), 20_000, 20_000))
        assertTrue(CompareVerdict.describe(report(1.0, 90.0, 6.0), null, null).contains("6.0 dB"))
    }

    @Test
    fun `a lossy twin names its missing top`() {
        val text = CompareVerdict.describe(report(0.98, 24.0), 20_100, 16_000)
        assertTrue(text.contains("16.0 kHz"))
    }

    @Test
    fun `unrelated audio says so`() {
        assertEquals("Not the same recording", CompareVerdict.describe(report(0.2, 3.0), null, null))
    }
}
