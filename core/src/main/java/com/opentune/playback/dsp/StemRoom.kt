package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Where one stem stands: angle around the listener, height, distance. */
data class StemPlacement(
    /** Degrees from straight ahead, negative left, positive right. */
    val azimuthDeg: Float = 0f,
    /** Degrees above the ears, negative below. */
    val elevationDeg: Float = 0f,
    /** Metres from the listener. */
    val distanceM: Float = 2f,
    /** 0 silences the stem; 1 is as sorted. */
    val gain: Float = 1f,
)

/**
 * The room the stems stand in, as one snapshot: its size in metres,
 * how much its walls swallow ([absorption] 0 bare to 1 dead), how
 * much of its answer is heard ([wet]), and where each stem stands,
 * in [Stem] order. The tail's length is not a knob here — it falls
 * out of the room's size and absorption by Sabine's law, so a bigger
 * or barer room rings longer because it is one, not because a slider
 * said so.
 */
data class StemRoomParams(
    val widthM: Float = 5f,
    val depthM: Float = 6f,
    val heightM: Float = 3f,
    val absorption: Float = 0.35f,
    val wet: Float = 0.5f,
    val placements: List<StemPlacement> = DEFAULT_PLACEMENTS,
) {
    companion object {
        /** Sub underfoot centre, voice ahead, centre behind it, sides wide. */
        val DEFAULT_PLACEMENTS: List<StemPlacement> =
            listOf(
                StemPlacement(azimuthDeg = 0f, elevationDeg = -20f, distanceM = 1.5f),
                StemPlacement(azimuthDeg = 0f, elevationDeg = 0f, distanceM = 1.8f),
                StemPlacement(azimuthDeg = 0f, elevationDeg = 5f, distanceM = 2.6f),
                StemPlacement(azimuthDeg = -55f, elevationDeg = 0f, distanceM = 2.4f),
                StemPlacement(azimuthDeg = 55f, elevationDeg = 0f, distanceM = 2.4f),
            )
    }
}

/**
 * Sabine's law: a room rings for 0.161 * volume / (surface *
 * absorption) seconds. Clamped to what a song can use, and to what
 * the tail below can hold.
 */
internal fun sabineRt60(
    widthM: Float,
    depthM: Float,
    heightM: Float,
    absorption: Float,
): Float {
    val volume = widthM * depthM * heightM
    val surface = 2f * (widthM * depthM + widthM * heightM + depthM * heightM)
    val swallowed = surface * absorption.coerceIn(0.05f, 1f)
    if (volume <= 0f || swallowed <= 0f) return 0.2f
    return (0.161f * volume / swallowed).coerceIn(0.2f, 4f)
}

/**
 * The stem room: the song is sorted into stems ([StemSplitter]), each
 * stem stands where it is placed, and the room answers around them.
 * The ears are modelled, not measured — a parametric head:
 *
 * - the far ear hears a stem later, by the time sound takes around a
 *   spherical head, read fractionally so moving a stem never clicks;
 * - quieter, and dulled above where a head shadows, the harder the
 *   side the deeper the shadow;
 * - height moves a notch in the treble, the cue the outer ear gives,
 *   its frequency rising with elevation, and softens the side cues
 *   toward overhead, where there is no left or right;
 * - behind is duller than ahead.
 *
 * It interpolates smoothly to any angle and any sample rate, and no
 * asset can fail to load; it also is not your ears, and will not
 * place a sound as surely as a measured set would for some listeners.
 * That trade is stated where the room is switched on.
 *
 * The walls answer with six first reflections, one per wall, each
 * from the stem's mirror image in that wall: arrival by the true
 * path length, level by distance and absorption, dulling by how
 * much the wall swallowed. The late tail is a small feedback network
 * whose ring is the room's Sabine time.
 *
 * Bounded by tier: the low tier places three voices with a shorter
 * tail, the rest five; every ring and state is fixed at construction
 * and the steady state allocates nothing. A non-finite sample is
 * heard as silence, and a tail line that ever goes non-finite is
 * cleared alone instead of poisoning the room.
 */
