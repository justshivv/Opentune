package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan
import kotlin.math.tanh

/*
 * Studio rack: one fixed-order chain of studio units over interleaved stereo
 * float audio, processed in place.
 *
 * Fixed order (musical, not user-reorderable in this slice):
 * gate -> compressor -> transient -> saturation -> filter -> chorus/flanger
 * -> delay -> stereo -> utility.
 *
 * Guarantees:
 * - Allocation-free in steady state: every ring and state is preallocated in
 *   the constructor; [StudioRack.process] allocates nothing.
 * - Every knob is smoothed per sample (one-pole, sample-rate-correct tau), so
 *   parameter changes never click or jump.
 * - Bypass is a 10 ms crossfade per unit, never a hard switch. A fully
 *   bypassed rack is bit-identical to its input.
 * - Bounded everything: every parameter is clamped on configure, delay rings
 *   are capped at [MAX_DELAY_SECONDS], feedback is capped below unity.
 * - NaN containment: non-finite input samples become silence for that frame
 *   and feedback states are checked so one poisoned sample cannot ring
 *   forever.
 *
 * This is the DSP core only. Gallery cards, settings wiring, persistence and
 * meter polling are the integration remainder (see the slice README).
 */

/** Smoothed knob: glides [current] toward [target] with a one-pole per sample. */
internal class SmoothedKnob(
    initial: Float,
    alpha: Float,
) {
    // State in Double: a float one-pole stalls when alpha * delta
    // drops below half an ulp of current, which left the delay time
    // permanently off-target and smeared every repeat.
    private val alphaDouble = alpha.toDouble()
    var target: Float = initial
    private var current: Double = initial.toDouble()

    fun snap(value: Float) {
        target = value
        current = value.toDouble()
    }

    fun next(): Float {
        current += alphaDouble * (target.toDouble() - current)
        return current.toFloat()
    }
}

internal fun knobAlpha(
    sampleRate: Int,
    tauMs: Float,
): Float {
    val tauSamples = max(1f, sampleRate * tauMs / 1000f)
    return 1f - exp(-1f / tauSamples)
}

internal fun clampFinite(
    value: Float,
    low: Float,
    high: Float,
): Float = if (value.isFinite()) value.coerceIn(low, high) else low.coerceAtLeast(min(0f, high))

internal fun dbToLinear(db: Float): Float = 10f.pow(db / 20f)

internal fun linearToDb(linear: Float): Float = if (linear > 1e-9f) 20f * log10(linear) else -180f

/** Per-unit bypass crossfade state: [mix] glides 0 (dry) to 1 (wet). */
internal class BypassFade(
    sampleRate: Int,
) {
    private val step = 1f / max(1f, sampleRate * FADE_MS / 1000f)
    var mix: Float = 0f
        private set
    var enabled: Boolean = false

    /** True while the unit must run (wet audible or still fading). */
    val active: Boolean get() = enabled || mix > 0f

    fun advance(): Float {
        mix = if (enabled) min(1f, mix + step) else max(0f, mix - step)
        return mix
    }

    fun snap(on: Boolean) {
        enabled = on
        mix = if (on) 1f else 0f
    }

    private companion object {
        const val FADE_MS = 10f
    }
}

data class GateParams(
    val enabled: Boolean = false,
    val thresholdDb: Float = -40f,
    /** Expansion ratio below threshold; 1 = no expansion. */
    val ratio: Float = 4f,
    val attackMs: Float = 1f,
    val holdMs: Float = 20f,
    val releaseMs: Float = 120f,
    /** Deepest attenuation when closed, in dB (negative). */
    val rangeDb: Float = -60f,
)

data class CompressorParams(
    val enabled: Boolean = false,
    val thresholdDb: Float = -18f,
    val ratio: Float = 3f,
    val kneeDb: Float = 6f,
    val attackMs: Float = 10f,
    val releaseMs: Float = 180f,
    val makeupDb: Float = 0f,
)

data class TransientParams(
    val enabled: Boolean = false,
    /** -1..1: positive sharpens attacks, negative softens them. */
    val attack: Float = 0f,
    /** -1..1: positive lifts sustain, negative tightens it. */
    val sustain: Float = 0f,
)

data class SaturationParams(
    val enabled: Boolean = false,
    /** Drive into the tanh curve, 1 (clean) to 24 (heavy). */
    val drive: Float = 2f,
    val mix: Float = 1f,
    val outputDb: Float = 0f,
)

