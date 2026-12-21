package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The late tail of the room, and the diffusers its early echoes pass
 * through. Sixteen feedback lines of unlike lengths, mixed into each
 * other by a Hadamard matrix so every line hears every other and the
 * tail turns diffuse instead of ringing on one note. Each line's
 * feedback is split into three bands — bass under about 220 Hz, treble
 * over about 3.8 kHz, mid between — and each band decays at its own
 * rate: the bass rings longer than the mid, the treble shorter, the
 * way real rooms hold low sound and shed high sound into their walls.
 * The room's `decay` is the mid band's RT60 in seconds; `damping`
 * stretches the bass multiplier a little and shortens the treble one.
 * Preset names and values mean what they meant on the old tail.
 *
 * A few choices keep it honest and bounded:
 *
 * - Feedback gains come from the RT60 formula per line and band, so
 *   the measured decay follows the parameter instead of drifting with
 *   line length or size. Input gain is normalised by the mid band's
 *   mean-square feedback, so a longer-ringing room does not also get
 *   louder; output taps are signed, so coherent bass cannot pile up
 *   in phase across lines the way a plain sum would let it.
 * - Each line's read point wanders slowly (a fraction of a
 *   millisecond, a different rate per line, from a fixed sine table),
 *   which breaks up the metallic repetition a fixed feedback network
 *   settles into. The wander is far too slow and shallow to hear as
 *   pitch movement.
 * - Early echoes pass through two allpass diffusers a channel before
 *   they are added, so eight discrete taps arrive smeared into the
 *   beginnings of a room instead of eight audible repeats. An allpass
 *   changes no level, only timing.
 * - A non-finite sample can neither enter nor circulate: the feed is
 *   guarded, and a line whose feedback goes non-finite is zeroed
 *   alone instead of poisoning the tail forever.
 *
 * Cost is fixed by construction: sixteen lines, fixed rings sized by
 * time (120 ms a line at any rate), no allocation after construction,
 * roughly a hundred multiply-adds a frame. Shaping recomputes gains
 * only when the room has actually moved, at the caller's block pace.
 */
