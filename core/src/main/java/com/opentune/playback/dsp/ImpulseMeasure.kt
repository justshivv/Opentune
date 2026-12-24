package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What one impulse response measured: how long the room rings, whole
 * and in three bands, in seconds to fall 60 dB. A band is null when
 * the response never fell far enough to say honestly — too short, too
 * quiet, or still ringing when the capture ended — rather than a
 * number extrapolated from almost nothing. [curveDb] is the whole
 * response's decay curve, [ImpulseMeasure.CURVE_POINTS] readings from
 * 0 dB at the start down to wherever it reached, for drawing the
 * decay exactly as measured instead of as a preset claims.
 */
class DecayReport(
    val wholeSeconds: Float?,
    val bassSeconds: Float?,
    val midSeconds: Float?,
    val trebleSeconds: Float?,
    val curveDb: FloatArray,
)

/**
 * Offline measurement of our own rooms: render an impulse through the
 * engine, then read the decay back with Schroeder's method — square
 * the response, integrate it backwards from the end, and the slope of
 * that curve in decibels is the decay, free of the flutter a single
 * sample's level would show. The slope is fitted between -5 dB and
 * -35 dB (the standard T30 range, clear of the direct sound at the
 * top and the noise floor at the bottom); when the capture only
 * reaches -25 dB the fit uses -5 to -25 and still reports the full
 * 60 dB time. Below that, the honest answer is null.
 *
 * Bands are split with two cascaded second-order sections each —
 * bass under 250 Hz, treble over 4 kHz, mid between — so a preset
 * whose bass rings twice as long as its treble says so in numbers.
 *
 * This runs offline (tests, the gallery picture, preset tuning),
 * never on the audio thread: it allocates freely but boundedly, at
 * most [MAX_SECONDS] of response, and a non-finite sample counts as
 * silence so one bad value cannot poison the integral.
 */
object ImpulseMeasure {
    const val CURVE_POINTS = 128

    /** Captures longer than this are measured on their first seconds only. */
    const val MAX_SECONDS = 12

    private const val BASS_HZ = 250.0
    private const val TREBLE_HZ = 4_000.0

    /** Measures a mono impulse response. */
    fun measure(
        response: FloatArray,
        sampleRate: Int,
    ): DecayReport {
        if (sampleRate <= 0 || response.isEmpty()) return emptyReport()
        val n = minOf(response.size, MAX_SECONDS * sampleRate)
        val whole = schroederDb(response, n)
        return DecayReport(
            wholeSeconds = rt60(whole, sampleRate),
            bassSeconds = bandRt60(response, n, sampleRate, Band.BASS),
            midSeconds = bandRt60(response, n, sampleRate, Band.MID),
            trebleSeconds = bandRt60(response, n, sampleRate, Band.TREBLE),
            curveDb = sampleCurve(whole),
        )
    }

    /**
     * Measures a stereo response on the two channels' energy together,
     * which is how the room is heard: a tail that rings longer in one
     * ear still rings.
     */
    fun measure(
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int,
    ): DecayReport {
        if (sampleRate <= 0) return emptyReport()
        val n = minOf(left.size, right.size, MAX_SECONDS * sampleRate)
        if (n <= 0) return emptyReport()
        // Energy-summed mono for the whole curve; each band filters the
        // channels apart and sums their energies, so a band present in
        // one ear only is not cancelled by the other.
        val mono = FloatArray(n) { i -> (finite(left[i]) + finite(right[i])) * 0.5f }
        val whole = schroederDb(mono, n)
        return DecayReport(
            wholeSeconds = rt60(whole, sampleRate),
            bassSeconds = stereoBandRt60(left, right, n, sampleRate, Band.BASS),
            midSeconds = stereoBandRt60(left, right, n, sampleRate, Band.MID),
            trebleSeconds = stereoBandRt60(left, right, n, sampleRate, Band.TREBLE),
            curveDb = sampleCurve(whole),
        )
    }

