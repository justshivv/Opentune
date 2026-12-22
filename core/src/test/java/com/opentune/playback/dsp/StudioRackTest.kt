package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class StudioRackTest {
    private val sampleRate = 48_000

    private fun sine(
        frames: Int,
        freq: Double,
        amplitude: Float,
    ): FloatArray {
        val buffer = FloatArray(frames * 2)
        for (i in 0 until frames) {
            val value = (amplitude * sin(2 * PI * freq * i / sampleRate)).toFloat()
            buffer[i * 2] = value
            buffer[i * 2 + 1] = value
        }
        return buffer
    }

    private fun peak(
        buffer: FloatArray,
        fromFrame: Int = 0,
    ): Float {
        var result = 0f
        for (i in fromFrame * 2 until buffer.size) result = maxOf(result, abs(buffer[i]))
        return result
    }

    /** Lets knob smoothing and bypass fades settle on silence. */
    private fun settle(
        rack: StudioRack,
        seconds: Double = 1.0,
    ) {
        val silence = FloatArray((sampleRate * seconds).toInt() * 2)
        rack.process(silence, 0, silence.size / 2)
    }

    @Test
    fun fullyBypassedRackIsBitIdentical() {
        val rack = StudioRack(sampleRate)
        rack.configure(StudioRackParams())
        val buffer = sine(4_800, 440.0, 0.8f)
        val original = buffer.copyOf()
        rack.process(buffer, 0, 4_800)
        assertTrue(original.contentEquals(buffer))
    }

    @Test
    fun compressorReducesLoudSignalAndReportsGainReduction() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(
                compressor = CompressorParams(enabled = true, thresholdDb = -18f, ratio = 3f),
            ),
        )
        settle(rack)
        val buffer = sine(sampleRate, 440.0, 1.0f)
        rack.process(buffer, 0, sampleRate)
        assertTrue("peak ${peak(buffer, sampleRate / 2)}", peak(buffer, sampleRate / 2) < 0.5f)
        assertTrue(rack.compressorGainReductionDb < -6f)
    }

    @Test
    fun gateAttenuatesSignalBelowThreshold() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(gate = GateParams(enabled = true, thresholdDb = -40f, ratio = 4f)),
        )
        settle(rack)
        val buffer = sine(sampleRate, 440.0, 0.001f)
        rack.process(buffer, 0, sampleRate)
        assertTrue(peak(buffer, sampleRate / 2) < 0.0002f)
        assertTrue(rack.gateGainReductionDb < -20f)
    }

    @Test
    fun transientAttackBoostsBurstOnsets() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(transient = TransientParams(enabled = true, attack = 1f)),
        )
        settle(rack)
        val buffer = sine(4_800, 440.0, 0.5f)
        rack.process(buffer, 0, 4_800)
        assertTrue(peak(buffer) > 0.55f)
        assertTrue(buffer.all { it.isFinite() })
    }

    @Test
    fun saturationStaysBoundedAndAddsHarmonics() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(saturation = SaturationParams(enabled = true, drive = 8f)),
        )
        settle(rack)
        val buffer = sine(4_800, 440.0, 0.9f)
        rack.process(buffer, 0, 4_800)
        assertTrue(peak(buffer) <= 1.0f)
        assertTrue(peak(buffer) > 0.9f)
    }

    @Test
    fun delayEchoArrivesAtTheSetTime() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(
                delay =
                    DelayParams(
                        enabled = true,
                        timeMs = 100f,
                        rightRatio = 1f,
                        pingPong = false,
                        feedback = 0f,
                        damping = 0f,
                        mix = 1f,
                    ),
            ),
        )
        settle(rack)
        val frames = sampleRate / 2
        val buffer = FloatArray(frames * 2)
        buffer[0] = 1f
        buffer[1] = 1f
        rack.process(buffer, 0, frames)
        val echoFrame = sampleRate / 10
        assertEquals(1f, buffer[echoFrame * 2], 0.05f)
        assertTrue(abs(buffer[(echoFrame - 480) * 2]) < 0.05f)
    }

    @Test
    fun pingPongAlternatesSides() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(
                delay =
                    DelayParams(
                        enabled = true,
                        timeMs = 100f,
                        rightRatio = 1f,
                        pingPong = true,
                        feedback = 0.8f,
                        damping = 0f,
                        mix = 1f,
                    ),
            ),
        )
        settle(rack)
        val frames = sampleRate
        val buffer = FloatArray(frames * 2)
        buffer[0] = 1f // left only
        rack.process(buffer, 0, frames)
        val firstEcho = sampleRate / 10
        // First repeat stays left; the crossed feedback puts the next on right.
        assertTrue(buffer[firstEcho * 2] > 0.9f)
        assertTrue(buffer[(firstEcho * 2) * 2 + 1] > 0.5f)
    }

    @Test
    fun lowPassAttenuatesHighFrequenciesFarMoreThanLow() {
        fun run(freq: Double): Float {
            val rack = StudioRack(sampleRate)
            rack.configure(
                StudioRackParams(
                    filter = TptFilterParams(enabled = true, cutoffHz = 500f),
                ),
            )
            settle(rack)
            val buffer = sine(sampleRate / 2, freq, 0.8f)
            rack.process(buffer, 0, sampleRate / 2)
            return peak(buffer, sampleRate / 4)
        }
        assertTrue(run(100.0) > 0.6f)
        assertTrue(run(10_000.0) < 0.05f)
    }

    @Test
    fun chorusChangesSignalAndStaysFinite() {
        val rack = StudioRack(sampleRate)
        rack.configure(StudioRackParams(chorus = ChorusParams(enabled = true, mix = 0.7f)))
        settle(rack)
        val buffer = sine(sampleRate / 2, 440.0, 0.5f)
        val original = buffer.copyOf()
        rack.process(buffer, 0, sampleRate / 2)
        assertTrue(buffer.all { it.isFinite() })
        assertTrue(!original.contentEquals(buffer))
    }

    @Test
    fun zeroWidthFoldsToMono() {
        val rack = StudioRack(sampleRate)
        rack.configure(StudioRackParams(stereo = StereoParams(enabled = true, width = 0f)))
        settle(rack)
        val buffer = FloatArray(2_000)
        for (i in 0 until 1_000) {
            buffer[i * 2] = 0.8f
            buffer[i * 2 + 1] = -0.2f
        }
        rack.process(buffer, 0, 1_000)
        assertEquals(buffer[1_998], buffer[1_999], 0.001f)
        assertEquals(0.3f, buffer[1_998], 0.01f)
    }

    @Test
    fun utilityGainIsSmoothedNotInstant() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(utility = UtilityParams(enabled = true, dcBlock = false)),
        )
        settle(rack)
        rack.configure(
            StudioRackParams(
                utility = UtilityParams(enabled = true, outputDb = 24f, dcBlock = false),
            ),
        )
        val buffer = floatArrayOf(0.1f, 0.1f)
        rack.process(buffer, 0, 1)
        // One sample after a +24 dB jump the gain must still be near unity.
        assertTrue(buffer[0] < 0.11f)
        val loud = FloatArray(sampleRate * 2) { 0.1f }
        rack.process(loud, 0, sampleRate)
        assertTrue(loud[loud.size - 1] > 1.0f)
    }

    @Test
    fun nanInputDoesNotPoisonFeedbackUnits() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(
                delay = DelayParams(enabled = true, feedback = 0.9f, mix = 0.8f),
                chorus = ChorusParams(enabled = true, mode = ModulationMode.FLANGER, feedback = 0.8f),
            ),
        )
        settle(rack)
        val poisoned = FloatArray(960) { Float.NaN }
        rack.process(poisoned, 0, 480)
        val buffer = sine(sampleRate / 2, 440.0, 0.5f)
        rack.process(buffer, 0, sampleRate / 2)
        assertTrue(buffer.all { it.isFinite() })
        assertTrue(peak(buffer, sampleRate / 4) > 0.1f)
    }

    @Test
    fun aUnitSwitchedBackOnDoesNotReplayWhatItFrozeWith() {
        // Fill the delay ring, switch the unit off until its fade is
        // fully out, then on again over silence: the repeats from
        // before the switch must not resurface.
        val rack = StudioRack(sampleRate)
        val on = StudioRackParams(
            delay = DelayParams(enabled = true, timeMs = 100f, feedback = 0.9f, mix = 1f),
        )
        val off = StudioRackParams(
            delay = DelayParams(enabled = false, timeMs = 100f, feedback = 0.9f, mix = 1f),
        )
        rack.configure(on)
        settle(rack)
        val loud = FloatArray(sampleRate * 2) { 0.8f }
        rack.process(loud, 0, sampleRate)
        rack.configure(off)
        val fading = FloatArray(sampleRate * 2)
        rack.process(fading, 0, sampleRate)
        rack.configure(on)
        val silence = FloatArray(sampleRate * 2)
        rack.process(silence, 0, sampleRate)
        assertTrue("peak ${peak(silence, 0)}", peak(silence, 0) < 0.01f)
    }

    @Test
    fun outOfRangeParametersAreClampedNotCrashing() {
        val rack = StudioRack(sampleRate)
        rack.configure(
            StudioRackParams(
                compressor = CompressorParams(enabled = true, thresholdDb = Float.NaN, ratio = 1e9f),
                delay = DelayParams(enabled = true, timeMs = 1e9f, feedback = 5f),
                filter = TptFilterParams(enabled = true, cutoffHz = -100f, resonance = 1e9f),
            ),
        )
        val buffer = sine(4_800, 440.0, 0.5f)
        rack.process(buffer, 0, 4_800)
        assertTrue(buffer.all { it.isFinite() })
    }
}
