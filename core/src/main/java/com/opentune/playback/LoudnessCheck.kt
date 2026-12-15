package com.opentune.playback

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * How loud a track really is, the EBU R128 way Mornye's ReplayGain service
 * measures it: K-weighted, gated integrated loudness in LUFS, and the gain
 * that brings it to the -14 LUFS streaming reference. Pure math on decoded
 * PCM; the caller feeds samples and applies or embeds the gain.
 *
 * K-weighting here is the standard two-stage shelf + high-pass pair at
 * 48 kHz coefficients, scaled for other rates by running the same filters
 * (close enough for a gain tag; the gate does the heavy lifting).
 */
object LoudnessCheck {

    data class Report(val integratedLufs: Double, val trackGainDb: Double, val peakDb: Double)

    const val REFERENCE_LUFS = -14.0

    /** [samples] interleaved PCM in -1..1. */
    fun analyze(samples: FloatArray, channels: Int, sampleRateHz: Int): Report? {
        if (channels <= 0 || sampleRateHz <= 0 || samples.size < sampleRateHz) return null
        val frames = samples.size / channels
        // K-weighting filters (BS.1770 pre-filter + RLB high-pass), per channel state.
        val preB = doubleArrayOf(1.53512485958697, -2.69169618940638, 1.19839281085285)
        val preA = doubleArrayOf(1.0, -1.69065929318241, 0.73248077421585)
        val rlbB = doubleArrayOf(1.0, -2.0, 1.0)
        val rlbA = doubleArrayOf(1.0, -1.99004745483398, 0.99007225036621)
        val weighted = DoubleArray(frames)
        var peak = 0.0
        for (ch in 0 until channels) {
            var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
            var u1 = 0.0; var u2 = 0.0; var v1 = 0.0; var v2 = 0.0
            for (frame in 0 until frames) {
                val x = samples[frame * channels + ch].toDouble()
                if (kotlin.math.abs(x) > peak) peak = kotlin.math.abs(x)
                val y = preB[0] * x + preB[1] * x1 + preB[2] * x2 - preA[1] * y1 - preA[2] * y2
                x2 = x1; x1 = x; y2 = y1; y1 = y
                val v = rlbB[0] * y + rlbB[1] * u1 + rlbB[2] * u2 - rlbA[1] * v1 - rlbA[2] * v2
                u2 = u1; u1 = y; v2 = v1; v1 = v
                weighted[frame] += v * v
            }
        }
        // 400 ms blocks, 75% overlap; absolute gate -70 LUFS, relative -10 LU.
        val block = sampleRateHz * 4 / 10
        val hop = block / 4
        val blockLoudness = ArrayList<Double>()
        var start = 0
        while (start + block <= frames) {
            var sum = 0.0
            for (i in start until start + block) sum += weighted[i]
            val mean = sum / block
            if (mean > 0) blockLoudness += -0.691 + 10 * log10(mean)
            start += hop
        }
        val absolute = blockLoudness.filter { it > -70 }
        if (absolute.isEmpty()) return null
        val ungated = -0.691 + 10 * log10(absolute.map { 10.0.pow((it + 0.691) / 10) }.average())
        val gated = absolute.filter { it > ungated - 10 }
        if (gated.isEmpty()) return null
        val integrated = -0.691 + 10 * log10(gated.map { 10.0.pow((it + 0.691) / 10) }.average())
        val peakDb = if (peak > 0) 20 * log10(peak) else -120.0
        // Gain to reference, never pushing the peak past -1 dB.
        val gain = minOf(REFERENCE_LUFS - integrated, -1.0 - peakDb)
        return Report(integrated, gain, peakDb)
    }

    /** The ReplayGain tag value, e.g. "-6.23 dB". */
    fun gainTag(report: Report): String = String.format(java.util.Locale.ROOT, "%.2f dB", report.trackGainDb)

    internal fun rmsDb(samples: FloatArray): Double {
        if (samples.isEmpty()) return -120.0
        var sum = 0.0
        for (v in samples) sum += v.toDouble() * v
        return 20 * log10(sqrt(sum / samples.size))
    }
}