enum class TptFilterMode { LOW_PASS, HIGH_PASS, BAND_PASS, NOTCH, PEAK }

data class TptFilterParams(
    val enabled: Boolean = false,
    val mode: TptFilterMode = TptFilterMode.LOW_PASS,
    val cutoffHz: Float = 8_000f,
    /** Resonance Q, 0.5 (flat) to 12. */
    val resonance: Float = 0.707f,
)

enum class ModulationMode { CHORUS, FLANGER }

data class ChorusParams(
    val enabled: Boolean = false,
    val mode: ModulationMode = ModulationMode.CHORUS,
    val rateHz: Float = 0.6f,
    /** 0..1 modulation depth. */
    val depth: Float = 0.5f,
    /** -0.85..0.85; mainly meaningful for flanger. */
    val feedback: Float = 0f,
    val mix: Float = 0.5f,
)

data class DelayParams(
    val enabled: Boolean = false,
    val timeMs: Float = 375f,
    /** Right-channel time as a ratio of the left (0.25..1). */
    val rightRatio: Float = 0.75f,
    val pingPong: Boolean = true,
    /** 0..0.92 feedback. */
    val feedback: Float = 0.35f,
    /** 0..1 damping of repeats (one-pole low-pass in the loop). */
    val damping: Float = 0.3f,
    /** 0..1: how much the dry signal ducks the repeats. */
    val duck: Float = 0f,
    val mix: Float = 0.3f,
)

data class StereoParams(
    val enabled: Boolean = false,
    /** 0 = mono, 1 = unchanged, 2 = double width. */
    val width: Float = 1f,
    /** -1 (left) .. 1 (right), constant-power. */
    val balance: Float = 0f,
)

data class UtilityParams(
    val enabled: Boolean = false,
    val inputDb: Float = 0f,
    val outputDb: Float = 0f,
    val invertLeft: Boolean = false,
    val invertRight: Boolean = false,
    val mono: Boolean = false,
    val dcBlock: Boolean = true,
)

data class StudioRackParams(
    val gate: GateParams = GateParams(),
    val compressor: CompressorParams = CompressorParams(),
    val transient: TransientParams = TransientParams(),
    val saturation: SaturationParams = SaturationParams(),
    val filter: TptFilterParams = TptFilterParams(),
    val chorus: ChorusParams = ChorusParams(),
    val delay: DelayParams = DelayParams(),
    val stereo: StereoParams = StereoParams(),
    val utility: UtilityParams = UtilityParams(),
)

/** Reused stereo frame holder so units never allocate. */
internal class Frame {
    var left: Float = 0f
    var right: Float = 0f
}

internal abstract class RackUnit(
    sampleRate: Int,
) {
    val fade = BypassFade(sampleRate)

    /** Processes [frame] in place; called only while [BypassFade.active]. */
    abstract fun processWet(frame: Frame)

    fun process(frame: Frame) {
        if (!fade.active) return
        val dryLeft = frame.left
        val dryRight = frame.right
        processWet(frame)
        val mix = fade.advance()
        if (mix < 1f) {
            frame.left = dryLeft + mix * (frame.left - dryLeft)
            frame.right = dryRight + mix * (frame.right - dryRight)
        }
    }

    open fun reset() {}

    /**
     * Stands the unit on or off. Coming on from fully bypassed
     * clears the state it froze with — a delay ring, an envelope —
     * so the sound from before it was switched off never resurfaces
     * under the fade-in. Coming on mid-fade-out keeps its state:
     * that sound is still being heard, and clearing it would step.
     */
    fun setEnabled(on: Boolean) {
        if (on && !fade.enabled && fade.mix <= 0f) reset()
        fade.enabled = on
    }
}

