package com.opentune.playback

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * The same song from two sources, lined up and measured against each
 * other: where one starts against the other, how alike they are once
 * aligned and level-matched, and how much signal the difference carries.
 * A lossless file against its lossy twin reads as a deep null with the
 * missing top in the residue; two identical files null to silence.
 *
 * Pure math on mono PCM at one shared rate; decoding is the caller's job.
 */
object AudioCompare {

    data class Report(
        /** Samples B starts after A; negative when B starts first. */
        val offsetSamples: Int,
        /** 1.0 identical, 0 unrelated, after alignment and gain match. */
        val correlation: Double,
        /** Level of A minus B, dB below A. Deeper is more alike. */
        val nullDepthDb: Double,
        /** Gain applied to B to match A's level, dB. */
        val gainMatchDb: Double,
    )

    private const val ENVELOPE_HOP = 256

    fun compare(a: FloatArray, b: FloatArray, maxOffsetSamples: Int): Report? {
        if (a.size < 4096 || b.size < 4096) return null
        val offset = align(a, b, maxOffsetSamples) ?: return null
        // Overlap region in A's coordinates.
        val startA = maxOf(0, offset)
        val startB = maxOf(0, -offset)
        val length = minOf(a.size - startA, b.size - startB)
        if (length < 4096) return null
        var sumA = 0.0; var sumB = 0.0; var sumAB = 0.0
        for (i in 0 until length) {
            val x = a[startA + i].toDouble()
            val y = b[startB + i].toDouble()
            sumA += x * x; sumB += y * y; sumAB += x * y
        }
        if (sumA <= 0 || sumB <= 0) return null
        val correlation = sumAB / sqrt(sumA * sumB)
        val gain = sqrt(sumA / sumB)
        var diff = 0.0
        for (i in 0 until length) {
            val d = a[startA + i] - gain * b[startB + i]
            diff += d * d
        }
        val nullDepth = if (diff > 0) 10 * log10(sumA / diff) else 120.0
        return Report(offset, correlation, nullDepth, 20 * log10(gain))
    }

    /**
     * Coarse alignment on energy envelopes, then a sample-exact refine
     * around the winner. Bounded by [maxOffsetSamples] either way.
     */
    internal fun align(a: FloatArray, b: FloatArray, maxOffsetSamples: Int): Int? {
        val envA = envelope(a)
        val envB = envelope(b)
        val maxLag = (maxOffsetSamples / ENVELOPE_HOP).coerceAtLeast(1)
        var bestLag = 0
        var bestScore = Double.NEGATIVE_INFINITY
        for (lag in -maxLag..maxLag) {
            var score = 0.0
            var energyA = 0.0
            var energyB = 0.0
            var count = 0
            for (i in envA.indices) {
                val j = i - lag
                if (j in envB.indices) {
                    score += envA[i] * envB[j]
                    energyA += envA[i] * envA[i]
                    energyB += envB[j] * envB[j]
                    count++
                }
            }
            // Normalised, and only where most of the song overlaps: a raw
            // mean rewards huge lags where a loud second lines up alone.
            if (count < envA.size / 2 || energyA <= 0 || energyB <= 0) continue
            val normalised = score / sqrt(energyA * energyB)
            if (normalised > bestScore) { bestScore = normalised; bestLag = lag }
        }
        // Refine sample-exact within two envelope hops of the coarse winner.
        val coarse = bestLag * ENVELOPE_HOP
        var bestOffset = coarse
        var bestExact = Double.NEGATIVE_INFINITY
        val window = minOf(a.size, b.size, 48_000)
        for (offset in coarse - 2 * ENVELOPE_HOP..coarse + 2 * ENVELOPE_HOP) {
            val startA = maxOf(0, offset)
            val startB = maxOf(0, -offset)
            val length = minOf(window, a.size - startA, b.size - startB)
            if (length < 1024) continue
            var score = 0.0
            for (i in 0 until length) score += a[startA + i].toDouble() * b[startB + i]
            score /= length
            if (score > bestExact) { bestExact = score; bestOffset = offset }
        }
        return bestOffset.takeIf { abs(it) <= maxOffsetSamples + ENVELOPE_HOP }
    }

    private fun envelope(samples: FloatArray): DoubleArray {
        val frames = samples.size / ENVELOPE_HOP
        return DoubleArray(frames) { frame ->
            var energy = 0.0
            val base = frame * ENVELOPE_HOP
            for (i in 0 until ENVELOPE_HOP) {
                val v = samples[base + i].toDouble()
                energy += v * v
            }
            sqrt(energy / ENVELOPE_HOP)
        }
    }
}
