package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * The bass of a song and the rest of it, each at its own level, for a bass swap: while two songs
 * blend, one song's bass is traded for the other's, so two kick drums and two basslines are never
 * heard on top of each other, while the rest of each crosses over evenly.
 *
 * The sound is split at [crossoverHz] by a Linkwitz-Riley crossover (two Butterworth sections
 * each side, 24 dB an octave), whose two halves add back to the whole at an even level at every
 * frequency. The low half is played at [bass] and the high half at [rest], each 0..1, so nothing
 * is ever turned up and nothing can clip. At 1 and 1 the split isn't used at all: the samples pass
 * untouched. It comes in and goes out over [EASE_MS], and each level moves to a new value over
 * [GLIDE_MS], so nothing clicks.
 */
class BassSwap(private val sampleRate: Int, private val channels: Int, private val crossoverHz: Double = CROSSOVER_HZ) {
    /** The low band's level asked for: 1 untouched, 0 no bass. */
    @Volatile var bass = 1f
    /** The rest's level asked for: 1 untouched. */
    @Volatile var rest = 1f

    private val lp = Array(channels) { arrayOf(lowPass(), lowPass()) }
    private val hp = Array(channels) { arrayOf(highPass(), highPass()) }
    private var low = 1f
    private var high = 1f
    /** How much of the split sound is heard against the untouched one, 0..1. */
    private var mix = 0f
    private val glideStep = 1f / (sampleRate * GLIDE_MS / 1000f)
    private val easeStep = 1f / (sampleRate * EASE_MS / 1000f)

    /** Nothing to do: the sound is whole and the split is out. */
    val idle: Boolean get() = mix <= 0f && bass >= WHOLE && rest >= WHOLE && low >= WHOLE && high >= WHOLE

    /** One frame, [frame][0 until channels], in place. */
    fun process(frame: FloatArray) {
        val b = bass.coerceIn(0f, 1f)
        val r = rest.coerceIn(0f, 1f)
        val wantSplit = b < WHOLE || r < WHOLE || low < WHOLE || high < WHOLE
        if (!wantSplit && mix <= 0f) { low = 1f; high = 1f; return }
        if (mix <= 0f) reset()
        mix = if (wantSplit) (mix + easeStep).coerceAtMost(1f) else (mix - easeStep).coerceAtLeast(0f)
        low += (b - low).coerceIn(-glideStep, glideStep)
        high += (r - high).coerceIn(-glideStep, glideStep)
        for (c in 0 until channels) {
            val x = frame[c].toDouble()
            val l = lp[c][1].process(lp[c][0].process(x))
            val h = hp[c][1].process(hp[c][0].process(x))
            val split = high * h + low * l
            frame[c] = (x + (split - x) * mix).toFloat()
        }
    }

    fun reset() {
        for (c in 0 until channels) { lp[c].forEach { it.reset() }; hp[c].forEach { it.reset() } }
    }

    private fun lowPass(): Biquad {
        val w0 = 2 * PI * crossoverHz / sampleRate
        val alpha = sin(w0) / (2 * BUTTERWORTH_Q)
        val cw = cos(w0)
        val a0 = 1 + alpha
        return Biquad((1 - cw) / 2 / a0, (1 - cw) / a0, (1 - cw) / 2 / a0, -2 * cw / a0, (1 - alpha) / a0)
    }

    private fun highPass(): Biquad = Biquad.highPass(sampleRate.toDouble(), crossoverHz, BUTTERWORTH_Q)

    companion object {
        /** Where the bass is split from the rest: kick drums and basslines sit below it, voices above. */
        const val CROSSOVER_HZ = 200.0
        const val GLIDE_MS = 15f
        const val EASE_MS = 25f
        private const val BUTTERWORTH_Q = 0.70710678
        private const val WHOLE = 0.999f
    }
}
