package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class LoudnessTest {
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

    @Test
    fun parsesStandardTagStrings() {
        val tags =
            ReplayGainTags.parse(
                mapOf(
                    "replaygain_track_gain" to "+3.20 dB",
                    "REPLAYGAIN_TRACK_PEAK" to "0.987654",
                    "ReplayGain_Album_Gain" to "-6.1 dB",
                    "REPLAYGAIN_ALBUM_PEAK" to "1.02",
                ),
            )
        assertEquals(3.20f, tags.trackGainDb!!, 0.001f)
        assertEquals(0.987654f, tags.trackPeak!!, 0.0001f)
        assertEquals(-6.1f, tags.albumGainDb!!, 0.001f)
        assertEquals(1.02f, tags.albumPeak!!, 0.001f)
    }

    @Test
    fun unparseableTagsAreAbsentNotGuessed() {
        val tags =
            ReplayGainTags.parse(
                mapOf(
                    "REPLAYGAIN_TRACK_GAIN" to "loud",
                    "REPLAYGAIN_TRACK_PEAK" to "-1",
                ),
            )
        assertNull(tags.trackGainDb)
        assertNull(tags.trackPeak)
        assertEquals(0f, ReplayGain.gainDb(tags, ReplayGainMode.TRACK, true), 0.001f)
    }

    @Test
    fun modeSelectsAndFallsBackHonestly() {
        val both = ReplayGainTags(trackGainDb = -3f, albumGainDb = -8f)
        assertEquals(-3f, ReplayGain.gainDb(both, ReplayGainMode.TRACK, true), 0.001f)
        assertEquals(-8f, ReplayGain.gainDb(both, ReplayGainMode.ALBUM, true), 0.001f)
        assertEquals(0f, ReplayGain.gainDb(both, ReplayGainMode.OFF, true), 0.001f)
        val albumOnly = ReplayGainTags(albumGainDb = -8f)
        assertEquals(-8f, ReplayGain.gainDb(albumOnly, ReplayGainMode.TRACK, true), 0.001f)
    }

    @Test
    fun clipPreventionLimitsGainByTaggedPeak() {
        val tags = ReplayGainTags(trackGainDb = 6f, trackPeak = 0.5f)
        // Peak 0.5 allows at most +6.02 dB, so +6 dB passes unchanged.
        assertEquals(6f, ReplayGain.gainDb(tags, ReplayGainMode.TRACK, true), 0.01f)
        val hot = ReplayGainTags(trackGainDb = 6f, trackPeak = 0.9f)
        val limited = ReplayGain.gainDb(hot, ReplayGainMode.TRACK, true)
        assertTrue(limited < 1f)
        assertEquals(6f, ReplayGain.gainDb(hot, ReplayGainMode.TRACK, false), 0.001f)
    }

    @Test
    fun preampAddsToReplayGainAndGlides() {
        val gain = LoudnessGain(sampleRate)
        gain.setTarget(replayGainDb = -3f, preampDb = 2f)
        assertEquals(-1f, gain.targetDb, 0.001f)
        gain.snap()
        val buffer = floatArrayOf(0.5f, 0.5f)
        gain.process(buffer, 0, 1)
        assertEquals(0.5f * 0.89125f, buffer[0], 0.001f)

        val gliding = LoudnessGain(sampleRate)
        gliding.setTarget(replayGainDb = 0f, preampDb = 15f)
        val first = floatArrayOf(0.1f, 0.1f)
        gliding.process(first, 0, 1)
        // First sample after a +15 dB jump must still be near unity.
        assertTrue(first[0] < 0.11f)
    }

    @Test
    fun meterReadsFullScaleSineNearZeroLufs() {
        val meter = EbuR128Meter(sampleRate)
        val buffer = sine(sampleRate * 3, 1_000.0, 1.0f)
        meter.process(buffer, 0, sampleRate * 3)
        // 1 kHz full-scale sine, both channels: about -0.7 LUFS by BS.1770.
        assertEquals(-0.7f, meter.shortTermLufs(), 1.5f)
        assertEquals(meter.shortTermLufs(), meter.momentaryLufs(), 0.5f)
    }

    @Test
    fun meterReadsSilenceAtFloorAndDecaysAfterBurst() {
        val meter = EbuR128Meter(sampleRate)
        val silence = FloatArray(sampleRate * 2)
        meter.process(silence, 0, sampleRate)
        assertEquals(EbuR128Meter.FLOOR_LUFS, meter.momentaryLufs(), 0.001f)

        val burst = sine(sampleRate / 2, 1_000.0, 1.0f)
        meter.process(burst, 0, sampleRate / 2)
        val loudMomentary = meter.momentaryLufs()
        assertTrue(loudMomentary > -10f)
        // Two seconds of silence: momentary falls back, short-term remembers.
        val quiet = FloatArray(sampleRate * 4)
        meter.process(quiet, 0, sampleRate * 2)
        assertTrue(meter.momentaryLufs() < loudMomentary - 20f)
        assertTrue(meter.shortTermLufs() > meter.momentaryLufs())
    }

    @Test
    fun meterIsRateIndependent() {
        fun readAt(rate: Int): Float {
            val meter = EbuR128Meter(rate)
            val buffer = FloatArray(rate * 3 * 2)
            for (i in 0 until rate * 3) {
                val value = sin(2 * PI * 1_000.0 * i / rate).toFloat()
                buffer[i * 2] = value
                buffer[i * 2 + 1] = value
            }
            meter.process(buffer, 0, rate * 3)
            return meter.shortTermLufs()
        }
        assertTrue(abs(readAt(44_100) - readAt(96_000)) < 0.5f)
    }
}
