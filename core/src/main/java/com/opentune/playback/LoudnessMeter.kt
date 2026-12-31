package com.opentune.playback

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * ITU-R BS.1770 loudness of a whole recording, fed as it's decoded: K-weighted,
 * gated integrated loudness in LUFS, and the true peak in dBTP, read from the
 * signal oversampled so a peak between two samples counts. Memory stays small
 * whatever the length: one figure per 100 ms, and a few samples of history.
 */
class LoudnessMeter(private val channels: Int, private val sampleRateHz: Int) {

    /** Integrated loudness in LUFS, true peak in dBTP, and the audio's length in seconds. */
    data class Result(val integratedLufs: Double, val truePeakDb: Double, val seconds: Double)

    init {
        require(channels > 0 && sampleRateHz > 0)
    }

    private val shelf = Biquad.shelf(sampleRateHz)
    private val highPass = Biquad.highPass(sampleRateHz)
    // Per-channel filter state: x1, x2, y1, y2 for each of the two stages.
    private val state = Array(channels) { DoubleArray(8) }
    private val weights = DoubleArray(channels) { channelWeight(channels, it) }

    private val stepFrames = (sampleRateHz / 10).coerceAtLeast(1)
    private var stepEnergy = 0.0
    private var stepFill = 0
    private val steps = ArrayList<Double>()
    private var frames = 0L

    private val factor = oversampling(sampleRateHz)
    private val taps = interpolator(factor)
    private val tapsPerPhase = taps.size / factor
    /** Each phase's taps, oldest sample first, as they meet the samples in [history]. */
    private val phases = Array(factor) { p -> DoubleArray(tapsPerPhase) { taps[p + (tapsPerPhase - 1 - it) * factor] } }
    /** The most an interpolated point can rise above the loudest of the samples it's made from. */
    private val reach = phases.maxOf { phase -> phase.sumOf { abs(it) } } * (1 + 1e-9)
    /** The last samples, each written twice so they can be read in a row wherever the newest stands. */
    private val history = Array(channels) { DoubleArray(tapsPerPhase * 2) }
    /** How many more samples of each channel can still raise the peak (see [truePeak]). */
    private val near = IntArray(channels)
    private var historyAt = 0
    private var peak = 0.0
    /** Samples still to come before points between them can be read: after a [breakHere], the ones around them aren't neighbours. */
    private var settling = 0

    /**
     * What's fed next doesn't follow on from what was fed last (a seek): it starts clean. Run
     * together, the jump between the two would read as a peak neither has.
     */
    fun breakHere() {
        state.forEach { it.fill(0.0) }
        history.forEach { it.fill(0.0) }
        near.fill(0)
        settling = tapsPerPhase - 1
    }

    /** Feeds [count] interleaved frames from [samples] (-1..1), starting at [offset]. */
    fun feed(samples: FloatArray, offset: Int = 0, count: Int = (samples.size - offset) / channels) {
        var at = offset
        repeat(count) {
            var energy = 0.0
            historyAt = if (historyAt + 1 == tapsPerPhase) 0 else historyAt + 1
            for (ch in 0 until channels) {
                val x = samples[at + ch].toDouble()
                val s = state[ch]
                val y = shelf.b0 * x + shelf.b1 * s[0] + shelf.b2 * s[1] - shelf.a1 * s[2] - shelf.a2 * s[3]
                s[1] = s[0]; s[0] = x; s[3] = s[2]; s[2] = y
                val v = highPass.b0 * y + highPass.b1 * s[4] + highPass.b2 * s[5] - highPass.a1 * s[6] - highPass.a2 * s[7]
                s[5] = s[4]; s[4] = y; s[7] = s[6]; s[6] = v
                energy += weights[ch] * v * v
                truePeak(ch, x)
            }
            if (settling > 0) settling--
            at += channels
            stepEnergy += energy
            if (++stepFill == stepFrames) {
                steps += stepEnergy / stepFrames
                stepEnergy = 0.0
                stepFill = 0
            }
            frames++
        }
    }

    /**
     * Takes in [channel]'s newest sample [x] and checks it and the points interpolated before it
     * for the peak. The filter's length is even, so no interpolated point falls on a sample itself:
     * the sample is checked on its own, or the peak could read lower than the file's own highest
     * sample. Points are only worked out while a sample loud enough to lift one of them past the
     * peak so far is among those they're made from: the same figure for an eighth of the work, and
     * this is run over every downloaded song.
     */
    private fun truePeak(channel: Int, x: Double) {
        val h = history[channel]
        h[historyAt] = x
        h[historyAt + tapsPerPhase] = x
        val sample = abs(x)
        if (sample > peak) peak = sample
        if (factor == 1) return
        if (sample * reach > peak) near[channel] = tapsPerPhase
        if (near[channel] == 0) return
        near[channel]--
        if (settling > 0) return
        val oldest = historyAt + 1
        for (phase in phases) {
            var sum = 0.0
            for (k in phase.indices) sum += phase[k] * h[oldest + k]
            val v = abs(sum); if (v > peak) peak = v
        }
    }

