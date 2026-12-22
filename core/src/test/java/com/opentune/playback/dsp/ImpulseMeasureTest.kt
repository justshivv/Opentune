package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

class ImpulseMeasureTest {
    private val sampleRate = 48_000

    /** Deterministic noise falling exactly [rt60] seconds per 60 dB. */
    private fun decayingNoise(
        rt60: Double,
        seconds: Double,
        seed: Long = 42L,
    ): FloatArray {
        var state = seed
        return FloatArray((seconds * sampleRate).toInt()) { i ->
            state = state xor (state shl 13)
            state = state xor (state ushr 7)
            state = state xor (state shl 17)
            val noise = ((state ushr 40).toInt() and 0xFFFF) / 32768f - 1f
            val t = i.toDouble() / sampleRate
            (noise * 10.0.pow(-3.0 * t / rt60)).toFloat()
        }
    }

    private fun decayingTone(
        freq: Double,
        rt60: Double,
        seconds: Double,
    ): FloatArray =
        FloatArray((seconds * sampleRate).toInt()) { i ->
            val t = i.toDouble() / sampleRate
            (0.5 * sin(2 * PI * freq * t) * 10.0.pow(-3.0 * t / rt60)).toFloat()
        }

    @Test
    fun wholeDecayReadsBackWithinFivePercent() {
        for (rt60 in listOf(0.5, 1.2, 2.5)) {
            val report = ImpulseMeasure.measure(decayingNoise(rt60, rt60 * 1.2), sampleRate)
            assertNotNull("rt60=$rt60", report.wholeSeconds)
            assertEquals(rt60, report.wholeSeconds!!.toDouble(), rt60 * 0.05)
        }
    }

    @Test
    fun bandsReadTheirOwnDecays() {
        // Bass rings 2 s, mid 1 s, treble 0.5 s, all at once: each band
        // must report its own ring, not the mixture's.
        val bass = decayingTone(100.0, 2.0, 3.0)
        val mid = decayingTone(1_000.0, 1.0, 3.0)
        val treble = decayingTone(8_000.0, 0.5, 3.0)
        val mixed = FloatArray(bass.size) { bass[it] + mid[it] + treble[it] }
        val report = ImpulseMeasure.measure(mixed, sampleRate)
        assertEquals(2.0, report.bassSeconds!!.toDouble(), 0.2)
        assertEquals(1.0, report.midSeconds!!.toDouble(), 0.1)
        assertEquals(0.5, report.trebleSeconds!!.toDouble(), 0.08)
    }

    @Test
    fun stereoBandsSumEnergyAcrossEars() {
        // The treble rings in the right ear only; it still measures.
        val left = decayingTone(100.0, 1.5, 2.5)
        val right = decayingTone(8_000.0, 0.6, 2.5)
        val report = ImpulseMeasure.measure(left, right, sampleRate)
        assertEquals(1.5, report.bassSeconds!!.toDouble(), 0.2)
        assertEquals(0.6, report.trebleSeconds!!.toDouble(), 0.1)
    }

    @Test
    fun silenceAndTruncationAnswerNull() {
        val silence = ImpulseMeasure.measure(FloatArray(sampleRate), sampleRate)
        assertNull(silence.wholeSeconds)
        assertNull(silence.bassSeconds)
        // A 2 s ring captured for 0.3 s never fell far enough to say.
        val cut = ImpulseMeasure.measure(decayingNoise(2.0, 0.3), sampleRate)
        assertNull(cut.wholeSeconds)
        assertNull(ImpulseMeasure.measure(FloatArray(0), sampleRate).wholeSeconds)
        assertNull(ImpulseMeasure.measure(decayingNoise(1.0, 1.5), 0).wholeSeconds)
    }

    @Test
    fun curveFallsFromZero() {
        val report = ImpulseMeasure.measure(decayingNoise(1.0, 1.5), sampleRate)
        assertEquals(ImpulseMeasure.CURVE_POINTS, report.curveDb.size)
        assertEquals(0f, report.curveDb.first(), 0.5f)
        assertTrue(report.curveDb.last() < -40f)
        for (i in 1 until report.curveDb.size) {
            assertTrue(report.curveDb[i] <= report.curveDb[i - 1] + 0.01f)
        }
    }

    @Test
    fun nonFiniteSamplesDoNotPoisonTheIntegral() {
        val response = decayingNoise(1.0, 1.5)
        response[100] = Float.NaN
        response[200] = Float.POSITIVE_INFINITY
        val report = ImpulseMeasure.measure(response, sampleRate)
        assertEquals(1.0, report.wholeSeconds!!.toDouble(), 0.1)
    }

    @Test
    fun aNegativeRateAnswersEmptyInsteadOfThrowing() {
        // The rate sizes the render, so it is judged before anything
        // is allocated by it.
        val params = RoomParams(placed = false)
        assertEquals(0, ImpulseMeasure.renderRoomImpulse(params, -48_000, 1f).size)
        assertEquals(0, ImpulseMeasure.renderRoomImpulse(params, 0, 1f).size)
        val report = ImpulseMeasure.measureRoom(params, -48_000, 1f)
        assertEquals(null, report.wholeSeconds)
    }

    @Test
    fun roomImpulseRingsAboutAsLongAsAsked() {
        // The current room engine, unplaced: a 1.1 s decay preset must
        // measure in that neighbourhood, not at some other length.
        // Wide bounds on purpose — this pins the render-and-measure
        // path end to end, and tightens when the tail engine is
        // replaced and its presets are re-tuned against this measure.
        val params = RoomParams(wet = 0.5f, damping = 0.5f, decay = 1.1f, tail = 0.42f, placed = false)
        val report = ImpulseMeasure.measureRoom(params, sampleRate, 3f)
        assertNotNull(report.wholeSeconds)
        assertTrue("measured ${report.wholeSeconds}", report.wholeSeconds!! in 0.8f..1.4f)
        // A longer decay setting measures longer than a shorter one.
        val short = ImpulseMeasure.measureRoom(params.copy(decay = 0.5f), sampleRate, 3f)
        val long = ImpulseMeasure.measureRoom(params.copy(decay = 3.0f), sampleRate, 5f)
        assertNotNull(short.wholeSeconds)
        assertNotNull(long.wholeSeconds)
        assertTrue(long.wholeSeconds!! > short.wholeSeconds!!)
    }

    @Test
    fun preDelayChangesTheRenderedRoomAnswer() {
        val params = RoomParams(wet = 0.5f, damping = 0.5f, decay = 1.1f, tail = 0.42f, placed = false)
        val quick = ImpulseMeasure.renderRoomImpulse(params.copy(preDelayMs = 0f), sampleRate, 1.5f)
        val delayed = ImpulseMeasure.renderRoomImpulse(params.copy(preDelayMs = 80f), sampleRate, 1.5f)
        assertFalse(quick.contentEquals(delayed))
    }
}