internal class StemRoom(
    private val sampleRate: Int,
    private val tier: StemTier = StemTier.MEDIUM,
) {
    private val splitter = StemSplitter(sampleRate, tier)
    private val stems = FloatArray(splitter.stemCount * 2)

    /** Frames of delay the sorting adds; the caller compensates or states it. */
    val latencyFrames: Int get() = splitter.latencyFrames

    /** Voices actually placed at this tier; merged stems ride their keeper. */
    val voiceBudget: Int get() = if (tier == StemTier.LOW) 3 else splitter.stemCount

    // Per stem, per ear: the direct sound's short ring for the far
    // ear's delay, its shadow and behind dullness, its height notch.
    private val earRing = Array(splitter.stemCount) { Array(2) { FloatArray(EAR_SLOTS) } }
    private var earAt = 0
    private val shadow = Array(splitter.stemCount) { FloatArray(2) }
    private val behind = Array(splitter.stemCount) { FloatArray(2) }
    private val notch = Array(splitter.stemCount) { Array(2) { Notch() } }
    private var notchKey = Float.NaN

    // Per stem mono history for the wall reflections.
    private val echoRing = Array(splitter.stemCount) { FloatArray(echoSlots()) }
    private var echoAt = 0
    private val echoTone = Array(splitter.stemCount) { FloatArray(2) }

    // The late tail: feedback lines of unlike lengths, mixed into
    // each other, rung for the room's Sabine time.
    private val tailLineCount =
        when (tier) {
            StemTier.LOW -> 4
            StemTier.MEDIUM -> 6
            StemTier.HIGH -> 8
        }
    private val tailLines = Array(MAX_TAIL_LINES) { FloatArray((sampleRate * 0.13f).toInt() + 8) }
    private val tailTone = FloatArray(MAX_TAIL_LINES)
    private val tailDelay = FloatArray(MAX_TAIL_LINES)
    private val tailFeedback = FloatArray(MAX_TAIL_LINES)
    private var tailAt = 0
    private var tailInput = 0f
    private var shapedFor = Float.NaN
    private var sinceShape = SHAPE_EVERY

    private var wet = 0f
    private val echoOut = FloatArray(2)
    private val tailOut = FloatArray(2)
    private var started = false

    /** Places one stereo frame's stems in the room, in place. */
    fun process(
        frame: FloatArray,
        params: StemRoomParams,
    ) {
        if (frame.size < 2 || sampleRate <= 0) return
        splitter.process(finite(frame[0]), finite(frame[1]), stems)
        if (!started) {
            wet = params.wet.coerceIn(0f, 1f)
            started = true
        }
        wet += (params.wet.coerceIn(0f, 1f) - wet) * glideAlpha()
        shapeTail(params)
        shapeNotches(params)

        var outL = 0f
        var outR = 0f
        var tailFeed = 0f
        for (s in 0 until splitter.stemCount) {
            val placement = params.placements.getOrNull(s) ?: StemPlacement()
            val gain = placement.gain.coerceIn(0f, 2f)
            // The stem as one voice: its own stereo is where it was
            // sorted from, its placement is where it now stands.
            val voice = (stems[s * 2] + stems[s * 2 + 1]) * 0.5f * gain
            echoRing[s][echoAt] = voice
            tailFeed += voice
            if (gain <= 0f) continue

            val azimuth = placement.azimuthDeg.coerceIn(-180f, 180f) * DEG
            val elevation = placement.elevationDeg.coerceIn(-60f, 80f) * DEG
            val horizontal = cos(elevation)
            val side = sin(azimuth) * horizontal
            val ahead = cos(azimuth) * horizontal
            val distance = placement.distanceM.coerceIn(0.3f, 12f)
            val level = 1f / (1f + 0.35f * (distance - 1f).coerceAtLeast(0f))

            // Far ear later, by the trip around the head.
            earRing[s][0][earAt] = voice
            earRing[s][1][earAt] = voice
            val lag =
                HEAD_RADIUS_M / SPEED_OF_SOUND *
                    (abs(azimuth) * horizontal + abs(side)) * sampleRate
            var heardL = if (side > 0f) readEar(s, 0, lag) else voice
            var heardR = if (side < 0f) readEar(s, 1, lag) else voice

            // Near ear louder, equal power across the head.
            val angle = (side.coerceIn(-1f, 1f) + 1f) * (PI.toFloat() / 4f)
            heardL *= cos(angle) * 1.22f
            heardR *= sin(angle) * 1.22f

            // Far ear in the head's shadow.
            val shade = abs(side) * 0.65f
            if (shade > 0.01f) {
                if (side > 0f) {
                    shadow[s][0] += (1f - shade) * (heardL - shadow[s][0])
                    heardL = shadow[s][0]
                    shadow[s][1] = heardR
                } else {
                    shadow[s][1] += (1f - shade) * (heardR - shadow[s][1])
                    heardR = shadow[s][1]
                    shadow[s][0] = heardL
                }
            } else {
                shadow[s][0] = heardL
                shadow[s][1] = heardR
            }

            // Behind duller; height notched.
            val dull = (-ahead).coerceAtLeast(0f) * 0.5f
            behind[s][0] += 0.3f * (heardL - behind[s][0])
            behind[s][1] += 0.3f * (heardR - behind[s][1])
            heardL = heardL * (1f - dull) + behind[s][0] * dull
            heardR = heardR * (1f - dull) + behind[s][1] * dull
            heardL = notch[s][0].process(heardL)
            heardR = notch[s][1].process(heardR)

            outL += heardL * level
            outR += heardR * level

            // The six walls answer.
            wallEchoes(s, placement, params)
            outL += echoOut[0]
            outR += echoOut[1]
        }
        earAt = (earAt + 1) % EAR_SLOTS
        echoAt = (echoAt + 1) % echoRing[0].size

        runTail(tailFeed / splitter.stemCount)
        frame[0] = outL + tailOut[0] * wet
        frame[1] = outR + tailOut[1] * wet
    }

    fun reset() {
        splitter.reset()
        earRing.forEach { stem -> stem.forEach { it.fill(0f) } }
        echoRing.forEach { it.fill(0f) }
        shadow.forEach { it.fill(0f) }
        behind.forEach { it.fill(0f) }
        echoTone.forEach { it.fill(0f) }
        notch.forEach { stem -> stem.forEach { it.reset() } }
        tailLines.forEach { it.fill(0f) }
        tailTone.fill(0f)
        earAt = 0
        echoAt = 0
        tailAt = 0
        started = false
        shapedFor = Float.NaN
        notchKey = Float.NaN
    }

    /**
     * Six first reflections for one stem. The listener stands at the
     * room's centre, ears [EAR_HEIGHT_M] up; the stem stands where
     * placed; each wall mirrors it, and the mirror's distance is the
     * reflection's path. Level falls with path and with what the wall
     * swallowed; the mirror's side decides the ears, dulled by the
     * wall. Paths longer than the history holds are simply not
     * heard — a room that large is a hall, and its first reflections
     * arrive as tail.
     */
    private fun wallEchoes(
        stem: Int,
        placement: StemPlacement,
        params: StemRoomParams,
    ) {
        val width = params.widthM.coerceIn(2f, 20f)
        val depth = params.depthM.coerceIn(2f, 20f)
        val height = params.heightM.coerceIn(2f, 10f)
        val absorption = params.absorption.coerceIn(0f, 1f)
        val azimuth = placement.azimuthDeg.coerceIn(-180f, 180f) * DEG
        val elevation = placement.elevationDeg.coerceIn(-60f, 80f) * DEG
        val distance = placement.distanceM.coerceIn(0.3f, 12f)
        // Stem position relative to the listener: x right, y up, z ahead.
        val sx = sin(azimuth) * cos(elevation) * distance
        val sy = EAR_HEIGHT_M + sin(elevation) * distance
        val sz = cos(azimuth) * cos(elevation) * distance
        var echoL = 0f
        var echoR = 0f
        val reflect = (1f - absorption) * wet
        for (wall in 0 until 6) {
            // The stem mirrored in this wall, listener at the centre.
            val ix =
                when (wall) {
                    0 -> -width - sx
                    1 -> width - sx
                    else -> sx
                }
            val iy =
                when (wall) {
                    2 -> -sy
                    3 -> 2f * height - sy
                    else -> sy
                } - EAR_HEIGHT_M
            val iz =
                when (wall) {
                    4 -> -depth - sz
                    5 -> depth - sz
                    else -> sz
                }
            val path = sqrt(ix * ix + iy * iy + iz * iz).coerceAtLeast(0.1f)
            val delaySamples = path / SPEED_OF_SOUND * sampleRate
            if (delaySamples >= echoRing[stem].size - 2) continue
            val heard = readEcho(stem, delaySamples) * reflect / (1f + path)
            val side = (ix / path).coerceIn(-1f, 1f)
            val angle = (side + 1f) * (PI.toFloat() / 4f)
            echoL += heard * cos(angle)
            echoR += heard * sin(angle)
        }
        // Walls swallow treble first: the answer is dulled by how
        // much they took, one state a side.
        val tone = 1f - absorption * 0.7f
        echoTone[stem][0] += tone * (echoL - echoTone[stem][0])
        echoTone[stem][1] += tone * (echoR - echoTone[stem][1])
        echoOut[0] = echoTone[stem][0]
        echoOut[1] = echoTone[stem][1]
    }

    /** Sizes the tail for the room as it stands, at block pace. */
    private fun shapeTail(params: StemRoomParams) {
        val rt60 = sabineRt60(params.widthM, params.depthM, params.heightM, params.absorption)
        if (++sinceShape < SHAPE_EVERY && rt60 == shapedFor) return
        sinceShape = 0
        shapedFor = rt60
        var meanSquare = 0f
        for (i in 0 until tailLineCount) {
            val seconds = TAIL_MS[i] / 1000f
            tailDelay[i] = seconds * sampleRate
            tailFeedback[i] = 10f.pow(-3f * seconds / rt60)
            meanSquare += tailFeedback[i] * tailFeedback[i] / tailLineCount
        }
        // A longer ring piles up more of itself; even the feed out so
        // rooms differ in length, not in a level jump.
        tailInput = sqrt((1f - meanSquare).coerceAtLeast(0.05f))
    }

    private fun runTail(feed: Float) {
        val input = finite(feed) * tailInput
        var sum = 0f
        for (i in 0 until tailLineCount) {
            val raw = readTail(i)
            // One line gone wrong is cleared alone; the room stands.
            tailTone[i] =
                if (raw.isFinite()) {
                    tailTone[i] + 0.7f * (raw - tailTone[i])
                } else {
                    tailLines[i].fill(0f)
                    0f
                }
            sum += tailTone[i] * tailFeedback[i]
        }
        var tailL = 0f
        var tailR = 0f
        for (i in 0 until tailLineCount) {
            val out = tailTone[i] * tailFeedback[i]
            tailLines[i][tailAt] = input + out - 2f * sum / tailLineCount
            if (i % 2 == 0) tailL += out else tailR += out
        }
        tailAt = (tailAt + 1) % tailLines[0].size
        val even = 2f / tailLineCount
        tailOut[0] = tailL * even
        tailOut[1] = tailR * even
    }

    /** Height notches follow the placements, reshaped only when they move. */
    private fun shapeNotches(params: StemRoomParams) {
        var key = 0f
        for (s in 0 until splitter.stemCount) {
            key = key * 31f + (params.placements.getOrNull(s)?.elevationDeg ?: 0f)
        }
        if (key == notchKey) return
        notchKey = key
        for (s in 0 until splitter.stemCount) {
            val elevation =
                (params.placements.getOrNull(s)?.elevationDeg ?: 0f)
                    .coerceIn(-60f, 80f)
            // The notch climbs with elevation, and only bites away
            // from level, where the outer ear starts to shade.
            val freq = 5_000f + 40f * elevation
            val depthDb = -7f * abs(elevation) / 80f
            notch[s][0].shape(sampleRate, freq, depthDb)
            notch[s][1].shape(sampleRate, freq, depthDb)
        }
    }

    private fun readEar(
        stem: Int,
        channel: Int,
        lag: Float,
    ): Float {
        val ring = earRing[stem][channel]
        val whole = lag.toInt().coerceIn(0, EAR_SLOTS - 2)
        val frac = lag - whole
        val a = ring[(earAt - whole + EAR_SLOTS) % EAR_SLOTS]
        val b = ring[(earAt - whole - 1 + EAR_SLOTS) % EAR_SLOTS]
        return a + (b - a) * frac
    }

    private fun readEcho(
        stem: Int,
        lag: Float,
    ): Float {
        val ring = echoRing[stem]
        val whole = lag.toInt().coerceIn(0, ring.size - 2)
        val frac = lag - whole
        val a = ring[(echoAt - whole + ring.size) % ring.size]
        val b = ring[(echoAt - whole - 1 + ring.size) % ring.size]
        return a + (b - a) * frac
    }

    private fun readTail(line: Int): Float {
        val ring = tailLines[line]
        val whole = tailDelay[line].toInt().coerceIn(0, ring.size - 2)
        val frac = tailDelay[line] - whole
        val a = ring[(tailAt - whole + ring.size) % ring.size]
        val b = ring[(tailAt - whole - 1 + ring.size) % ring.size]
        return a + (b - a) * frac
    }

    private fun echoSlots(): Int = (sampleRate * MAX_ECHO_SECONDS).toInt().coerceIn(1_024, 65_536)

    /** About 20 ms to glide to a dragged value, at any sample rate. */
    private fun glideAlpha(): Float = (1.0 - exp(-1.0 / (0.020 * sampleRate))).toFloat()

    private fun finite(x: Float): Float = if (x.isFinite()) x else 0f

    /** One peaking section for the height notch, state kept across reshapes. */
    private class Notch {
        private var b0 = 1.0
        private var b1 = 0.0
        private var b2 = 0.0
        private var a1 = 0.0
        private var a2 = 0.0
        private var z1 = 0.0
        private var z2 = 0.0

        fun shape(
            sampleRate: Int,
            freqHz: Float,
            gainDb: Float,
        ) {
            val freq = freqHz.toDouble().coerceIn(1_000.0, sampleRate * 0.45)
            val a = 10.0.pow(gainDb / 40.0)
            val w0 = 2 * PI * freq / sampleRate
            val alpha = sin(w0) / (2 * 2.0)
            val cw = cos(w0)
            val a0 = 1 + alpha / a
            b0 = (1 + alpha * a) / a0
            b1 = -2 * cw / a0
            b2 = (1 - alpha * a) / a0
            a1 = -2 * cw / a0
            a2 = (1 - alpha / a) / a0
        }

        fun process(x: Float): Float {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            return y.toFloat()
        }

        fun reset() {
            z1 = 0.0
            z2 = 0.0
        }
    }

    private companion object {
        const val DEG = PI.toFloat() / 180f
        const val EAR_SLOTS = 512
        const val EAR_HEIGHT_M = 1.6f
        const val HEAD_RADIUS_M = 0.0875f
        const val SPEED_OF_SOUND = 343f

        /** First reflections past this path belong to the tail. */
        const val MAX_ECHO_SECONDS = 0.12f
        const val MAX_TAIL_LINES = 8
        const val SHAPE_EVERY = 256

        /** Unlike lengths, so the tail never rings on one note. */
        val TAIL_MS = floatArrayOf(29.7f, 37.1f, 43.9f, 53.3f, 61.7f, 71.9f, 83.3f, 97.7f)
    }
}