internal class TailEngine(
    private val sampleRate: Int,
) {
    private val ringSize: Int = maxOf(256, sampleRate * RING_MS / 1000)
    private val lines: Array<FloatArray> = Array(LINES) { FloatArray(ringSize) }
    private var at: Int = 0

    private val delaySamples = FloatArray(LINES)
    private val gainLow = FloatArray(LINES)
    private val gainMid = FloatArray(LINES)
    private val gainHigh = FloatArray(LINES)
    private val lowState = FloatArray(LINES)
    private val highState = FloatArray(LINES)
    private val mixed = FloatArray(LINES)

    private val modPhase = FloatArray(LINES) { (it * 0.618f) % 1f }
    private val modRate = FloatArray(LINES) { (0.11f + 0.017f * it) / sampleRate }
    private val modDepth: Float = MOD_MS * sampleRate / 1000f
    private val sineTable = FloatArray(SINE_SLOTS) { sin(2.0 * PI * it / SINE_SLOTS).toFloat() }

    // Band-split one-poles, stated as frequencies so they hold at any rate.
    private val lowAlpha: Float = onePoleAlpha(LOW_HZ)
    private val highAlpha: Float = onePoleAlpha(HIGH_HZ)

    private var inputGain: Float = 0f

    /** The tail's answer for the last frame fed in, one value a side. */
    var wetLeft: Float = 0f
        private set
    var wetRight: Float = 0f
        private set

    // The early echoes' diffusers: two allpass sections a channel.
    private val diffusers: Array<Array<Allpass>> =
        Array(2) { channel ->
            Array(DIFFUSER_MS[channel].size) { i ->
                Allpass(sampleRate, DIFFUSER_MS[channel][i], DIFFUSER_GAIN)
            }
        }

    // The last shape applied, so a settled room costs no recomputation.
    private var shapedSize: Float = Float.NaN
    private var shapedDamping: Float = Float.NaN
    private var shapedDecay: Float = Float.NaN
    private var shapedTail: Float = Float.NaN

    /**
     * Shapes the tail for the room as it stands: [size] scales line
     * lengths, [decay] is the mid RT60 in seconds, [damping] spreads
     * the band multipliers, [tail] is how much of it is heard. Called
     * at block pace; a room that has not moved is skipped.
     */
    fun shape(
        size: Float,
        damping: Float,
        decay: Float,
        tail: Float,
    ) {
        val moved =
            kotlin.math.abs(size - shapedSize) +
                kotlin.math.abs(damping - shapedDamping) +
                kotlin.math.abs(decay - shapedDecay) +
                kotlin.math.abs(tail - shapedTail)
        if (moved < SHAPE_EPSILON) return
        shapedSize = size
        shapedDamping = damping
        shapedDecay = decay
        shapedTail = tail

        val damp = damping.coerceIn(0f, 1f)
        val rt60 = decay.coerceIn(0.1f, MAX_DECAY_SECONDS)
        val bassRt60 = rt60 * (1.18f + 0.25f * (1f - damp))
        val trebleRt60 = rt60 * (0.70f - 0.45f * damp)
        // Line lengths follow the room, bounded so the rings always fit.
        val scale = (0.65f + 0.35f * size).coerceAtMost(MAX_SCALE)
        var meanSquare = 0f
        for (i in 0 until LINES) {
            val seconds = LINE_MS[i] * scale / 1000f
            delaySamples[i] = seconds * sampleRate
            gainLow[i] = 10f.pow(-3f * seconds / bassRt60)
            gainMid[i] = 10f.pow(-3f * seconds / rt60)
            gainHigh[i] = 10f.pow(-3f * seconds / trebleRt60)
            meanSquare += gainMid[i] * gainMid[i] / LINES
        }
        // A longer-ringing room piles up more of itself, so what is fed
        // in is evened out by how long it will circulate: presets
        // differ in how long they ring and how much tail they carry,
        // not in a level jump nobody asked for.
        inputGain = tail * INPUT_SCALE * sqrt((1f - meanSquare).coerceAtLeast(0.05f))
    }

    /** Feeds one frame of [feed] and leaves the tail in [wetLeft]/[wetRight]. */
    fun process(feed: Float) {
        val input = if (feed.isFinite()) feed * inputGain else 0f
        var left = 0f
        var right = 0f
        for (i in 0 until LINES) {
            modPhase[i] += modRate[i]
            if (modPhase[i] >= 1f) modPhase[i] -= 1f
            val wander = sineTable[(modPhase[i] * SINE_SLOTS).toInt() and (SINE_SLOTS - 1)]
            val read = readLine(i, delaySamples[i] + wander * modDepth)
            lowState[i] += lowAlpha * (read - lowState[i])
            highState[i] += highAlpha * (read - highState[i])
            val low = lowState[i]
            val high = read - highState[i]
            val mid = read - low - high
            var value = low * gainLow[i] + mid * gainMid[i] + high * gainHigh[i]
            if (!value.isFinite()) {
                value = 0f
                lowState[i] = 0f
                highState[i] = 0f
            }
            mixed[i] = value
            val signed = OUTPUT_SIGNS[i] * value
            if (i % 2 == 0) left += signed else right += signed
        }
        wetLeft = left * OUTPUT_GAIN
        wetRight = right * OUTPUT_GAIN

        hadamard(mixed)
        for (i in 0 until LINES) {
            lines[i][at] = INPUT_SIGNS[i] * input + mixed[i] * MIX_SCALE
        }
        at = (at + 1) % ringSize
    }

    /** One channel's early echoes, smeared by its allpass diffusers. */
    fun diffuse(
        channel: Int,
        x: Float,
    ): Float {
        var y = if (x.isFinite()) x else 0f
        for (section in diffusers[channel]) y = section.process(y)
        return y
    }

    fun reset() {
        lines.forEach { it.fill(0f) }
        lowState.fill(0f)
        highState.fill(0f)
        wetLeft = 0f
        wetRight = 0f
        diffusers.forEach { channel -> channel.forEach { it.reset() } }
    }

    /** One line [delay] samples back, read between samples so nothing clicks. */
    private fun readLine(
        line: Int,
        delay: Float,
    ): Float {
        val ring = lines[line]
        val whole = delay.toInt().coerceIn(0, ringSize - 2)
        val frac = delay - whole
        val a = ring[(at - whole + ringSize) % ringSize]
        val b = ring[(at - whole - 1 + ringSize) % ringSize]
        return a + (b - a) * frac
    }

    private fun onePoleAlpha(freqHz: Float): Float = (1.0 - exp(-2.0 * PI * freqHz / sampleRate.coerceAtLeast(1))).toFloat()

    private companion object {
        const val LINES = 16
        const val RING_MS = 120
        const val MAX_SCALE = 1.35f
        const val MAX_DECAY_SECONDS = 12f
        const val LOW_HZ = 220f
        const val HIGH_HZ = 3_800f
        const val MOD_MS = 0.12f
        const val SINE_SLOTS = 1024
        const val SHAPE_EPSILON = 1e-4f

        /** Unlike lengths, so no two lines share a pattern. */
        val LINE_MS =
            floatArrayOf(
                19.1f,
                23.7f,
                27.3f,
                31.9f,
                35.3f,
                39.7f,
                43.1f,
                47.9f,
                51.7f,
                55.3f,
                59.9f,
                63.7f,
                67.3f,
                71.9f,
                76.7f,
                81.3f,
            )

        /** Signed injection and taps, so coherent bass cannot pile up in phase. */
        val INPUT_SIGNS =
            floatArrayOf(
                1f,
                -1f,
                1f,
                1f,
                -1f,
                1f,
                -1f,
                -1f,
                1f,
                -1f,
                -1f,
                1f,
                -1f,
                -1f,
                1f,
                1f,
            )
        val OUTPUT_SIGNS =
            floatArrayOf(
                1f,
                1f,
                -1f,
                1f,
                -1f,
                -1f,
                1f,
                -1f,
                1f,
                -1f,
                1f,
                -1f,
                -1f,
                1f,
                -1f,
                1f,
            )

        /** 1/sqrt(16): the Hadamard mix preserves energy across the lines. */
        const val MIX_SCALE = 0.25f

        /**
         * Input and output level, tuned together so the presets ring at
         * the level they rang at on the old six-line tail: simulated
         * noise-burst energy per preset lands within about a decibel.
         */
        const val INPUT_SCALE = 0.6f
        const val OUTPUT_GAIN = 0.26f

        val DIFFUSER_MS =
            arrayOf(
                floatArrayOf(4.7f, 1.9f),
                floatArrayOf(5.3f, 2.2f),
            )
        const val DIFFUSER_GAIN = 0.5f
    }
}

/** In-place 16-point Hadamard transform: adds and subtracts only. */
private fun hadamard(a: FloatArray) {
    var span = 1
    while (span < a.size) {
        var base = 0
        while (base < a.size) {
            for (i in base until base + span) {
                val u = a[i]
                val v = a[i + span]
                a[i] = u + v
                a[i + span] = u - v
            }
            base += span * 2
        }
        span *= 2
    }
}

/** One Schroeder allpass section: level untouched, timing smeared. */
private class Allpass(
    sampleRate: Int,
    delayMs: Float,
    private val gain: Float,
) {
    private val ring = FloatArray(maxOf(2, (delayMs * sampleRate / 1000f).toInt()))
    private var at: Int = 0

    fun process(x: Float): Float {
        val delayed = ring[at]
        val y = delayed - gain * x
        ring[at] = x + gain * y
        at = (at + 1) % ring.size
        return if (y.isFinite()) y else 0f
    }

    fun reset() {
        ring.fill(0f)
        at = 0
    }
}