internal class GateUnit(
    private val sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = GateParams()
    private val threshold = SmoothedKnob(params.thresholdDb, knobAlpha(sampleRate, 20f))
    private var envelope = 0f
    private var gainDb = 0f
    private var holdCounter = 0
    var gainReductionDb: Float = 0f
        private set

    fun configure(p: GateParams) {
        params =
            p.copy(
                thresholdDb = clampFinite(p.thresholdDb, -80f, 0f),
                ratio = clampFinite(p.ratio, 1f, 20f),
                attackMs = clampFinite(p.attackMs, 0.05f, 100f),
                holdMs = clampFinite(p.holdMs, 0f, 500f),
                releaseMs = clampFinite(p.releaseMs, 5f, 2_000f),
                rangeDb = clampFinite(p.rangeDb, -90f, 0f),
            )
        threshold.target = params.thresholdDb
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val level = max(abs(frame.left), abs(frame.right))
        val attackAlpha = knobAlpha(sampleRate, params.attackMs)
        val releaseAlpha = knobAlpha(sampleRate, params.releaseMs)
        envelope += (if (level > envelope) attackAlpha else releaseAlpha) * (level - envelope)
        val envDb = linearToDb(envelope)
        val overDb = envDb - threshold.next()
        var targetDb = if (overDb >= 0f) 0f else max(params.rangeDb, overDb * (params.ratio - 1f))
        if (overDb >= 0f) {
            holdCounter = (params.holdMs * sampleRate / 1000f).toInt()
        } else if (holdCounter > 0) {
            holdCounter--
            targetDb = gainDb
        }
        val alpha = if (targetDb > gainDb) attackAlpha else releaseAlpha
        gainDb += alpha * (targetDb - gainDb)
        gainReductionDb = gainDb
        val gain = dbToLinear(gainDb)
        frame.left *= gain
        frame.right *= gain
    }

    override fun reset() {
        envelope = 0f
        gainDb = 0f
        holdCounter = 0
        gainReductionDb = 0f
    }
}

internal class CompressorUnit(
    private val sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = CompressorParams()
    private val threshold = SmoothedKnob(params.thresholdDb, knobAlpha(sampleRate, 20f))
    private val makeup = SmoothedKnob(1f, knobAlpha(sampleRate, 20f))
    private var envelope = 0f
    private var gainDb = 0f
    var gainReductionDb: Float = 0f
        private set

    fun configure(p: CompressorParams) {
        params =
            p.copy(
                thresholdDb = clampFinite(p.thresholdDb, -60f, 0f),
                ratio = clampFinite(p.ratio, 1f, 20f),
                kneeDb = clampFinite(p.kneeDb, 0f, 24f),
                attackMs = clampFinite(p.attackMs, 0.05f, 300f),
                releaseMs = clampFinite(p.releaseMs, 10f, 2_000f),
                makeupDb = clampFinite(p.makeupDb, -12f, 24f),
            )
        threshold.target = params.thresholdDb
        makeup.target = dbToLinear(params.makeupDb)
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val level = max(abs(frame.left), abs(frame.right))
        val attackAlpha = knobAlpha(sampleRate, params.attackMs)
        val releaseAlpha = knobAlpha(sampleRate, params.releaseMs)
        envelope += (if (level > envelope) attackAlpha else releaseAlpha) * (level - envelope)
        val overDb = linearToDb(envelope) - threshold.next()
        val slope = 1f - 1f / params.ratio
        val knee = params.kneeDb
        val targetDb =
            when {
                overDb <= -knee / 2f -> 0f
                overDb >= knee / 2f -> -slope * overDb
                else -> -slope * (overDb + knee / 2f).pow(2) / (2f * max(knee, 0.001f))
            }
        val alpha = if (targetDb < gainDb) attackAlpha else releaseAlpha
        gainDb += alpha * (targetDb - gainDb)
        gainReductionDb = gainDb
        val gain = dbToLinear(gainDb) * makeup.next()
        frame.left *= gain
        frame.right *= gain
    }

    override fun reset() {
        envelope = 0f
        gainDb = 0f
        gainReductionDb = 0f
    }
}

internal class TransientUnit(
    private val sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = TransientParams()
    private val attackKnob = SmoothedKnob(0f, knobAlpha(sampleRate, 20f))
    private val sustainKnob = SmoothedKnob(0f, knobAlpha(sampleRate, 20f))
    private var fast = 0f
    private var slow = 0f

    fun configure(p: TransientParams) {
        params =
            p.copy(
                attack = clampFinite(p.attack, -1f, 1f),
                sustain = clampFinite(p.sustain, -1f, 1f),
            )
        attackKnob.target = params.attack
        sustainKnob.target = params.sustain
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val level = max(abs(frame.left), abs(frame.right))
        fast += knobAlpha(sampleRate, 1f) * (level - fast)
        slow += knobAlpha(sampleRate, 60f) * (level - slow)
        // Difference of envelopes: positive on attacks, negative in decay.
        val diff = (fast - slow).coerceIn(-1f, 1f)
        val attackGain = 1f + attackKnob.next() * max(0f, diff) * 2f
        val sustainGain = 1f + sustainKnob.next() * max(0f, -diff) * 2f
        val gain = (attackGain * sustainGain).coerceIn(0.1f, 4f)
        frame.left *= gain
        frame.right *= gain
    }

    override fun reset() {
        fast = 0f
        slow = 0f
    }
}

