package com.opentune.playback.dsp

import com.opentune.data.settings.EqualizerSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LookaheadLimiterTest {
    private val fs = 48_000

    private fun limiter(channels: Int = 2): LookaheadLimiter =
        LookaheadLimiter(channels, fs).apply { snap(true) }

    @Test
    fun ceilingHoldsForStepsBurstsAndNoise() {
        val cases: List<(Int) -> Float> = listOf(
            { i -> if (i > 1_000) 4f else 0f },
            { i -> if (i == 5_000) 100f else 0.5f },
            { i -> if (i % 2 == 0) -2f else 2f },
            { i -> (3.0 * sin(2 * PI * 440 * i / fs)).toFloat() },
        )
        for (gen in cases) {
            val lim = limiter()
            val frame = FloatArray(2)
            var peak = 0f
            repeat(fs) { i ->
                frame[0] = gen(i)
                frame[1] = gen(i)
                lim.process(frame, enabled = true)
                peak = maxOf(peak, abs(frame[0]), abs(frame[1]))
            }
            assertTrue("peak $peak", peak <= CEILING + 1e-6f)
            assertTrue("still loud $peak", peak > 0.9f)
        }
        val random = Random(42)
        val lim = limiter()
        val frame = FloatArray(2)
        var peak = 0f
        repeat(fs) {
            frame[0] = random.nextFloat() * 5f - 2.5f
            frame[1] = random.nextFloat() * 5f - 2.5f
            lim.process(frame, enabled = true)
            peak = maxOf(peak, abs(frame[0]), abs(frame[1]))
        }
        assertTrue("noise peak $peak", peak <= CEILING + 1e-6f)
    }

    @Test
    fun belowTheCeilingItIsAPureDelay() {
        val lim = limiter()
        val frame = FloatArray(2)
        val input = FloatArray(4_800) { (0.5 * sin(2 * PI * 440 * it / fs)).toFloat() }
        val out = FloatArray(4_800)
        for (i in input.indices) {
            frame[0] = input[i]
            frame[1] = input[i]
            lim.process(frame, enabled = true)
            out[i] = frame[0]
        }
        val delay = lim.lookaheadFrames
        for (i in 0 until 4_000) assertEquals(input[i], out[i + delay], 0f)
        assertEquals(1f, lim.gain, 0f)
    }

    @Test
    fun gainHoldsThenReleases() {
        val lim = limiter()
        val frame = FloatArray(2)
        val gains = FloatArray(fs)
        for (i in gains.indices) {
            val x = if (i < 4_800) (2.0 * sin(2 * PI * 440 * i / fs)).toFloat() else 0.1f
            frame[0] = x
            frame[1] = x
            lim.process(frame, enabled = true)
            gains[i] = lim.gain
        }
        // Ducked to about 0.49 by the burst, still there 10 ms after it
        // ends (the hold), releasing by 100 ms, nearly home by 400 ms.
        assertTrue("ducked ${gains[4_800]}", gains[4_800] in 0.45f..0.55f)
        assertTrue("held ${gains[5_280]}", gains[5_280] < 0.52f)
        assertTrue("releasing ${gains[9_600]}", gains[9_600] in 0.6f..0.8f)
        assertTrue("home ${gains[24_000]}", gains[24_000] > 0.9f)
    }

    @Test
    fun gainIsLinkedAcrossChannels() {
        val lim = limiter()
        val frame = FloatArray(2)
        var ratio = 0f
        repeat(fs / 2) { i ->
            frame[0] = (2.0 * sin(2 * PI * 440 * i / fs)).toFloat()
            frame[1] = frame[0] * 0.25f
            lim.process(frame, enabled = true)
            if (i > fs / 4 && abs(frame[0]) > 0.5f) ratio = frame[1] / frame[0]
        }
        assertEquals(0.25f, ratio, 1e-4f)
    }

    @Test
    fun engagingMidStreamNeitherClicksNorOvershoots() {
        val lim = LookaheadLimiter(2, fs)
        val frame = FloatArray(2)
        var peak = 0f
        var worstStep = 0f
        var previous = 0f
        repeat(fs) { i ->
            val x = (1.4 * sin(2 * PI * 440 * i / fs)).toFloat()
            frame[0] = x
            frame[1] = x
            lim.process(frame, enabled = i >= 4_800)
            if (i >= 4_800) {
                peak = maxOf(peak, abs(frame[0]))
                worstStep = maxOf(worstStep, abs(frame[0] - previous))
            }
            previous = frame[0]
        }
        assertTrue("peak $peak", peak <= CEILING + 1e-6f)
        // The waveform's own steepest step is about 0.08 a sample; the
        // engage must not add a step of its own on top of it.
        assertTrue("step $worstStep", worstStep < 0.12f)
    }

    @Test
    fun idleLeavesTheSignalBitExact() {
        val lim = LookaheadLimiter(2, fs)
        val frame = floatArrayOf(0.99f, -0.99f)
        lim.process(frame, enabled = false)
        assertEquals(0.99f, frame[0], 0f)
        assertEquals(-0.99f, frame[1], 0f)
        assertTrue(lim.idle)
    }

    @Test
    fun engagingAfterALoudTransientLimitsTheHistoryFrame() {
        // A loud passage while the limiter stands idle fills its
        // delay ring with history nobody demanded gain for. The last
        // history frame leaves in the frame the engage reaches 1,
        // where the soft limit no longer guards the mix: it must
        // leave limited, not at the level it was recorded at.
        val lim = LookaheadLimiter(2, fs)
        val frame = FloatArray(2)
        repeat(lim.lookaheadFrames * 2) {
            frame[0] = 2f
            frame[1] = -2f
            lim.process(frame, enabled = false)
        }
        var peak = 0f
        repeat(fs / 10) {
            frame[0] = 0f
            frame[1] = 0f
            lim.process(frame, enabled = true)
            peak = maxOf(peak, abs(frame[0]), abs(frame[1]))
        }
        assertTrue("peak $peak", peak <= CEILING + 1e-6f)
        // And the history really was heard, limited — not dropped.
        assertTrue("peak $peak", peak > 0.9f)
    }

    @Test
    fun idleNonFiniteLeavesAsSilence() {
        val lim = LookaheadLimiter(2, fs)
        val frame = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY)
        lim.process(frame, enabled = false)
        assertEquals(0f, frame[0], 0f)
        assertEquals(0f, frame[1], 0f)
        // Engaging afterwards still works and stays finite.
        repeat(fs / 10) {
            frame[0] = 0.5f
            frame[1] = 0.5f
            lim.process(frame, enabled = true)
            assertTrue(frame[0].isFinite() && frame[1].isFinite())
        }
    }

    @Test
    fun stackedBoostsPayMoreThanOneAloneButLessThanTheirSum() {
        fun headroomDb(params: DspParams): Float =
            -20f * kotlin.math.log10(params.preampGain)
        val one = DspParams(
            EqualizerSettings(enabled = true, bands = List(15) { if (it == 3) 6f else 0f }),
        )
        val two = DspParams(
            EqualizerSettings(enabled = true, bands = List(15) { if (it == 3 || it == 4) 6f else 0f }),
        )
        assertEquals(3f, headroomDb(one), 0.01f)
        // Power-summed: sqrt(6^2 + 6^2) - 3 of limiter room.
        assertEquals((sqrt(72.0) - 3).toFloat(), headroomDb(two), 0.01f)
        // The same boost in the treble, where music carries less
        // energy, pays less headroom than in the bass.
        val treble = DspParams(
            EqualizerSettings(enabled = true, bands = List(15) { if (it == 14) 6f else 0f }),
        )
        assertTrue(headroomDb(treble) < headroomDb(one))
        assertEquals(6f * 0.7f - 3f, headroomDb(treble), 0.01f)
    }

    @Test
    fun engagingBeforeAnythingWasRecordedLeavesNoSilence() {
        val lim = LookaheadLimiter(2, fs)
        val frame = FloatArray(2)
        repeat(lim.lookaheadFrames * 4) { i ->
            frame[0] = 0.5f
            frame[1] = 0.5f
            lim.process(frame, enabled = true)
            assertEquals("frame $i", 0.5f, frame[0], 1e-3f)
        }
    }

    @Test
    fun oldSoundIsNotPlayedAgainAfterTheChainWasPassedBy() {
        val lim = LookaheadLimiter(2, fs)
        val frame = FloatArray(2)
        repeat(fs / 10) { frame[0] = -0.8f; frame[1] = -0.8f; lim.process(frame, enabled = false) }
        lim.stale()
        repeat(lim.lookaheadFrames * 4) {
            frame[0] = 0.5f
            frame[1] = 0.5f
            lim.process(frame, enabled = true)
            assertTrue("old sound: ${frame[0]}", frame[0] > 0.49f)
        }
    }
}