    /**
     * Renders [params] answering a single impulse, [seconds] long, as
     * interleaved stereo. Unplaced (reverb) the direct sound is that
     * one first sample, so it is removed and what remains is purely
     * the room's answer; placed, the direct sound is spread by the
     * ear cues over the first milliseconds and stays in, so a placed
     * measurement reads a little shorter than the tail alone — the
     * number is the room as heard, direct included.
     *
     * Integration point: this drives the current [RoomSim] through its
     * [RoomParams] entry. When the tail engine behind that entry is
     * replaced, this render — and every test and picture built on it —
     * measures the new tail with no change here, which is the point:
     * the measurement outlives the engine it measures.
     */
    fun renderRoomImpulse(
        params: RoomParams,
        sampleRate: Int,
        seconds: Float,
    ): FloatArray {
        // The rate is judged before anything is sized by it: a
        // negative rate would otherwise size the answer negative
        // and throw, instead of answering empty like the measures.
        if (sampleRate <= 0 || !seconds.isFinite()) return FloatArray(0)
        val frames = (seconds.coerceIn(0.1f, MAX_SECONDS.toFloat()) * sampleRate).toInt()
        val out = FloatArray(frames * 2)
        val room = RoomSim(sampleRate)
        val frame = FloatArray(2)
        for (i in 0 until frames) {
            frame[0] = if (i == 0) 1f else 0f
            frame[1] = frame[0]
            room.process(frame, params)
            out[i * 2] = frame[0]
            out[i * 2 + 1] = frame[1]
        }
        if (!params.placed && frames > 0) {
            out[0] = 0f
            out[1] = 0f
        }
        return out
    }

    /** Measures what [renderRoomImpulse] rendered. */
    fun measureRoom(
        params: RoomParams,
        sampleRate: Int,
        seconds: Float,
    ): DecayReport {
        val interleaved = renderRoomImpulse(params, sampleRate, seconds)
        val frames = interleaved.size / 2
        val left = FloatArray(frames) { interleaved[it * 2] }
        val right = FloatArray(frames) { interleaved[it * 2 + 1] }
        return measure(left, right, sampleRate)
    }

    private enum class Band { BASS, MID, TREBLE }

    private fun emptyReport() = DecayReport(null, null, null, null, FloatArray(CURVE_POINTS))

    private fun finite(x: Float): Float = if (x.isFinite()) x else 0f

    /**
     * Schroeder curve in dB, one value per sample, 0 dB at its peak.
     * The backwards integral of squared samples; the peak is wherever
     * the energy starts, so a little silence before the impulse does
     * not shift the reading.
     */
    private fun schroederDb(
        response: FloatArray,
        n: Int,
    ): DoubleArray {
        val curve = DoubleArray(n)
        var energy = 0.0
        for (i in n - 1 downTo 0) {
            val x = finite(response[i]).toDouble()
            energy += x * x
            curve[i] = energy
        }
        if (energy <= 0.0) return DoubleArray(n) { Double.NEGATIVE_INFINITY }
        val peak = curve.max()
        for (i in 0 until n) {
            curve[i] = if (curve[i] > 0.0) 10.0 * log10(curve[i] / peak) else -120.0
        }
        return curve
    }

    /**
     * The 60 dB decay time from a Schroeder curve: least-squares slope
     * between the -5 dB crossing and the -35 dB crossing (or -25 when
     * that is all the capture reached), extended to 60 dB. Null when
     * even -25 dB was never reached or the slope is not a decay.
     */
    private fun rt60(
        curveDb: DoubleArray,
        sampleRate: Int,
    ): Float? {
        val start = crossing(curveDb, -5.0) ?: return null
        // A capture cut short while still ringing forces the curve to
        // plunge at its very end, because the backwards integral runs
        // out of samples — that plunge is the scissors, not the room.
        // A crossing in the last stretch of the capture is therefore
        // not believed; the narrower range is tried, then null.
        val believable = (curveDb.size * 0.85).toInt()
        val end =
            crossing(curveDb, -35.0)?.takeIf { it <= believable }
                ?: crossing(curveDb, -25.0)?.takeIf { it <= believable }
                ?: return null
        if (end <= start) return null
        // Fit on a bounded stride: a few thousand points say the slope
        // as well as half a million, and this stays cheap offline.
        val stride = maxOf(1, (end - start) / 4096)
        var count = 0.0
        var sumT = 0.0
        var sumDb = 0.0
        var sumTT = 0.0
        var sumTDb = 0.0
        var i = start
        while (i <= end) {
            val t = i.toDouble() / sampleRate
            val db = curveDb[i]
            count += 1.0
            sumT += t
            sumDb += db
            sumTT += t * t
            sumTDb += t * db
            i += stride
        }
        val denom = count * sumTT - sumT * sumT
        if (denom <= 0.0) return null
        val slope = (count * sumTDb - sumT * sumDb) / denom
        if (slope >= -1.0) return null
        return (-60.0 / slope).toFloat()
    }