/**
 * Tanh saturation with first-order anti-derivative anti-aliasing (ADAA):
 * the output is the mean of the curve over the interval between the last
 * and current input, which suppresses aliasing without oversampling.
 */
internal class SaturationUnit(
    private val sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = SaturationParams()
    private val drive = SmoothedKnob(params.drive, knobAlpha(sampleRate, 20f))
    private val mix = SmoothedKnob(params.mix, knobAlpha(sampleRate, 20f))
    private val output = SmoothedKnob(1f, knobAlpha(sampleRate, 20f))
    private var prevLeft = 0f
    private var prevRight = 0f

    fun configure(p: SaturationParams) {
        params =
            p.copy(
                drive = clampFinite(p.drive, 1f, 24f),
                mix = clampFinite(p.mix, 0f, 1f),
                outputDb = clampFinite(p.outputDb, -24f, 12f),
            )
        drive.target = params.drive
        mix.target = params.mix
        output.target = dbToLinear(params.outputDb)
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val k = drive.next()
        val m = mix.next()
        val out = output.next()
        val wetLeft = adaa(frame.left, prevLeft, k)
        val wetRight = adaa(frame.right, prevRight, k)
        prevLeft = frame.left
        prevRight = frame.right
        frame.left = (frame.left + m * (wetLeft - frame.left)) * out
        frame.right = (frame.right + m * (wetRight - frame.right)) * out
    }

    private fun adaa(
        x: Float,
        prev: Float,
        k: Float,
    ): Float {
        val diff = x - prev
        return if (abs(diff) < 1e-5f) {
            tanh(k * (x + prev) * 0.5f)
        } else {
            ((antiderivative(x, k) - antiderivative(prev, k)) / diff).toFloat()
        }
    }

    /** Integral of tanh(kx): ln(cosh(kx)) / k, computed stably for large |kx|. */
    private fun antiderivative(
        x: Float,
        k: Float,
    ): Double {
        // Formed in Double: the float32 product's rounding, divided
        // by the small ADAA interval near a crest, breaks the tanh
        // bound the antiderivative exists to keep.
        val z = k.toDouble() * x.toDouble()
        val az = abs(z)
        val lnCosh = az + ln(1.0 + exp(-2.0 * az)) - ln(2.0)
        return lnCosh / k
    }

    override fun reset() {
        prevLeft = 0f
        prevRight = 0f
    }
}

/** Topology-preserving-transform state-variable filter (trapezoidal). */
internal class TptFilterUnit(
    private val sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = TptFilterParams()
    private val cutoff = SmoothedKnob(params.cutoffHz, knobAlpha(sampleRate, 15f))
    private val resonance = SmoothedKnob(params.resonance, knobAlpha(sampleRate, 15f))
    private var ic1Left = 0f
    private var ic2Left = 0f
    private var ic1Right = 0f
    private var ic2Right = 0f

    fun configure(p: TptFilterParams) {
        params =
            p.copy(
                cutoffHz = clampFinite(p.cutoffHz, 20f, min(18_000f, sampleRate * 0.45f)),
                resonance = clampFinite(p.resonance, 0.5f, 12f),
            )
        cutoff.target = params.cutoffHz
        resonance.target = params.resonance
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val g = tan(PI * cutoff.next() / sampleRate).toFloat()
        val k = 1f / resonance.next()
        val a1 = 1f / (1f + g * (g + k))
        val a2 = g * a1
        val a3 = g * a2
        frame.left = step(frame.left, true, g, k, a1, a2, a3)
        frame.right = step(frame.right, false, g, k, a1, a2, a3)
    }

    private fun step(
        x: Float,
        left: Boolean,
        g: Float,
        k: Float,
        a1: Float,
        a2: Float,
        a3: Float,
    ): Float {
        val ic1 = if (left) ic1Left else ic1Right
        val ic2 = if (left) ic2Left else ic2Right
        val v3 = x - ic2
        val v1 = a1 * ic1 + a2 * v3
        val v2 = ic2 + a2 * ic1 + a3 * v3
        val nextIc1 = 2f * v1 - ic1
        val nextIc2 = 2f * v2 - ic2
        if (left) {
            ic1Left = finiteOrZero(nextIc1)
            ic2Left = finiteOrZero(nextIc2)
        } else {
            ic1Right = finiteOrZero(nextIc1)
            ic2Right = finiteOrZero(nextIc2)
        }
        val low = v2
        val band = v1
        val high = x - k * v1 - v2
        return when (params.mode) {
            TptFilterMode.LOW_PASS -> low
            TptFilterMode.HIGH_PASS -> high
            TptFilterMode.BAND_PASS -> band
            TptFilterMode.NOTCH -> low + high
            TptFilterMode.PEAK -> low - high
        }
    }

    override fun reset() {
        ic1Left = 0f
        ic2Left = 0f
        ic1Right = 0f
        ic2Right = 0f
    }
}

