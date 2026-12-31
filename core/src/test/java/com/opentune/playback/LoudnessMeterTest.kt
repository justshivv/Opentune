package com.opentune.playback

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoudnessMeterTest {
    /** [seconds] of an interleaved stereo sine at [db] dBFS in both channels. */
    private fun stereoSine(db: Double, rate: Int, seconds: Double = 5.0, hz: Double = 997.0, phase: Double = 0.0): FloatArray {
        val amp = Math.pow(10.0, db / 20)
        val frames = (rate * seconds).toInt()
        return FloatArray(frames * 2) { i -> (amp * sin(2 * PI * hz * (i / 2) / rate + phase)).toFloat() }
    }

    private fun measure(samples: FloatArray, rate: Int, channels: Int = 2) =
        LoudnessMeter(channels, rate).apply { feed(samples) }.result()

    @Test fun theFiltersMatchBs1770sCoefficientsAt48kHz() {
        val shelf = LoudnessMeter.Biquad.shelf(48_000)
        assertEquals(1.53512485958697, shelf.b0, 1e-9)
        assertEquals(-2.69169618940638, shelf.b1, 1e-9)
        assertEquals(1.19839281085285, shelf.b2, 1e-9)
        assertEquals(-1.69065929318241, shelf.a1, 1e-9)
        assertEquals(0.73248077421585, shelf.a2, 1e-9)
        val highPass = LoudnessMeter.Biquad.highPass(48_000)
        assertEquals(-1.99004745483398, highPass.a1, 1e-9)
        assertEquals(0.99007225036621, highPass.a2, 1e-9)
    }

    @Test fun aStereoToneReadsItsLevelInLufsAtEveryRate() {
        // BS.1770's check: a 997 Hz sine at -20 dBFS in both channels reads -20 LUFS.
        for (rate in listOf(44_100, 48_000, 96_000, 192_000)) {
            val result = measure(stereoSine(-20.0, rate), rate)
            assertNotNull(result)
            assertEquals("at $rate Hz", -20.0, result!!.integratedLufs, 0.1)
        }
    }

    @Test fun aMonoFileReadsAsLoudAsTheSameAudioInStereo() {
        val stereo = stereoSine(-20.0, 44_100)
        val mono = FloatArray(stereo.size / 2) { stereo[it * 2] }
        assertEquals(measure(stereo, 44_100)!!.integratedLufs, measure(mono, 44_100, channels = 1)!!.integratedLufs, 0.01)
    }

    // The interpolating filter's length is even, so none of its points falls on a sample: a
    // lone full-scale sample read -0.98 dBTP at 96 kHz and -0.24 at 48, under the file's own peak.
    @Test fun theTruePeakIsNeverUnderTheHighestSample() {
        for (rate in listOf(44_100, 48_000, 88_200, 96_000, 192_000)) {
            val samples = stereoSine(-30.0, rate, seconds = 2.0)
            samples[rate] = 1f
            val peak = measure(samples, rate)!!.truePeakDb
            assertTrue("at $rate Hz: $peak", peak >= -0.001)
        }
    }

    @Test fun aPeakBetweenSamplesCounts() {
        // A quarter-rate sine 45° off the sample grid: every sample sits 3 dB under the crest.
        val rate = 48_000
        val samples = stereoSine(-6.0, rate, hz = rate / 4.0, phase = PI / 4)
        val samplePeak = 20 * log10(samples.maxOf { kotlin.math.abs(it) }.toDouble())
        assertEquals(-9.0, samplePeak, 0.1)
        assertEquals(-6.0, measure(samples, rate)!!.truePeakDb, 0.2)
    }

    @Test fun anOrdinaryPeakStaysWhereItIs() {
        assertEquals(-1.0, measure(stereoSine(-1.0, 44_100), 44_100)!!.truePeakDb, 0.1)
        assertEquals(-1.0, measure(stereoSine(-1.0, 192_000), 192_000)!!.truePeakDb, 0.1)
    }

    @Test fun silenceIsGatedOut() {
        val rate = 48_000
        val tone = stereoSine(-20.0, rate)
        val withSilence = tone + FloatArray(tone.size)
        // The three blocks straddling the cut are partly tone, above the relative gate, and
        // count as BS.1770 says: about 0.13 dB under the tone alone, not 3 dB as ungated.
        assertEquals(-20.0, measure(withSilence, rate)!!.integratedLufs, 0.2)
        assertEquals(10.0, measure(withSilence, rate)!!.seconds, 0.01)
    }

    @Test fun aQuietPassageFarUnderTheRestIsGatedOut() {
        // 30 dB under the loud part: below the relative gate, so it doesn't drag the figure down
        // (counted, the two halves would read -13 LUFS).
        val rate = 48_000
        val samples = stereoSine(-10.0, rate) + stereoSine(-40.0, rate)
        assertEquals(-10.0, measure(samples, rate)!!.integratedLufs, 0.2)
    }

    @Test fun feedingInPiecesGivesTheSameFigures() {
        val rate = 44_100
        val samples = stereoSine(-14.0, rate, seconds = 3.0, hz = 3_000.0, phase = 0.3)
        val whole = measure(samples, rate)!!
        val meter = LoudnessMeter(2, rate)
        var at = 0
        while (at < samples.size) {
            val frames = minOf(997, (samples.size - at) / 2)
            meter.feed(samples, at, frames)
            at += frames * 2
        }
        val pieces = meter.result()!!
        assertEquals(whole.integratedLufs, pieces.integratedLufs, 1e-9)
        assertEquals(whole.truePeakDb, pieces.truePeakDb, 1e-9)
    }

    @Test fun silenceAndTooLittleAudioHaveNoLoudness() {
        assertNull(measure(FloatArray(48_000 * 4), 48_000))
        assertNull(measure(stereoSine(-20.0, 48_000, seconds = 0.3), 48_000))
    }

    @Test fun theLfeIsLeftOutAndSurroundsWeighMore() {
        assertEquals(0.0, LoudnessMeter.channelWeight(6, 3), 0.0)
        assertEquals(1.41, LoudnessMeter.channelWeight(6, 4), 0.0)
        assertEquals(1.0, LoudnessMeter.channelWeight(2, 1), 0.0)
        // Mono plays on both speakers: as loud as the same audio in stereo.
        assertEquals(2.0, LoudnessMeter.channelWeight(1, 0), 0.0)
        // 7.1 in Android's order: the LFE (index 3) left out, the four surrounds weighted.
        assertEquals(0.0, LoudnessMeter.channelWeight(8, 3), 0.0)
        assertEquals(1.41, LoudnessMeter.channelWeight(8, 7), 0.0)
        assertEquals(1.0, LoudnessMeter.channelWeight(8, 2), 0.0)
    }

    @Test fun lowRatesAreOversampledAsFarAsTheOthers() {
        for (rate in listOf(8_000, 11_025, 16_000, 22_050, 24_000, 32_000, 44_100, 48_000, 96_000)) {
            assertEquals("$rate Hz", true, LoudnessMeter.oversampling(rate) * rate >= 176_400)
        }
    }

    /** Points that can't raise the peak are skipped: the figure is still the one of working out every point. */
    @Test fun theTruePeakIsThatOfEveryPointInterpolated() {
        for (rate in listOf(22_050, 44_100, 96_000)) for (seed in 1..6) {
            val random = java.util.Random(seed.toLong())
            val frames = rate / 2
            // Swells and dies away, so the peak so far is passed again and again.
            val audio = FloatArray(frames * 2) { i ->
                val swell = 0.05 + 0.6 * kotlin.math.abs(kotlin.math.sin(i * seed / 9_000.0)) * i / (frames * 2)
                (swell * random.nextGaussian()).toFloat().coerceIn(-1f, 1f)
            }
            val factor = LoudnessMeter.oversampling(rate)
            val taps = LoudnessMeter.interpolator(factor)
            var peak = 0.0
            for (ch in 0..1) for (n in 0 until frames) {
                fun at(i: Int) = if (i < 0) 0.0 else audio[i * 2 + ch].toDouble()
                peak = maxOf(peak, kotlin.math.abs(at(n)))
                for (p in 0 until factor) peak = maxOf(peak, kotlin.math.abs((0 until taps.size / factor).sumOf { taps[p + it * factor] * at(n - it) }))
            }
            val meter = LoudnessMeter(2, rate).apply { feed(audio) }
            assertEquals("$rate Hz, $seed", 20 * kotlin.math.log10(peak), meter.result()!!.truePeakDb, 1e-9)
        }
    }
}
