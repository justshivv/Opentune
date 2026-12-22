package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/** How the two ears are fed. [OFF] is the plain stereo, untouched. */
enum class CrossfeedMode {
    OFF,
    CROSSFEED,
    VIRTUAL_SPEAKERS,
}

/**
 * One snapshot of the spatial feeding. [amount] 0..1 is how much of
 * the effect is heard; at 0 the samples pass exactly as they arrived.
 * For [CrossfeedMode.CROSSFEED], [cutoffHz] is where the sound
 * crossing to the far ear starts to dull (the head's shadow) and
 * [feedDb] how much of it crosses. For
 * [CrossfeedMode.VIRTUAL_SPEAKERS], [speakerAngleDeg] is where each
 * speaker stands from straight ahead.
 */
data class CrossfeedParams(
    val mode: CrossfeedMode = CrossfeedMode.OFF,
    val amount: Float = 1f,
    val cutoffHz: Float = 700f,
    val feedDb: Float = -6f,
    val speakerAngleDeg: Float = 30f,
) {
    /**
     * The room already places the sound at the ears with its own cues;
     * feeding it through a second set would double them. While the
     * room stands, this stands down — the caller asks here instead of
     * remembering the rule.
     */
    fun effective(roomActive: Boolean): CrossfeedParams =
        if (roomActive && mode != CrossfeedMode.OFF) copy(mode = CrossfeedMode.OFF) else this

    companion object {
        /** Shared knob limits: UI, settings service and engine all clamp with these. */
        const val MIN_CUTOFF_HZ = 100f
        const val MAX_CUTOFF_HZ = 4_000f
        const val MIN_FEED_DB = -18f
        const val MAX_FEED_DB = -2f
        const val MIN_SPEAKER_ANGLE_DEG = 10f
        const val MAX_SPEAKER_ANGLE_DEG = 60f
    }
}

/**
 * Headphone feeding for plain stereo, which otherwise puts a hard-left
 * sound inside the left ear and nowhere else. Two honest shapes:
 *
 * - crossfeed: each ear also hears the other channel the way a head
 *   lets it through — delayed a fraction of a millisecond, dulled
 *   above [CrossfeedParams.cutoffHz], quieter by
 *   [CrossfeedParams.feedDb]. The direct path gives back exactly what
 *   the crossing adds at low frequencies, so centred sound (a voice,
 *   the bass) keeps its level and only the hard-panned edges move
 *   out of the ears;
 * - virtual speakers: the two channels stand where speakers would,
 *   each heard by both ears — the far ear later by the time sound
 *   takes around a spherical head, quieter, and dulled — so the
 *   stage sits in front instead of inside the skull.
 *
 * Surround material is folded to the two ears first (centre shared,
 * surrounds behind at reduced level, the low channel shared quietly)
 * instead of being left unprocessed, and mono is answered honestly:
 * there is no stereo image to feed, [process] returns false and the
 * sample is untouched, so the caller can say so rather than pretend.
 *
 * Bounded and allocation-free after construction: two short rings and
 * a handful of one-pole states, about twenty multiply-adds a frame.
 * Amount and feed glide over about 20 ms at any sample rate, so
 * dragging a knob never steps. Switching off glides the same way:
 * the mode that was sounding keeps computing while its amount
 * travels to nothing, so the wet sound fades instead of snapping to
 * dry the frame the switch moves — and switching between the two
 * modes crossfades what is heard between them over the same glide,
 * both computed while the fade travels, so neither state's stale
 * start is ever heard as a step. A non-finite sample is heard as
 * silence for that frame and cannot poison the states.
 */
