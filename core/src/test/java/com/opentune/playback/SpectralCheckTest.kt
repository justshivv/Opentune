package com.opentune.playback

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpectralCheckTest {
    private fun tone(freq: Double, rate: Int, seconds: Double = 1.0): FloatArray =
        FloatArray((rate * seconds).toInt()) { (0.5 * sin(2 * PI * freq * it / rate)).toFloat() }

    private fun noise(rate: Int, seconds: Double = 1.0): FloatArray {
        val random = Random(42)
        return FloatArray((rate * seconds).toInt()) { random.nextFloat() * 2 - 1 }
    }

    @Test
    fun `full-band noise reads clean`() {
        val report = SpectralCheck.analyze(noise(44_100), 44_100)
        assertEquals(SpectralCheck.Grade.CLEAN, report.grade)
        assertTrue(report.cutoffHz > 19_000)
    }

    @Test
    fun `a lone mid tone reads upscaled`() {
        val report = SpectralCheck.analyze(tone(10_000.0, 44_100), 44_100)
        assertEquals(SpectralCheck.Grade.UPSCALED, report.grade)
    }

    @Test
    fun `silence and short input are inconclusive`() {
        assertEquals(SpectralCheck.Grade.INCONCLUSIVE,
            SpectralCheck.analyze(FloatArray(44_100), 44_100).grade)
        assertEquals(SpectralCheck.Grade.INCONCLUSIVE,
            SpectralCheck.analyze(FloatArray(100), 44_100).grade)
    }
}