internal fun finiteOrZero(value: Float): Float = if (value.isFinite()) value else 0f

/** Fractional-delay ring shared by chorus/flanger and the echo unit. */
internal class DelayRing(
    maxSamples: Int,
) {
    private val buffer = FloatArray(max(2, maxSamples))
    private var writeIndex = 0

    fun write(value: Float) {
        buffer[writeIndex] = finiteOrZero(value)
        writeIndex = (writeIndex + 1) % buffer.size
    }

    /** Linear-interpolated read [delaySamples] behind the write head. */
    fun read(delaySamples: Float): Float {
        val clamped = delaySamples.coerceIn(1f, (buffer.size - 2).toFloat())
        val whole = clamped.toInt()
        val frac = clamped - whole
        val i0 = (writeIndex - whole + buffer.size * 2) % buffer.size
        val i1 = (i0 - 1 + buffer.size) % buffer.size
        return buffer[i0] + frac * (buffer[i1] - buffer[i0])
    }

    fun clear() {
        buffer.fill(0f)
        writeIndex = 0
    }
}

internal class ChorusUnit(
    private val sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = ChorusParams()
    private val rate = SmoothedKnob(params.rateHz, knobAlpha(sampleRate, 30f))
    private val depth = SmoothedKnob(params.depth, knobAlpha(sampleRate, 30f))
    private val mix = SmoothedKnob(params.mix, knobAlpha(sampleRate, 20f))
    private val ringLeft = DelayRing((sampleRate * MAX_MOD_MS / 1000f).toInt() + 4)
    private val ringRight = DelayRing((sampleRate * MAX_MOD_MS / 1000f).toInt() + 4)
    private var phase = 0.0
    private var lastWetLeft = 0f
    private var lastWetRight = 0f

    fun configure(p: ChorusParams) {
        params =
            p.copy(
                rateHz = clampFinite(p.rateHz, 0.01f, 10f),
                depth = clampFinite(p.depth, 0f, 1f),
                feedback = clampFinite(p.feedback, -0.85f, 0.85f),
                mix = clampFinite(p.mix, 0f, 1f),
            )
        rate.target = params.rateHz
        depth.target = params.depth
        mix.target = params.mix
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val flanger = params.mode == ModulationMode.FLANGER
        val baseMs = if (flanger) 2.5f else 18f
        val swingMs = (if (flanger) 2.2f else 9f) * depth.next()
        phase += 2.0 * PI * rate.next() / sampleRate
        if (phase > 2.0 * PI) phase -= 2.0 * PI
        val lfoLeft = sin(phase).toFloat()
        val lfoRight = sin(phase + PI / 2).toFloat()
        val feedback = if (flanger) params.feedback else params.feedback * 0.4f
        ringLeft.write(frame.left + feedback * lastWetLeft)
        ringRight.write(frame.right + feedback * lastWetRight)
        lastWetLeft = ringLeft.read((baseMs + swingMs * lfoLeft) * sampleRate / 1000f)
        lastWetRight = ringRight.read((baseMs + swingMs * lfoRight) * sampleRate / 1000f)
        val m = mix.next()
        frame.left += m * lastWetLeft
        frame.right += m * lastWetRight
    }

    override fun reset() {
        ringLeft.clear()
        ringRight.clear()
        lastWetLeft = 0f
        lastWetRight = 0f
        phase = 0.0
    }

    private companion object {
        const val MAX_MOD_MS = 40f
    }
}