    /** The measurement so far, or null for silence or less than a gating block of audio. */
    fun result(): Result? {
        // 400 ms blocks overlapping by 75%: four 100 ms steps each.
        if (steps.size < 4) return null
        val blocks = DoubleArray(steps.size - 3) { (steps[it] + steps[it + 1] + steps[it + 2] + steps[it + 3]) / 4 }
        val absolute = blocks.filter { it > 0 && lufs(it) > ABSOLUTE_GATE_LUFS }
        if (absolute.isEmpty()) return null
        val relativeGate = lufs(absolute.average()) - RELATIVE_GATE_LU
        val gated = absolute.filter { lufs(it) > relativeGate }
        if (gated.isEmpty()) return null
        val truePeakDb = if (peak > 0) 20 * log10(peak) else -120.0
        return Result(lufs(gated.average()), truePeakDb, frames.toDouble() / sampleRateHz)
    }

    internal class Biquad(val b0: Double, val b1: Double, val b2: Double, val a1: Double, val a2: Double) {
        companion object {
            /** BS.1770's high-shelf pre-filter, for any sample rate. */
            fun shelf(rate: Int): Biquad {
                val k = tan(PI * 1681.974450955533 / rate)
                val q = 0.7071752369554196
                val vh = 10.0.pow(3.999843853973347 / 20)
                val vb = vh.pow(0.4996667741545416)
                val a0 = 1 + k / q + k * k
                return Biquad((vh + vb * k / q + k * k) / a0, 2 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0,
                    2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
            }

            /** BS.1770's RLB high-pass, for any sample rate. */
            fun highPass(rate: Int): Biquad {
                val k = tan(PI * 38.13547087602444 / rate)
                val q = 0.5003270373238773
                val a0 = 1 + k / q + k * k
                return Biquad(1.0, -2.0, 1.0, 2 * (k * k - 1) / a0, (1 - k / q + k * k) / a0)
            }
        }
    }

    companion object {
        const val ABSOLUTE_GATE_LUFS = -70.0
        const val RELATIVE_GATE_LU = 10.0

        private fun lufs(meanSquare: Double) = -0.691 + 10 * log10(meanSquare)

        /**
         * BS.1770's channel weights: surrounds count 1.41, the LFE not at all (5.1 in Android's
         * order; 7.1 likewise, its four surrounds at 1.41). A mono file plays on both speakers, so it counts as the two identical channels
         * heard (EBU Tech 3341's dual mono): measured as one, it read 3 dB quiet and was lifted 3 dB too far.
         */
        internal fun channelWeight(channels: Int, channel: Int): Double = when {
            channels == 1 -> 2.0
            (channels == 6 || channels == 8) && channel == 3 -> 0.0
            (channels == 6 || channels == 8) && channel >= 4 -> 1.41
            else -> 1.0
        }

        /**
         * How far to oversample for the true peak: 4x at 44.1 and 48 kHz and 2x at 88.2 and 96 kHz,
         * as BS.1770 asks 4x at 48 kHz. That is 176.4 kHz or more; 44.1 kHz material doesn't reach 192.
         * Lower rates go as far as it takes to get there too: 8x at 22.05 kHz.
         */
        internal fun oversampling(rate: Int): Int = when {
            rate >= 176_400 -> 1
            rate >= 88_200 -> 2
            rate >= 44_100 -> 4
            else -> (176_400 + rate - 1) / rate
        }

        /**
         * A windowed-sinc interpolator for [factor]x oversampling, 12 taps per phase, each phase
         * passing DC at unity: tap n of phase p sits at n * factor + p.
         */
        internal fun interpolator(factor: Int): DoubleArray {
            if (factor == 1) return doubleArrayOf(1.0)
            val perPhase = 12
            val length = perPhase * factor
            val centre = (length - 1) / 2.0
            val taps = DoubleArray(length) { n ->
                val t = (n - centre) / factor
                val sinc = if (abs(t) < 1e-12) 1.0 else sin(PI * t) / (PI * t)
                // Blackman window over the whole filter.
                val w = 0.42 - 0.5 * cos(2 * PI * n / (length - 1)) + 0.08 * cos(4 * PI * n / (length - 1))
                sinc * w
            }
            for (phase in 0 until factor) {
                var sum = 0.0
                var n = phase; while (n < length) { sum += taps[n]; n += factor }
                n = phase; while (n < length) { taps[n] /= sum; n += factor }
            }
            return taps
        }
    }
}
