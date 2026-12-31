package com.opentune.playback

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Is this lossless file really lossless? A lossy encode leaves a cliff in
 * the spectrum where its low-pass filter cut everything above, and
 * re-encoding that as FLAC cannot bring the missing top back. This reads
 * decoded PCM, averages the spectrum over windows, and finds where the
 * music actually ends: near the format's ceiling is clean, a cliff at
 * 16 kHz or below is an upscaled lossy file wearing a FLAC coat.
 *
 * Pure math on samples, so it is testable without a decoder; the caller
 * feeds it PCM from the playing or downloaded file.
 */
object SpectralCheck {

    enum class Grade { CLEAN, SUSPECT, UPSCALED, INCONCLUSIVE }

    data class Report(val grade: Grade, val cutoffHz: Int, val sampleRateHz: Int)

    private const val WINDOW = 8192

    /** [samples] mono PCM in -1..1 at [sampleRateHz]. */
    fun analyze(samples: FloatArray, sampleRateHz: Int): Report {
        if (sampleRateHz <= 0 || samples.size < WINDOW) return Report(Grade.INCONCLUSIVE, 0, sampleRateHz)
        val bins = WINDOW / 2
        val spectrum = DoubleArray(bins)
        var windows = 0
        var start = 0
        while (start + WINDOW <= samples.size) {
            val re = DoubleArray(WINDOW)
            val im = DoubleArray(WINDOW)
            for (i in 0 until WINDOW) {
                val hann = 0.5 - 0.5 * cos(2 * PI * i / (WINDOW - 1))
                re[i] = samples[start + i] * hann
            }
            fft(re, im)
            for (bin in 0 until bins) spectrum[bin] += sqrt(re[bin] * re[bin] + im[bin] * im[bin])
            windows++
            start += WINDOW / 2
        }
        if (windows == 0) return Report(Grade.INCONCLUSIVE, 0, sampleRateHz)
        // Level in dB per bin, relative to the loudest bin above 100 Hz.
        val binHz = sampleRateHz.toDouble() / WINDOW
        val firstBin = (100 / binHz).toInt().coerceAtLeast(1)
        var peak = 0.0
        for (bin in firstBin until bins) if (spectrum[bin] > peak) peak = spectrum[bin]
        if (peak <= 0.0) return Report(Grade.INCONCLUSIVE, 0, sampleRateHz)
        // The cutoff: highest frequency whose smoothed level stays within
        // 60 dB of the peak. Smoothing over ~500 Hz keeps one stray bin
        // from claiming the top octave.
        val smooth = (500 / binHz).toInt().coerceAtLeast(1)
        var cutoffBin = firstBin
        for (bin in firstBin until bins) {
            var sum = 0.0
            var count = 0
            for (b in bin until minOf(bins, bin + smooth)) { sum += spectrum[b]; count++ }
            val levelDb = 20 * log10((sum / count) / peak)
            if (levelDb > -60) cutoffBin = bin
        }
        val cutoffHz = (cutoffBin * binHz).toInt()
        val ceiling = sampleRateHz / 2
        val grade = when {
            cutoffHz >= ceiling * 0.86 -> Grade.CLEAN
            cutoffHz >= 17_000 -> Grade.SUSPECT
            cutoffHz >= 8_000 -> Grade.UPSCALED
            else -> Grade.INCONCLUSIVE
        }
        return Report(grade, cutoffHz, sampleRateHz)
    }

    /** In-place iterative radix-2 FFT; sizes are powers of two. */
    private fun fft(re: DoubleArray, im: DoubleArray) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
            j = j xor bit
            if (i < j) {
                var tmp = re[i]; re[i] = re[j]; re[j] = tmp
                tmp = im[i]; im[i] = im[j]; im[j] = tmp
            }
        }
        var length = 2
        while (length <= n) {
            val angle = -2 * PI / length
            val wr = cos(angle)
            val wi = sin(angle)
            for (i in 0 until n step length) {
                var cwr = 1.0
                var cwi = 0.0
                for (k in 0 until length / 2) {
                    val ur = re[i + k]
                    val ui = im[i + k]
                    val vr = re[i + k + length / 2] * cwr - im[i + k + length / 2] * cwi
                    val vi = re[i + k + length / 2] * cwi + im[i + k + length / 2] * cwr
                    re[i + k] = ur + vr; im[i + k] = ui + vi
                    re[i + k + length / 2] = ur - vr; im[i + k + length / 2] = ui - vi
                    val next = cwr * wr - cwi * wi
                    cwi = cwr * wi + cwi * wr
                    cwr = next
                }
            }
            length = length shl 1
        }
    }
}
