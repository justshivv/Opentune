package com.opentune.playback.dsp

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import com.opentune.data.settings.EqualizerSettings
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmoothChainTest {
    @Test
    fun glideKeepsItsTimeConstantAtAnyRate() {
        // A 30 ms glide covers about 63% of the way in 30 ms, whether
        // the stream runs at 48 kHz or 192 kHz.
        for (rate in listOf(48_000, 192_000)) {
            val glide = GainGlide(0f, rate, tauMs = 30f)
            glide.aim(1f)
            repeat(rate * 30 / 1000) { glide.next() }
            assertEquals("rate $rate", 0.63, glide.value.toDouble(), 0.03)
        }
        assertTrue(glideAlpha(30f, 192_000) < glideAlpha(30f, 48_000))
    }

    @Test
    fun gainGlideSettlesExactlyOnItsTarget() {
        val glide = GainGlide(1f, 48_000)
        glide.aim(0f)
        assertFalse(glide.settled)
        repeat(48_000) { glide.next() }
        assertTrue(glide.settled)
        assertEquals(0f, glide.value, 0f)
    }

    /**
     * Dragging a band from flat to +12 dB in twenty steps: rebuilding
     * with zeroed state steps the output at every step (a second-
     * difference spike several times the steady waveform's), while the
     * crossfading cascade with adopted state stays under the steady
     * waveform's own curvature the whole way.
     */
    @Test
    fun draggingABandDoesNotClick() {
        val fs = 48_000
        val cascade = CrossfadeCascade(channels = 1, sampleRate = fs)
        cascade.retarget(listOf { Biquad.peaking(fs.toDouble(), 1_000.0, 1.4142, 0.0) }, snap = true)
        val frame = FloatArray(1)
        val out = FloatArray(fs)
        for (i in out.indices) {
            if (i >= 4_800 && i < 4_800 + 20 * 768 && (i - 4_800) % 768 == 0) {
                val gain = 0.6 * ((i - 4_800) / 768 + 1)
                cascade.retarget(
                    listOf { Biquad.peaking(fs.toDouble(), 1_000.0, 1.4142, gain) },
                    snap = false,
                )
            }
            frame[0] = (0.3 * sin(2 * PI * 1_000 * i / fs)).toFloat()
            cascade.process(frame)
            out[i] = frame[0]
        }
        fun maxSecondDifference(from: Int, to: Int): Float {
            var worst = 0f
            for (i in from until to) {
                worst = maxOf(worst, abs(out[i] - 2 * out[i - 1] + out[i - 2]))
            }
            return worst
        }
        val during = maxSecondDifference(4_800, 4_800 + 20 * 768)
        val steady = maxSecondDifference(40_000, 47_000)
        assertTrue("drag spike $during vs steady $steady", during < 1.5f * steady)
        // And the band really arrived: +12 dB is about four times the level.
        var peak = 0f
        for (i in 40_000 until 47_000) peak = maxOf(peak, abs(out[i]))
        assertTrue("peak $peak", peak > 1.0f)
    }

    @Test
    fun fadingToNoFiltersLandsOnTheDrySignalExactly() {
        val fs = 48_000
        val cascade = CrossfadeCascade(channels = 1, sampleRate = fs)
        cascade.retarget(listOf { Biquad.peaking(fs.toDouble(), 1_000.0, 1.4142, 12.0) }, snap = true)
        val frame = FloatArray(1)
        repeat(4_800) { i ->
            frame[0] = (0.3 * sin(2 * PI * 1_000 * i / fs)).toFloat()
            cascade.process(frame)
        }
        cascade.retarget(emptyList(), snap = false)
        assertTrue(cascade.fading)
        var lastIn = 0f
        repeat(fs / 10) { i ->
            lastIn = (0.3 * sin(2 * PI * 1_000 * (4_800 + i) / fs)).toFloat()
            frame[0] = lastIn
            cascade.process(frame)
        }
        assertFalse(cascade.fading)
        assertEquals(lastIn, frame[0], 0f)
    }

    @Test
    fun balanceGlidesInsteadOfStepping() {
        fun pcm16Stereo(frames: Int): ByteBuffer {
            val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
            repeat(frames) { b.putShort(16_384); b.putShort(16_384) }
            b.flip()
            return b
        }
        val processor = DspAudioProcessor().apply {
            params = DspParams(EqualizerSettings(enabled = true))
            configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
            flush()
        }
        processor.queueInput(pcm16Stereo(480))
        processor.output.apply { position(limit()) }
        // Balance hard right, mid-stream: the left ear fades over tens
        // of milliseconds instead of cutting on the first sample.
        processor.params = DspParams(EqualizerSettings(enabled = true, balance = 1f))
        processor.queueInput(pcm16Stereo(48_000))
        val out = processor.output
        val firstLeft = out.getShort(0).toInt()
        val lastLeft = out.getShort((47_999 * 2) * 2).toInt()
        assertTrue("first left $firstLeft still near full", firstLeft > 12_000)
        assertTrue("last left $lastLeft silent", abs(lastLeft) < 100)
    }
}
