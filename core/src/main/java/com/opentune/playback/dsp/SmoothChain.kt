package com.opentune.playback.dsp

import kotlin.math.abs
import kotlin.math.exp

/**
 * The one-pole coefficient for a glide with time constant [tauMs] at
 * [sampleRate]: after [tauMs] milliseconds the value has covered about
 * 63% of the way to its target, at any sample rate. Every smoothing
 * constant in the chain is stated in milliseconds and converted here,
 * so a glide feels the same at 44.1 kHz and at 192 kHz instead of
 * shrinking fourfold at the higher rate.
 */
internal fun glideAlpha(
    tauMs: Float,
    sampleRate: Int,
): Float {
    if (sampleRate <= 0 || tauMs <= 0f) return 1f
    return (1.0 - exp(-1000.0 / (tauMs.toDouble() * sampleRate))).toFloat()
}

/**
 * One gain gliding to its target a sample at a time: preamp, balance,
 * widening. A stepped gain clicks and zippers under a dragging finger;
 * a 20 ms glide is under the ear's notice and costs one multiply-add
 * a frame. It snaps exactly onto the target once close enough that
 * the difference is inaudible, so a settled chain is exact again —
 * the neutral path can go back to copying samples untouched.
 */
internal class GainGlide(
    initial: Float,
    sampleRate: Int,
    tauMs: Float = GAIN_TAU_MS,
) {
    var value: Float = initial
        private set

    private var target: Float = initial
    private val alpha: Float = glideAlpha(tauMs, sampleRate)

    /** True when the gain stands exactly on its target and need not run. */
    val settled: Boolean get() = value == target

    /** Stands on [gain] now, with no glide: first apply, seek, reconfigure. */
    fun snap(gain: Float) {
        value = gain
        target = gain
    }

    /** Heads for [gain] from wherever the gain stands now. */
    fun aim(gain: Float) {
        target = gain
    }

    /** The gain for the next frame, one glide step closer to the target. */
    fun next(): Float {
        if (value != target) {
            val next = value + (target - value) * alpha
            // Also when the step is too small for the number to change, as it is at high sample rates.
            value = if (next == value || abs(target - next) < SNAP_EPSILON) target else next
        }
        return value
    }

    private companion object {
        const val GAIN_TAU_MS = 20f

        /** About 0.002 dB: far under hearing, near enough to call settled. */
        const val SNAP_EPSILON = 2e-4f
    }
}

/**
 * The filter cascade, rebuilt without a click. Dragging an EQ band used
 * to swap in fresh filters with zeroed state, and the output stepped to
 * wherever the new design started from nothing. Now a rebuild keeps
 * both designs alive for [FADE_MS] and crossfades between their
 * outputs, and the new filters adopt the old filters' state by stage,
 * so they start from the sound as it stands instead of from silence.
 * The crossfade is linear: both sides carry the same signal, so their
 * sum holds its level where an equal-power fade would swell.
 *
 * Cost is bounded: two cascades for 30 ms after a change, one the rest
 * of the time, nothing allocated per frame. An empty cascade is the
 * identity, so fading the last effect out crossfades to the dry signal
 * and only then does the chain return to copying samples untouched.
 * Retargeting mid-fade promotes the incoming design to the outgoing
 * one; successive drag steps are close, so the step stays inaudible.
 */
internal class CrossfadeCascade(
    private val channels: Int,
    sampleRate: Int,
) {
    private var current: Array<Array<Biquad>> = Array(channels) { emptyArray() }
    private var previous: Array<Array<Biquad>>? = null
    private var fadePos: Int = 0
    private val fadeLen: Int = maxOf(1, (FADE_MS * sampleRate + 500) / 1000)

    /** True while two designs are being crossfaded. */
    val fading: Boolean get() = previous != null

    /**
     * Heads for the design [stages] builds. With [snap] the new design
     * stands at once — first apply and reconfigure, where there is no
     * sound to click against yet.
     */
    fun retarget(
        stages: List<() -> Biquad>,
        snap: Boolean,
    ) {
        val next = Array(channels) { Array(stages.size) { i -> stages[i]() } }
        for (c in 0 until channels) {
            val adopt = minOf(next[c].size, current[c].size)
            for (i in 0 until adopt) next[c][i].adoptStateFrom(current[c][i])
        }
        if (snap) {
            current = next
            previous = null
        } else {
            previous = current
            current = next
            fadePos = 0
        }
    }

    /** Runs [frame] through the cascade in place, one frame of fade. */
    fun process(frame: FloatArray) {
        val prev = previous
        if (prev == null) {
            for (c in 0 until channels) {
                var x = frame[c].toDouble()
                for (f in current[c]) x = f.process(x)
                frame[c] = x.toFloat()
            }
            return
        }
        fadePos++
        val k = fadePos.toDouble() / fadeLen
        for (c in 0 until channels) {
            val input = frame[c].toDouble()
            var y = input
            for (f in current[c]) y = f.process(y)
            var y0 = input
            for (f in prev[c]) y0 = f.process(y0)
            frame[c] = (y0 + (y - y0) * k).toFloat()
        }
        if (fadePos >= fadeLen) previous = null
    }

    /** Zeroes every filter's state and drops any fade: a seek lands here. */
    fun reset() {
        current.forEach { channel -> channel.forEach { it.reset() } }
        previous = null
        fadePos = 0
    }

    private companion object {
        const val FADE_MS = 30
    }
}