    /** First index at or below [levelDb], or null if never reached. */
    private fun crossing(
        curveDb: DoubleArray,
        levelDb: Double,
    ): Int? {
        for (i in curveDb.indices) {
            if (curveDb[i] <= levelDb) return i
        }
        return null
    }

    private fun sampleCurve(curveDb: DoubleArray): FloatArray {
        val out = FloatArray(CURVE_POINTS)
        if (curveDb.isEmpty()) return out
        for (p in 0 until CURVE_POINTS) {
            val at = (p.toLong() * (curveDb.size - 1) / (CURVE_POINTS - 1)).toInt()
            val db = curveDb[at]
            out[p] = if (db.isFinite()) db.coerceAtLeast(-90.0).toFloat() else -90f
        }
        return out
    }

    private fun bandRt60(
        response: FloatArray,
        n: Int,
        sampleRate: Int,
        band: Band,
    ): Float? {
        val filtered = filterBand(response, n, sampleRate, band)
        return rt60(schroederDb(filtered, n), sampleRate)
    }

    private fun stereoBandRt60(
        left: FloatArray,
        right: FloatArray,
        n: Int,
        sampleRate: Int,
        band: Band,
    ): Float? {
        val l = filterBand(left, n, sampleRate, band)
        val r = filterBand(right, n, sampleRate, band)
        // Schroeder on summed energy: square-add the channels into one
        // energy trace by way of a root-sum signal, whose square is
        // exactly the two energies together.
        val summed = FloatArray(n) { i -> sqrt(l[i] * l[i] + r[i] * r[i]) }
        return rt60(schroederDb(summed, n), sampleRate)
    }

    /**
     * One band of the response, two cascaded sections for a slope the
     * neighbouring band's decay cannot leak through. A band whose edge
     * sits past what the sample rate can hold measures nothing.
     */
    private fun filterBand(
        response: FloatArray,
        n: Int,
        sampleRate: Int,
        band: Band,
    ): FloatArray {
        val fs = sampleRate.toDouble()
        val sections =
            when (band) {
                Band.BASS -> {
                    listOf(
                        Section.lowPass(fs, BASS_HZ),
                        Section.lowPass(fs, BASS_HZ),
                    )
                }

                Band.TREBLE -> {
                    if (TREBLE_HZ < fs * 0.45) {
                        listOf(
                            Section.highPass(fs, TREBLE_HZ),
                            Section.highPass(fs, TREBLE_HZ),
                        )
                    } else {
                        return FloatArray(n)
                    }
                }

                Band.MID -> {
                    listOf(
                        Section.highPass(fs, BASS_HZ),
                        Section.highPass(fs, BASS_HZ),
                        Section.lowPass(fs, TREBLE_HZ),
                        Section.lowPass(fs, TREBLE_HZ),
                    )
                }
            }
        val out = FloatArray(n)
        for (i in 0 until n) {
            var x = finite(response[i]).toDouble()
            for (section in sections) x = section.process(x)
            out[i] = x.toFloat()
        }
        return out
    }

    /** One second-order section, Butterworth Q, transposed direct form II. */
    private class Section(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun process(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y
        }

        companion object {
            private const val Q = 0.70710678

            fun lowPass(
                sampleRate: Double,
                freq: Double,
            ): Section {
                val w0 = 2 * PI * freq / sampleRate
                val alpha = sin(w0) / (2 * Q)
                val cw = cos(w0)
                val a0 = 1 + alpha
                return Section(
                    (1 - cw) / 2 / a0,
                    (1 - cw) / a0,
                    (1 - cw) / 2 / a0,
                    -2 * cw / a0,
                    (1 - alpha) / a0,
                )
            }

            fun highPass(
                sampleRate: Double,
                freq: Double,
            ): Section {
                val w0 = 2 * PI * freq / sampleRate
                val cw = cos(w0)
                val alpha = sin(w0) / (2 * Q)
                val a0 = 1 + alpha
                return Section(
                    (1 + cw) / 2 / a0,
                    -(1 + cw) / a0,
                    (1 + cw) / 2 / a0,
                    -2 * cw / a0,
                    (1 - alpha) / a0,
                )
            }
        }
    }
}
