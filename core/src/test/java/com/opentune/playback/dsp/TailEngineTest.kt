package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TailEngineTest {
    // Half rate keeps the test fast; every constant in the engine is
    // stated in time or frequency, so the decay is the same.
    private val fs = 24_000

    /**
     * Rings the tail with a sine burst at [freq] and estimates the
     * RT60 from the decay slope of 100 ms energy windows after the
     * burst, skipping the first windows while the tail builds up.
     */
    private fun rt60(freq: Double, decay: Float = 1.9f, damping: Float = 0.45f): Double {
        val engine = TailEngine(fs)
        engine.shape(size = 1.35f, damping = damping, decay = decay, tail = 0.6f)
        val windows = DoubleArray(30)
        val burst = fs / 5
        for (i in 0 until fs * 16 / 5) {
            val x = if (i < burst) (0.5 * sin(2 * PI * freq * i / fs)).toFloat() else 0f
            engine.process(x)
            if (i >= burst) {
                val w = (i - burst) / (fs / 10)
                if (w < windows.size) {
                    windows[w] += engine.wetLeft * engine.wetLeft +
                        engine.wetRight * engine.wetRight
                }
            }
        }
        var count = 0
        var sumX = 0.0
        var sumY = 0.0
        var sumXX = 0.0
        var sumXY = 0.0
        for (w in 2 until 20) {
            val x = w * 0.1
            val y = 10 * log10(maxOf(windows[w], 1e-12))
            count++
            sumX += x
            sumY += y
            sumXX += x * x
            sumXY += x * y
        }
        val slope = (count * sumXY - sumX * sumY) / (count * sumXX - sumX * sumX)
        return -60.0 / slope
    }

    @Test
    fun decayBandsRingAtTheirOwnRates() {
        val bass = rt60(125.0)
        val mid = rt60(1_000.0)
        val treble = rt60(6_000.0)
        // The mid band follows the decay parameter; the bass holds
        // longer and the treble sheds sooner, as a room does.
        assertTrue("mid RT60 $mid for decay 1.9", mid in 1.4..2.4)
        assertTrue("bass $bass vs mid $mid", bass > 1.15 * mid)
        assertTrue("treble $treble vs mid $mid", treble < 0.92 * mid)
    }

    @Test
    fun longerDecayRingsLonger() {
        val short = rt60(1_000.0, decay = 0.7f)
        val long = rt60(1_000.0, decay = 3.8f)
        assertTrue("short $short long $long", long > 2 * short)
    }

    @Test
    fun fullScaleNoiseStaysBounded() {
        val engine = TailEngine(fs)
        engine.shape(size = 2f, damping = 0.38f, decay = 3.8f, tail = 0.85f)
        val random = Random(5)
        var peak = 0f
        repeat(fs * 3) {
            engine.process(random.nextFloat() * 2f - 1f)
            peak = maxOf(peak, abs(engine.wetLeft), abs(engine.wetRight))
            assertTrue(engine.wetLeft.isFinite() && engine.wetRight.isFinite())
        }
        assertTrue("peak $peak", peak < 2f)
    }

    @Test
    fun aPoisonedSampleCannotPoisonTheTail() {
        val engine = TailEngine(fs)
        engine.shape(size = 1f, damping = 0.5f, decay = 1.3f, tail = 0.48f)
        repeat(fs / 2) { engine.process(0.5f) }
        engine.process(Float.NaN)
        engine.process(Float.POSITIVE_INFINITY)
        var peak = 0f
        repeat(fs) { i ->
            engine.process(if (i < 240) 0.5f else 0f)
            assertTrue(engine.wetLeft.isFinite() && engine.wetRight.isFinite())
            if (i > fs / 2) peak = maxOf(peak, abs(engine.wetLeft), abs(engine.wetRight))
        }
        // Still answering half a second after the burst, and bounded.
        assertTrue("peak $peak", peak in 0.001f..1f)
    }

    @Test
    fun resetLeavesSilence() {
        val engine = TailEngine(fs)
        engine.shape(size = 2f, damping = 0.38f, decay = 3.8f, tail = 0.85f)
        repeat(fs / 2) { engine.process(0.5f) }
        engine.reset()
        repeat(fs / 2) {
            engine.process(0f)
            assertEquals(0f, engine.wetLeft, 0f)
            assertEquals(0f, engine.wetRight, 0f)
        }
    }

    @Test
    fun diffusersSmearWithoutChangingLevel() {
        val engine = TailEngine(fs)
        var inEnergy = 0.0
        var outEnergy = 0.0
        val random = Random(9)
        repeat(fs) { i ->
            val x = if (i < fs / 10) random.nextFloat() - 0.5f else 0f
            val y = engine.diffuse(0, x)
            inEnergy += x * x
            outEnergy += y * y
        }
        // An allpass preserves energy; the smeared tail of the burst
        // carries what the burst put in.
        assertEquals(inEnergy, outEnergy, inEnergy * 0.05)
    }
}