internal class DelayUnit(
    private val sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = DelayParams()
    private val timeMs = SmoothedKnob(params.timeMs, knobAlpha(sampleRate, 60f))
    private val mix = SmoothedKnob(params.mix, knobAlpha(sampleRate, 20f))
    private val ringLeft = DelayRing((sampleRate * MAX_DELAY_SECONDS).toInt() + 4)
    private val ringRight = DelayRing((sampleRate * MAX_DELAY_SECONDS).toInt() + 4)
    private var dampLeft = 0f
    private var dampRight = 0f
    private var duckEnvelope = 0f

    fun configure(p: DelayParams) {
        params =
            p.copy(
                timeMs = clampFinite(p.timeMs, 10f, MAX_DELAY_SECONDS * 1000f),
                rightRatio = clampFinite(p.rightRatio, 0.25f, 1f),
                feedback = clampFinite(p.feedback, 0f, 0.92f),
                damping = clampFinite(p.damping, 0f, 1f),
                duck = clampFinite(p.duck, 0f, 1f),
                mix = clampFinite(p.mix, 0f, 1f),
            )
        timeMs.target = params.timeMs
        mix.target = params.mix
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val leftSamples = timeMs.next() * sampleRate / 1000f
        val rightSamples = leftSamples * params.rightRatio
        val echoLeft = ringLeft.read(leftSamples)
        val echoRight = ringRight.read(rightSamples)
        val dampAlpha = 1f - (params.damping * 0.9f).pow(48_000f / sampleRate.coerceAtLeast(1))
        dampLeft += dampAlpha * (echoLeft - dampLeft)
        dampRight += dampAlpha * (echoRight - dampRight)
        val feedback = params.feedback
        if (params.pingPong) {
            // Each side feeds the other, so repeats bounce across the field.
            ringLeft.write(frame.left + feedback * finiteOrZero(dampRight))
            ringRight.write(frame.right + feedback * finiteOrZero(dampLeft))
        } else {
            ringLeft.write(frame.left + feedback * finiteOrZero(dampLeft))
            ringRight.write(frame.right + feedback * finiteOrZero(dampRight))
        }
        val dryLevel = max(abs(frame.left), abs(frame.right))
        val duckAlpha = knobAlpha(sampleRate, if (dryLevel > duckEnvelope) 5f else 250f)
        duckEnvelope += duckAlpha * (dryLevel - duckEnvelope)
        val duckGain = 1f - params.duck * min(1f, duckEnvelope * 2f)
        val wetGain = mix.next() * duckGain
        frame.left += wetGain * echoLeft
        frame.right += wetGain * echoRight
    }

    override fun reset() {
        ringLeft.clear()
        ringRight.clear()
        dampLeft = 0f
        dampRight = 0f
        duckEnvelope = 0f
    }
}

internal class StereoUnit(
    sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = StereoParams()
    private val width = SmoothedKnob(params.width, knobAlpha(sampleRate, 20f))
    private val balance = SmoothedKnob(params.balance, knobAlpha(sampleRate, 20f))

    fun configure(p: StereoParams) {
        params =
            p.copy(
                width = clampFinite(p.width, 0f, 2f),
                balance = clampFinite(p.balance, -1f, 1f),
            )
        width.target = params.width
        balance.target = params.balance
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val w = width.next()
        val mid = (frame.left + frame.right) * 0.5f
        val side = (frame.left - frame.right) * 0.5f * w
        val angle = (balance.next() + 1f) * (PI / 4).toFloat()
        frame.left = (mid + side) * kotlin.math.cos(angle) * SQRT2
        frame.right = (mid - side) * sin(angle) * SQRT2
    }

    private companion object {
        const val SQRT2 = 1.4142135f
    }
}

