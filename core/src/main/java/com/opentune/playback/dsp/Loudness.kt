package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Loudness completion: ReplayGain (track/album) with a free preamp, and an
 * EBU R128 momentary/short-term meter for the card picture.
 *
 * Honesty rules, same as the rest of the chain:
 * - No tag means 0 dB. Nothing is guessed from the file name, the platform
 *   or a previous track.
 * - Gain is clamped to a sane window and, when a peak tag exists and clip
 *   prevention is on, limited so the tagged peak cannot pass full scale.
 * - The preamp is free (the user's own trim, -15..+15 dB) and glides per
 *   sample like every other knob; it never silently replaces ReplayGain.
 * - The meter reports what it measured: silence reads the -70 LUFS floor,
 *   not a made-up number.
 *
 * This is the DSP core only. Tag extraction from files/streams, settings
 * wiring and the card UI are the integration remainder (see the slice
 * README). The parser here takes the already-extracted tag strings.
 */

/** ReplayGain values as read from tags; null means the tag was absent. */
data class ReplayGainTags(
    val trackGainDb: Float? = null,
    val trackPeak: Float? = null,
    val albumGainDb: Float? = null,
    val albumPeak: Float? = null,
) {
    val hasAny: Boolean
        get() = trackGainDb != null || albumGainDb != null

    companion object {
        /**
         * Parses the standard tag strings ("+3.20 dB", "-6.1 dB", "0.987654")
         * from a case-insensitive key map. Recognised keys:
         * REPLAYGAIN_TRACK_GAIN / _TRACK_PEAK / _ALBUM_GAIN / _ALBUM_PEAK.
         * Unparseable or non-finite values are treated as absent.
         */
        fun parse(tags: Map<String, String>): ReplayGainTags {
            val byUpperKey = HashMap<String, String>(tags.size)
            for ((key, value) in tags) byUpperKey[key.uppercase()] = value
            return ReplayGainTags(
                trackGainDb = parseDb(byUpperKey["REPLAYGAIN_TRACK_GAIN"]),
                trackPeak = parsePeak(byUpperKey["REPLAYGAIN_TRACK_PEAK"]),
                albumGainDb = parseDb(byUpperKey["REPLAYGAIN_ALBUM_GAIN"]),
                albumPeak = parsePeak(byUpperKey["REPLAYGAIN_ALBUM_PEAK"]),
            )
        }

        private fun parseDb(raw: String?): Float? {
            val number =
                raw
                    ?.trim()
                    ?.removeSuffix("dB")
                    ?.removeSuffix("db")
                    ?.trim()
                    ?.toFloatOrNull() ?: return null
            return if (number.isFinite()) number.coerceIn(MIN_GAIN_DB, MAX_GAIN_DB) else null
        }

        private fun parsePeak(raw: String?): Float? {
            val number = raw?.trim()?.toFloatOrNull() ?: return null
            return if (number.isFinite() && number > 0f) min(number, MAX_PEAK) else null
        }

        const val MIN_GAIN_DB = -24f
        const val MAX_GAIN_DB = 12f
        const val MAX_PEAK = 4f
    }
}

enum class ReplayGainMode {
    OFF,

    /** Per-track gain; falls back to album gain when track gain is absent. */
    TRACK,

    /** Album gain (keeps intra-album balance); falls back to track gain. */
    ALBUM,
}

object ReplayGain {
    /**
     * The gain to apply, in dB. 0 dB when off or untagged. With
     * [preventClipping] and a peak tag, positive gain is limited so
     * peak * gain stays at or below full scale.
     */
    fun gainDb(
        tags: ReplayGainTags,
        mode: ReplayGainMode,
        preventClipping: Boolean,
    ): Float {
        val (gain, peak) =
            when (mode) {
                ReplayGainMode.OFF -> {
                    return 0f
                }

                ReplayGainMode.TRACK -> {
                    if (tags.trackGainDb != null) {
                        tags.trackGainDb to tags.trackPeak
                    } else {
                        tags.albumGainDb to tags.albumPeak
                    }
                }

                ReplayGainMode.ALBUM -> {
                    if (tags.albumGainDb != null) {
                        tags.albumGainDb to tags.albumPeak
                    } else {
                        tags.trackGainDb to tags.trackPeak
                    }
                }
            }
        var result =
            (gain ?: return 0f).coerceIn(
                ReplayGainTags.MIN_GAIN_DB,
                ReplayGainTags.MAX_GAIN_DB,
            )
        if (preventClipping && peak != null && peak > 0f && result > 0f) {
            val maxGainDb = -20f * log10(peak)
            result = min(result, maxGainDb)
        }
        return result
    }
}

/**
 * Applies ReplayGain + free preamp as one gliding gain. Track changes set a
 * new target and the gain walks there over ~50 ms instead of stepping.
 * Allocation-free; non-finite input samples become silence.
 */
class LoudnessGain(
    sampleRate: Int,
) {
    init {
        require(sampleRate in 8_000..384_000) { "unsupported sample rate $sampleRate" }
    }

    private val alpha = 1f - exp(-1f / max(1f, sampleRate * GLIDE_MS / 1000f))
    private var currentGain = 1f
    private var targetGain = 1f

    /** Total dB currently targeted (ReplayGain + preamp), for display. */
    var targetDb: Float = 0f
        private set

    fun setTarget(
        replayGainDb: Float,
        preampDb: Float,
    ) {
        val rg =
            if (replayGainDb.isFinite()) {
                replayGainDb.coerceIn(ReplayGainTags.MIN_GAIN_DB, ReplayGainTags.MAX_GAIN_DB)
            } else {
                0f
            }
        val preamp = if (preampDb.isFinite()) preampDb.coerceIn(MIN_PREAMP_DB, MAX_PREAMP_DB) else 0f
        targetDb = rg + preamp
        targetGain = 10f.pow(targetDb / 20f)
    }

    /** The gain stands at its target. */
    val settled: Boolean get() = currentGain == targetGain

    /** Jumps straight to the target (first track, format change). */
    fun snap() {
        currentGain = targetGain
    }

    fun process(
        buffer: FloatArray,
        offset: Int,
        frames: Int,
    ) {
        require(offset >= 0 && frames >= 0 && offset + frames * 2 <= buffer.size) {
            "buffer range out of bounds"
        }
        if (currentGain == 1f && targetGain == 1f) return
        var index = offset
        repeat(frames) {
            glide()
            val left = buffer[index]
            val right = buffer[index + 1]
            buffer[index] = if (left.isFinite()) left * currentGain else 0f
            buffer[index + 1] = if (right.isFinite()) right * currentGain else 0f
            index += 2
        }
    }

    /** One [frame] of a layout other than stereo, in place. */
    fun processFrame(frame: FloatArray, channels: Int) {
        if (currentGain == 1f && targetGain == 1f) return
        glide()
        for (c in 0 until channels) frame[c] *= currentGain
    }

    /**
     * One step nearer the target. This close, it's there; and so it is when the step is too small
     * for the number to change, which happens further out the higher the sample rate: the gain
     * stood just short of its target for good, and the effects never left the sound again.
     */
    private fun glide() {
        val next = currentGain + alpha * (targetGain - currentGain)
        currentGain = if (next == currentGain || kotlin.math.abs(targetGain - next) < 1e-4f) targetGain else next
    }

    companion object {
        const val MIN_PREAMP_DB = -15f
        const val MAX_PREAMP_DB = 15f
        private const val GLIDE_MS = 50f
    }
}

/**
 * EBU R128 loudness meter: K-weighted momentary (400 ms) and short-term
 * (3 s) loudness in LUFS, for the loudness card picture.
 *
 * Implementation notes:
 * - K-weighting is the two-stage BS.1770 pre-filter (high shelf + high
 *   pass), designed per sample rate from the published corner frequencies
 *   and Q values, so it stays correct at any rate.
 * - Energy is accumulated in 10 ms blocks into a fixed 300-block ring
 *   (3 s); momentary reads the newest 40 blocks, short-term all 300.
 *   Memory is bounded (~1.2 KB) and [process] allocates nothing.
 * - The meter only runs while fed; the integration layer feeds it only
 *   while the card is visible, so it costs nothing the rest of the time.
 */
class EbuR128Meter(
    private val sampleRate: Int,
) {
    init {
        require(sampleRate in 8_000..384_000) { "unsupported sample rate $sampleRate" }
    }

    private val shelfLeft = KWeightShelf(sampleRate)
    private val shelfRight = KWeightShelf(sampleRate)
    private val highPassLeft = KWeightHighPass(sampleRate)
    private val highPassRight = KWeightHighPass(sampleRate)

    private val blockFrames = max(1, sampleRate / 100)
    private val blockEnergy = DoubleArray(BLOCKS) // summed mean-square per block
    private var blockIndex = 0
    private var blocksFilled = 0
    private var currentBlockSum = 0.0
    private var currentBlockFrames = 0

    fun reset() {
        shelfLeft.reset()
        shelfRight.reset()
        highPassLeft.reset()
        highPassRight.reset()
        blockEnergy.fill(0.0)
        blockIndex = 0
        blocksFilled = 0
        currentBlockSum = 0.0
        currentBlockFrames = 0
    }

    /** Feeds interleaved stereo frames; does not modify the buffer. */
    fun process(
        buffer: FloatArray,
        offset: Int,
        frames: Int,
    ) {
        require(offset >= 0 && frames >= 0 && offset + frames * 2 <= buffer.size) {
            "buffer range out of bounds"
        }
        var index = offset
        repeat(frames) {
            val left = buffer[index]
            val right = buffer[index + 1]
            val weightedLeft =
                highPassLeft.process(
                    shelfLeft.process(if (left.isFinite()) left.toDouble() else 0.0),
                )
            val weightedRight =
                highPassRight.process(
                    shelfRight.process(if (right.isFinite()) right.toDouble() else 0.0),
                )
            currentBlockSum += weightedLeft * weightedLeft + weightedRight * weightedRight
            if (++currentBlockFrames >= blockFrames) {
                blockEnergy[blockIndex] = currentBlockSum / currentBlockFrames
                blockIndex = (blockIndex + 1) % BLOCKS
                if (blocksFilled < BLOCKS) blocksFilled++
                currentBlockSum = 0.0
                currentBlockFrames = 0
            }
            index += 2
        }
    }

    /** Momentary loudness (400 ms window), LUFS; floor -70 for silence. */
    fun momentaryLufs(): Float = loudness(MOMENTARY_BLOCKS)

    /** Short-term loudness (3 s window), LUFS; floor -70 for silence. */
    fun shortTermLufs(): Float = loudness(BLOCKS)

    private fun loudness(windowBlocks: Int): Float {
        val count = min(windowBlocks, blocksFilled)
        if (count == 0) return FLOOR_LUFS
        var sum = 0.0
        for (i in 1..count) {
            sum += blockEnergy[(blockIndex - i + BLOCKS * 2) % BLOCKS]
        }
        val meanSquare = sum / count
        if (meanSquare <= 0.0) return FLOOR_LUFS
        val lufs = (OFFSET_DB + 10.0 * log10(meanSquare)).toFloat()
        return max(FLOOR_LUFS, lufs)
    }

    companion object {
        const val FLOOR_LUFS = -70f
        private const val BLOCKS = 300
        private const val MOMENTARY_BLOCKS = 40
        private const val OFFSET_DB = -0.691
    }
}

/** BS.1770 stage 1: high shelf, f = 1681.97 Hz, G = +3.9998 dB, Q = 0.707175. */
internal class KWeightShelf(
    sampleRate: Int,
) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var z1 = 0.0
    private var z2 = 0.0

    init {
        val freq = 1681.974450955533
        val gainDb = 3.999843853973347
        val q = 0.7071752369554196
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2 * PI * freq / sampleRate
        val alpha = sin(w0) / (2 * q)
        val cw = cos(w0)
        val sa = 2 * sqrt(a) * alpha
        val a0 = (a + 1) - (a - 1) * cw + sa
        b0 = a * ((a + 1) + (a - 1) * cw + sa) / a0
        b1 = -2 * a * ((a - 1) + (a + 1) * cw) / a0
        b2 = a * ((a + 1) + (a - 1) * cw - sa) / a0
        a1 = 2 * ((a - 1) - (a + 1) * cw) / a0
        a2 = ((a + 1) - (a - 1) * cw - sa) / a0
    }

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return if (y.isFinite()) y else 0.0
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }
}

/** BS.1770 stage 2: high pass, f = 38.135 Hz, Q = 0.500327. */
internal class KWeightHighPass(
    sampleRate: Int,
) {
    private val b0: Double
    private val b1: Double
    private val b2: Double
    private val a1: Double
    private val a2: Double
    private var z1 = 0.0
    private var z2 = 0.0

    init {
        val freq = 38.13547087602444
        val q = 0.5003270373238773
        val w0 = 2 * PI * freq / sampleRate
        val alpha = sin(w0) / (2 * q)
        val cw = cos(w0)
        val a0 = 1 + alpha
        b0 = ((1 + cw) / 2) / a0
        b1 = (-(1 + cw)) / a0
        b2 = ((1 + cw) / 2) / a0
        a1 = (-2 * cw) / a0
        a2 = (1 - alpha) / a0
    }

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return if (y.isFinite()) y else 0.0
    }

    fun reset() {
        z1 = 0.0
        z2 = 0.0
    }
}
