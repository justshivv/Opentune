package com.opentune.playback

import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoudnessCheckTest {
    private fun sine(db: Double, rate: Int = 48_000, seconds: Int = 4): FloatArray {
        val amp = Math.pow(10.0, db / 20)
        return FloatArray(rate * seconds) { (amp * sin(2 * PI * 1000 * it / rate)).toFloat() }
    }

    @Test
    fun `a full-scale sine sits near -3 lufs`() {
        val report = LoudnessCheck.analyze(sine(0.0), 1, 48_000)
        assertNotNull(report)
        assertEquals(-3.0, report!!.integratedLufs, 1.5)
        assertTrue(report.trackGainDb < -9)
    }

    @Test
    fun `a quiet sine asks for positive gain, capped by peak`() {
        val report = LoudnessCheck.analyze(sine(-30.0), 1, 48_000)
        assertNotNull(report)
        assertTrue(report!!.trackGainDb > 0)
        assertTrue(report.peakDb + report.trackGainDb <= -1.0 + 0.01)
    }

    @Test
    fun `silence has no loudness`() {
        assertNull(LoudnessCheck.analyze(FloatArray(48_000 * 2), 1, 48_000))
    }
}
