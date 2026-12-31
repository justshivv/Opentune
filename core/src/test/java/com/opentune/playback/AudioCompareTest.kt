package com.opentune.playback

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioCompareTest {
    private fun song(rate: Int = 44_100, seconds: Int = 4): FloatArray {
        val random = Random(7)
        var phase = 0.0
        return FloatArray(rate * seconds) { i ->
            phase += 2 * PI * (220 + 110 * sin(2 * PI * i / rate / 2)) / rate
            (0.6 * sin(phase) + 0.2 * (random.nextFloat() * 2 - 1)).toFloat()
        }
    }

    @Test
    fun `identical files null deep at zero offset`() {
        val a = song()
        val report = AudioCompare.compare(a, a.copyOf(), 44_100)
        assertNotNull(report)
        assertEquals(0, report!!.offsetSamples)
        assertTrue(report.correlation > 0.999)
        assertTrue(report.nullDepthDb > 60)
    }

    @Test
    fun `a shifted copy is found and aligned`() {
        val a = song()
        val shift = 5_000
        val b = FloatArray(a.size) { i -> if (i + shift < a.size) a[i + shift] else 0f }
        val report = AudioCompare.compare(a, b, 44_100)
        assertNotNull(report)
        assertEquals(shift, report!!.offsetSamples)
        assertTrue(report.correlation > 0.99)
    }

    @Test
    fun `a quieter copy gain matches`() {
        val a = song()
        val b = FloatArray(a.size) { a[it] * 0.5f }
        val report = AudioCompare.compare(a, b, 44_100)
        assertNotNull(report)
        assertEquals(6.02, report!!.gainMatchDb, 0.1)
        assertTrue(report.nullDepthDb > 60)
    }
}