internal class Crossfeed(
    private val sampleRate: Int,
) {
    private val ring = Array(2) { FloatArray(RING_SLOTS) }
    private var at = 0
    private val crossTone = FloatArray(2)
    private val shadowTone = FloatArray(2)
    private val heard = FloatArray(2)

    /** What the mode being faded from hears, while a mode switch travels. */
    private val heardFrom = FloatArray(2)
    private var amount = 0f
    private var feed = 0f
    private var started = false

    /** The mode whose sound is heard now; kept computing while it fades out. */
    private var activeMode = CrossfeedMode.OFF

    /** The mode a switch is fading from, and how far the fade has travelled. */
    private var fadeFromMode = CrossfeedMode.OFF
    private var modeMix = 1f

    /**
     * Whether any of the effect is still heard, including while it
     * glides out after being switched off: the caller keeps feeding
     * frames until this stands false, or the glide is cut short and
     * the switch snaps after all.
     */
    val audible: Boolean get() = amount > 0.0001f

    // Coefficients that depend only on a knob, worked out when the
    // knob moves instead of on every frame: the glide step, the
    // crossing's dullness, and the virtual speakers' geometry.
    private val glide = glideAlpha()
    private var crossAlphaFor = Float.NaN
    private var crossAlpha = 0f
    private var speakerAngleFor = Float.NaN
    private var farDelay = 0f
    private var farGain = 0f
    private var even = 1f
    private val shadowAlpha = onePoleAlpha(SHADOW_HZ)

    /**
     * Feeds one frame in place. [frame] holds [channels] samples;
     * stereo is fed in place, surround is folded into the first two
     * slots (the rest zeroed) and the caller hears stereo from there.
     * Returns false, touching nothing, for mono or an empty frame:
     * nothing here can widen one channel, and it will not fake it.
     */
    fun process(
        frame: FloatArray,
        channels: Int,
        params: CrossfeedParams,
    ): Boolean {
        if (channels < 2 || frame.size < channels || sampleRate <= 0) return false
        var left = finite(frame[0])
        var right = finite(frame[1])
        if (channels > 2) {
            // Fold first, feed second: the surround image becomes the
            // stereo image the ears are then fed. Layout assumed is
            // the common one — front pair, centre, low channel, rear
            // pair, side pair — and anything past that folds in
            // quietly, alternating ears, rather than vanishing.
            val centre = finite(frame[2]) * CENTRE_GAIN
            left += centre
            right += centre
            if (channels > 3) {
                val low = finite(frame[3]) * LOW_GAIN
                left += low
                right += low
            }
            if (channels > 4) left += finite(frame[4]) * SURROUND_GAIN
            if (channels > 5) right += finite(frame[5]) * SURROUND_GAIN
            if (channels > 6) left += finite(frame[6]) * SURROUND_GAIN
            if (channels > 7) right += finite(frame[7]) * SURROUND_GAIN
            for (c in 8 until channels) {
                if (c % 2 == 0) left += finite(frame[c]) * EXTRA_GAIN else right += finite(frame[c]) * EXTRA_GAIN
            }
            // The fold can stack past full scale; bring the whole
            // image down together so its shape survives.
            left *= FOLD_GAIN
            right *= FOLD_GAIN
            for (c in 2 until channels) frame[c] = 0f
        }
        val targetAmount = if (params.mode == CrossfeedMode.OFF) 0f else params.amount.coerceIn(0f, 1f)
        val targetFeed = 10f.pow(
            params.feedDb.coerceIn(CrossfeedParams.MIN_FEED_DB, CrossfeedParams.MAX_FEED_DB) / 20f,
        )
        if (!started) {
            amount = targetAmount
            feed = targetFeed
            started = true
        }
        amount += (targetAmount - amount) * glide
        feed += (targetFeed - feed) * glide
        if (amount <= 0.0001f && targetAmount == 0f) {
            // Fully off and settled: the plain stereo, bit for bit.
            // The rings still track the signal so switching on does
            // not reach back into an older song.
            activeMode = CrossfeedMode.OFF
            fadeFromMode = CrossfeedMode.OFF
            modeMix = 1f
            ring[0][at] = left
            ring[1][at] = right
            at = (at + 1) % RING_SLOTS
            frame[0] = left
            frame[1] = right
            return true
        }
        // Which mode sounds this frame. Switched off, the mode that
        // was sounding keeps computing while the amount glides out,
        // so what fades is the wet sound itself. Switched between
        // modes, the old one is faded from; switched on from
        // silence, the amount's own glide is the fade and no second
        // one is needed.
        if (params.mode != CrossfeedMode.OFF && params.mode != activeMode) {
            if (activeMode != CrossfeedMode.OFF && amount > 0.0001f) {
                fadeFromMode = activeMode
                modeMix = 0f
            } else {
                fadeFromMode = CrossfeedMode.OFF
                modeMix = 1f
            }
            activeMode = params.mode
        }
        ring[0][at] = left
        ring[1][at] = right
        hear(activeMode, left, right, params, heard)
        if (modeMix < 1f) {
            hear(fadeFromMode, left, right, params, heardFrom)
            modeMix += (1f - modeMix) * glide
            if (modeMix >= 0.999f) {
                modeMix = 1f
                fadeFromMode = CrossfeedMode.OFF
            } else {
                heard[0] = heardFrom[0] + (heard[0] - heardFrom[0]) * modeMix
                heard[1] = heardFrom[1] + (heard[1] - heardFrom[1]) * modeMix
            }
        }
        at = (at + 1) % RING_SLOTS
        frame[0] = left + (heard[0] - left) * amount
        frame[1] = right + (heard[1] - right) * amount
        return true
    }

    fun reset() {
        ring.forEach { it.fill(0f) }
        crossTone.fill(0f)
        shadowTone.fill(0f)
        heard.fill(0f)
        heardFrom.fill(0f)
        amount = 0f
        feed = 0f
        activeMode = CrossfeedMode.OFF
        fadeFromMode = CrossfeedMode.OFF
        modeMix = 1f
        at = 0
        started = false
        crossAlphaFor = Float.NaN
        speakerAngleFor = Float.NaN
    }

    /** What [mode] hears of this frame, written into [out]; off hears the dry pair. */
    private fun hear(
        mode: CrossfeedMode,
        left: Float,
        right: Float,
        params: CrossfeedParams,
        out: FloatArray,
    ) {
        when (mode) {
            CrossfeedMode.OFF -> {
                out[0] = left
                out[1] = right
            }

            CrossfeedMode.CROSSFEED -> crossfeed(left, right, params, out)
            CrossfeedMode.VIRTUAL_SPEAKERS -> virtualSpeakers(left, right, params, out)
        }
    }

    /**
     * Each ear hears its own channel direct, less what the crossing
     * will add back at low frequencies, plus the other channel
     * delayed and dulled. Centred low sound therefore sums to itself.
     */
    private fun crossfeed(
        left: Float,
        right: Float,
        params: CrossfeedParams,
        out: FloatArray,
    ) {
        val cutoff =
            params.cutoffHz.coerceIn(CrossfeedParams.MIN_CUTOFF_HZ, CrossfeedParams.MAX_CUTOFF_HZ)
        if (cutoff != crossAlphaFor) {
            crossAlphaFor = cutoff
            crossAlpha = onePoleAlpha(cutoff)
        }
        val alpha = crossAlpha
        val delay = CROSS_DELAY_MS * sampleRate / 1000f
        crossTone[0] += alpha * (read(1, delay) - crossTone[0])
        crossTone[1] += alpha * (read(0, delay) - crossTone[1])
        val direct = 1f - feed
        out[0] = left * direct + crossTone[0] * feed
        out[1] = right * direct + crossTone[1] * feed
    }

    /**
     * Each channel stands at its speaker angle; the near ear hears it
     * as it is, the far ear hears it after the trip around the head —
     * later, quieter, dulled above where a head actually shadows.
     */
    private fun virtualSpeakers(
        left: Float,
        right: Float,
        params: CrossfeedParams,
        out: FloatArray,
    ) {
        val angleDeg = params.speakerAngleDeg.coerceIn(
            CrossfeedParams.MIN_SPEAKER_ANGLE_DEG,
            CrossfeedParams.MAX_SPEAKER_ANGLE_DEG,
        )
        if (angleDeg != speakerAngleFor) {
            speakerAngleFor = angleDeg
            val angleRad = angleDeg * PI.toFloat() / 180f
            // Around a spherical head: the extra path is the radius
            // times the angle plus its sine, at the speed of sound.
            farDelay = HEAD_RADIUS_M / SPEED_OF_SOUND * (angleRad + sin(angleRad)) * sampleRate
            farGain = 1f - 0.4f * sin(angleRad)
            even = 1f / (1f + farGain)
        }
        shadowTone[0] += shadowAlpha * (read(1, farDelay) - shadowTone[0])
        shadowTone[1] += shadowAlpha * (read(0, farDelay) - shadowTone[1])
        // Evened so a centred voice keeps its level exactly at low
        // frequencies: it reaches each ear once direct and once
        // around the head, so the two paths together are divided by
        // their combined gain (worked out with the geometry above).
        // The shadow state is a one-pole average of past samples, so
        // no ear can pass the loudest sample it was fed: this
        // feeding cannot boost, and needs no limiter.
        out[0] = (left + shadowTone[0] * farGain) * even
        out[1] = (right + shadowTone[1] * farGain) * even
    }

    /** The ring [lag] samples back, read between samples so a moving angle never clicks. */
    private fun read(
        channel: Int,
        lag: Float,
    ): Float {
        val whole = lag.toInt().coerceIn(0, RING_SLOTS - 2)
        val frac = lag - whole
        val a = ring[channel][(at - whole + RING_SLOTS) % RING_SLOTS]
        val b = ring[channel][(at - whole - 1 + RING_SLOTS) % RING_SLOTS]
        return a + (b - a) * frac
    }

    /** One-pole coefficient for a corner at [hz], from the sample rate, not tuned to one. */
    private fun onePoleAlpha(hz: Float): Float = (1.0 - exp(-2.0 * PI * hz / sampleRate)).toFloat().coerceIn(0.001f, 1f)

    /** About 20 ms to glide to a dragged value, at any sample rate. */
    private fun glideAlpha(): Float = (1.0 - exp(-1.0 / (0.020 * sampleRate))).toFloat()

    private fun finite(x: Float): Float = if (x.isFinite()) x else 0f

    private companion object {
        /** Covers the far-ear trip at 192 kHz with room to spare. */
        const val RING_SLOTS = 256
        const val CROSS_DELAY_MS = 0.25f
        const val HEAD_RADIUS_M = 0.0875f
        const val SPEED_OF_SOUND = 343f
        const val SHADOW_HZ = 1_200f
        const val CENTRE_GAIN = 0.7071f
        const val SURROUND_GAIN = 0.5f
        const val LOW_GAIN = 0.25f
        const val EXTRA_GAIN = 0.3f
        const val FOLD_GAIN = 0.8f
    }
}