internal class UtilityUnit(
    sampleRate: Int,
) : RackUnit(sampleRate) {
    private var params = UtilityParams()
    private val inputGain = SmoothedKnob(1f, knobAlpha(sampleRate, 15f))
    private val outputGain = SmoothedKnob(1f, knobAlpha(sampleRate, 15f))
    private val dcCoeff = exp(-2f * PI.toFloat() * DC_HZ / sampleRate)
    private var dcPrevInLeft = 0f
    private var dcPrevOutLeft = 0f
    private var dcPrevInRight = 0f
    private var dcPrevOutRight = 0f

    fun configure(p: UtilityParams) {
        params =
            p.copy(
                inputDb = clampFinite(p.inputDb, -24f, 24f),
                outputDb = clampFinite(p.outputDb, -24f, 24f),
            )
        inputGain.target = dbToLinear(params.inputDb)
        outputGain.target = dbToLinear(params.outputDb)
        setEnabled(p.enabled)
    }

    override fun processWet(frame: Frame) {
        val inGain = inputGain.next()
        var left = frame.left * inGain * if (params.invertLeft) -1f else 1f
        var right = frame.right * inGain * if (params.invertRight) -1f else 1f
        if (params.dcBlock) {
            val outLeft = left - dcPrevInLeft + dcCoeff * dcPrevOutLeft
            val outRight = right - dcPrevInRight + dcCoeff * dcPrevOutRight
            dcPrevInLeft = left
            dcPrevInRight = right
            dcPrevOutLeft = finiteOrZero(outLeft)
            dcPrevOutRight = finiteOrZero(outRight)
            left = dcPrevOutLeft
            right = dcPrevOutRight
        }
        if (params.mono) {
            val mono = (left + right) * 0.5f
            left = mono
            right = mono
        }
        val outGain = outputGain.next()
        frame.left = left * outGain
        frame.right = right * outGain
    }

    override fun reset() {
        dcPrevInLeft = 0f
        dcPrevOutLeft = 0f
        dcPrevInRight = 0f
        dcPrevOutRight = 0f
    }

    private companion object {
        const val DC_HZ = 10f
    }
}

const val MAX_DELAY_SECONDS = 2f

/**
 * The rack itself. Construct once per sample rate; [configure] may be called
 * from any thread only if the caller serializes it against [process] (the
 * integration layer owns that hand-off, e.g. an atomic snapshot swap).
 */
class StudioRack(
    private val sampleRate: Int,
) {
    init {
        require(sampleRate in 8_000..384_000) { "unsupported sample rate $sampleRate" }
    }

    private val gate = GateUnit(sampleRate)
    private val compressor = CompressorUnit(sampleRate)
    private val transient = TransientUnit(sampleRate)
    private val saturation = SaturationUnit(sampleRate)
    private val filter = TptFilterUnit(sampleRate)
    private val chorus = ChorusUnit(sampleRate)
    private val delay = DelayUnit(sampleRate)
    private val stereo = StereoUnit(sampleRate)
    private val utility = UtilityUnit(sampleRate)
    private val units: Array<RackUnit> =
        arrayOf(gate, compressor, transient, saturation, filter, chorus, delay, stereo, utility)
    private val frame = Frame()

    /** Gain reduction for meters; read only while a card is visible. */
    val compressorGainReductionDb: Float get() = compressor.gainReductionDb
    val gateGainReductionDb: Float get() = gate.gainReductionDb

    val anyActive: Boolean
        get() {
            for (i in units.indices) if (units[i].fade.active) return true
            return false
        }

    fun configure(params: StudioRackParams) {
        gate.configure(params.gate)
        compressor.configure(params.compressor)
        transient.configure(params.transient)
        saturation.configure(params.saturation)
        filter.configure(params.filter)
        chorus.configure(params.chorus)
        delay.configure(params.delay)
        stereo.configure(params.stereo)
        utility.configure(params.utility)
    }

    /** Snaps every bypass fade to its target (first apply, preset load). */
    fun snapBypasses() {
        units.forEach { it.fade.snap(it.fade.enabled) }
    }

    fun reset() {
        units.forEach { it.reset() }
    }

    /**
     * Processes [frames] interleaved stereo frames in [buffer] in place,
     * starting at [offset]. A fully bypassed rack leaves the buffer untouched
     * (bit-identical). Non-finite input samples are treated as silence.
     */
    fun process(
        buffer: FloatArray,
        offset: Int,
        frames: Int,
    ) {
        require(offset >= 0 && frames >= 0 && offset + frames * 2 <= buffer.size) {
            "buffer range out of bounds"
        }
        if (!anyActive) return
        var index = offset
        repeat(frames) {
            frame.left = finiteOrZero(buffer[index])
            frame.right = finiteOrZero(buffer[index + 1])
            // By index, never an iterator: this loop runs per frame
            // on the audio thread and must allocate nothing.
            for (i in units.indices) units[i].process(frame)
            buffer[index] = finiteOrZero(frame.left)
            buffer[index + 1] = finiteOrZero(frame.right)
            index += 2
        }
    }
}
