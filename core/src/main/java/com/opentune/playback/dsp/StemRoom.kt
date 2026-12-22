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
 * Bounded by tier: the low tier places the two voices its splitter
 * sounds (sub and centre, the rest merged into them) with a shorter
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
    val voiceBudget: Int get() = if (tier == StemTier.LOW) 2 else splitter.stemCount

    /**
     * Stems that sound at this tier. On the low tier the splitter
     * merges voice and sides into the centre, so those stems are
     * silence by construction and are skipped whole — no placement,
     * no wall reflections, no history written for a voice that
     * cannot sound.
     */
    private val activeStem = BooleanArray(splitter.stemCount) { s ->
        tier != StemTier.LOW || s == Stem.SUB.ordinal || s == Stem.CENTRE.ordinal
    }

    // Placement and wall geometry depend only on where the stems
    // stand and the room's shape, not on the sample passing through.
    // They are worked out when those move — trigonometry, roots and
    // mirror paths once — and the per-frame work is ring reads and
    // multiply-adds against the standing coefficients. The wet
    // level still glides per frame and multiplies the wall gains.
    private val glide = glideAlpha()
    /** Behind dullness one-pole: 0.3 per sample at 48 kHz, the same time constant at any rate. */
    private val behindAlpha = 1f - 0.7f.pow(48_000f / sampleRate.coerceAtLeast(1))
    /** Tail tone one-pole: 0.7 per sample at 48 kHz, the same time constant at any rate. */
    private val tailToneAlpha = 1f - 0.3f.pow(48_000f / sampleRate.coerceAtLeast(1))
    private var geometryPlacements: List<StemPlacement>? = null
    private var geometryWidth = Float.NaN
    private var geometryDepth = Float.NaN
    private var geometryHeight = Float.NaN
    private var geometryAbsorption = Float.NaN
    private val targetAzimuth = FloatArray(splitter.stemCount)
    private val targetElevation = FloatArray(splitter.stemCount)
    private val targetDistance = FloatArray(splitter.stemCount)
    private val currentAzimuth = FloatArray(splitter.stemCount)
    private val currentElevation = FloatArray(splitter.stemCount)
    private val currentDistance = FloatArray(splitter.stemCount)
    private var targetWidth = 5f
    private var targetDepth = 6f
    private var targetHeight = 3f
    private var targetAbsorption = 0.35f
    private var currentWidth = 5f
    private var currentDepth = 6f
    private var currentHeight = 3f
    private var currentAbsorption = 0.35f
    private var geometryActive = false
    /** Geometry refreshes about every 0.15 ms, so the glide never steps audibly. */
    private val geometryEvery = maxOf(4, sampleRate / 6_400)
    private var sinceGeometry = geometryEvery
    private val fallbackPlacement = StemPlacement()
    private val placeSide = FloatArray(splitter.stemCount)
    private val placeLag = FloatArray(splitter.stemCount)
    private val placePanL = FloatArray(splitter.stemCount)
    private val placePanR = FloatArray(splitter.stemCount)
    private val placeShade = FloatArray(splitter.stemCount)
    private val placeDull = FloatArray(splitter.stemCount)
    private val placeLevel = FloatArray(splitter.stemCount)
    private val wallDelay = Array(splitter.stemCount) { FloatArray(6) }
    private val wallGainL = Array(splitter.stemCount) { FloatArray(6) }
    private val wallGainR = Array(splitter.stemCount) { FloatArray(6) }
    private var wallTone = 1f

    // Per stem, per ear: the direct sound's short ring for the far
    // ear's delay, its shadow and behind dullness, its height notch.
    // Sized by time so the full path around the head fits at any rate.
    private val earSlots = maxOf(16, sampleRate * 12 / 10_000 + 4)
    private val earRing = Array(splitter.stemCount) { Array(2) { FloatArray(earSlots) } }
    private var earAt = 0
    private val shadow = Array(splitter.stemCount) { FloatArray(2) }
    private val behind = Array(splitter.stemCount) { FloatArray(2) }
    private val notch = Array(splitter.stemCount) { Array(2) { Notch() } }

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
    private val tailDelayTarget = FloatArray(MAX_TAIL_LINES)
    private val tailFeedbackTarget = FloatArray(MAX_TAIL_LINES)
    private var tailAt = 0
    private var tailInput = 0f
    private var tailInputTarget = 0f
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
            snapGeometry(params)
            shapeTail(force = true)
            for (i in 0 until tailLineCount) {
                tailDelay[i] = tailDelayTarget[i]
                tailFeedback[i] = tailFeedbackTarget[i]
            }
            tailInput = tailInputTarget
            started = true
        }
        wet += (params.wet.coerceIn(0f, 1f) - wet) * glide
        glideGeometry(params)
        shapeTail()
        tailInput += (tailInputTarget - tailInput) * glide
        for (i in 0 until tailLineCount) {
            tailDelay[i] += (tailDelayTarget[i] - tailDelay[i]) * glide
            tailFeedback[i] += (tailFeedbackTarget[i] - tailFeedback[i]) * glide
        }

        var outL = 0f
        var outR = 0f
        var tailFeed = 0f
        for (s in 0 until splitter.stemCount) {
            if (!activeStem[s]) continue
            val placement = params.placements.getOrNull(s) ?: fallbackPlacement
            val gain = placement.gain.coerceIn(0f, 2f)
            // The stem as one voice: its own stereo is where it was
            // sorted from, its placement is where it now stands.
            val voice = (stems[s * 2] + stems[s * 2 + 1]) * 0.5f * gain
            echoRing[s][echoAt] = voice
            tailFeed += voice
            if (gain <= 0f) continue

            val side = placeSide[s]
            val level = placeLevel[s]

            // Far ear later, by the trip around the head.
            earRing[s][0][earAt] = voice
            earRing[s][1][earAt] = voice
            var heardL = if (side > 0f) readEar(s, 0, placeLag[s]) else voice
            var heardR = if (side < 0f) readEar(s, 1, placeLag[s]) else voice

            // Near ear louder, equal power across the head.
            heardL *= placePanL[s]
            heardR *= placePanR[s]

            // Far ear in the head's shadow.
            val shade = placeShade[s]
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
            val dull = placeDull[s]
            behind[s][0] += behindAlpha * (heardL - behind[s][0])
            behind[s][1] += behindAlpha * (heardR - behind[s][1])
            heardL = heardL * (1f - dull) + behind[s][0] * dull
            heardR = heardR * (1f - dull) + behind[s][1] * dull
            heardL = notch[s][0].process(heardL)
            heardR = notch[s][1].process(heardR)

            outL += heardL * level
            outR += heardR * level

            // The six walls answer.
            wallEchoes(s)
            outL += echoOut[0]
            outR += echoOut[1]
        }
        earAt = (earAt + 1) % earSlots
        echoAt = (echoAt + 1) % echoRing[0].size

        runTail(tailFeed / voiceBudget)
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
        tailInput = 0f
        tailInputTarget = 0f
        tailDelay.fill(0f)
        tailFeedback.fill(0f)
        tailDelayTarget.fill(0f)
        tailFeedbackTarget.fill(0f)
        started = false
        shapedFor = Float.NaN
        sinceShape = SHAPE_EVERY
        geometryPlacements = null
        geometryActive = false
        sinceGeometry = geometryEvery
    }

    /**
     * Copies the raw placements and room shape into the glide targets
     * when they move, returning whether anything changed. The geometry
     * below reads the gliding values, so a dragged stem or size glides
     * instead of stepping.
     */
    private fun syncGeometryTargets(params: StemRoomParams): Boolean {
        if (params.placements == geometryPlacements &&
            params.widthM == geometryWidth && params.depthM == geometryDepth &&
            params.heightM == geometryHeight && params.absorption == geometryAbsorption
        ) {
            return false
        }
        geometryPlacements = params.placements
        geometryWidth = params.widthM
        geometryDepth = params.depthM
        geometryHeight = params.heightM
        geometryAbsorption = params.absorption
        targetWidth = params.widthM.coerceIn(2f, 20f)
        targetDepth = params.depthM.coerceIn(2f, 20f)
        targetHeight = params.heightM.coerceIn(2f, 10f)
        targetAbsorption = params.absorption.coerceIn(0f, 1f)
        for (s in 0 until splitter.stemCount) {
            val placement = params.placements.getOrNull(s) ?: fallbackPlacement
            targetAzimuth[s] = placement.azimuthDeg.coerceIn(-180f, 180f)
            targetElevation[s] = placement.elevationDeg.coerceIn(-60f, 80f)
            targetDistance[s] = placement.distanceM.coerceIn(0.3f, 12f)
        }
        geometryActive = true
        return true
    }

    private fun snapGeometry(params: StemRoomParams) {
        syncGeometryTargets(params)
        currentWidth = targetWidth
        currentDepth = targetDepth
        currentHeight = targetHeight
        currentAbsorption = targetAbsorption
        for (s in 0 until splitter.stemCount) {
            currentAzimuth[s] = targetAzimuth[s]
            currentElevation[s] = targetElevation[s]
            currentDistance[s] = targetDistance[s]
        }
        geometryActive = false
        sinceGeometry = geometryEvery
        refreshGeometry()
    }

    /** Glides the room shape and stem spots, refreshing coefficients at block pace while moving. */
    private fun glideGeometry(params: StemRoomParams) {
        if (syncGeometryTargets(params)) sinceGeometry = geometryEvery
        if (!geometryActive) return
        currentWidth += (targetWidth - currentWidth) * glide
        currentDepth += (targetDepth - currentDepth) * glide
        currentHeight += (targetHeight - currentHeight) * glide
        currentAbsorption += (targetAbsorption - currentAbsorption) * glide
        var settled =
            abs(targetWidth - currentWidth) < GEOMETRY_EPSILON &&
                abs(targetDepth - currentDepth) < GEOMETRY_EPSILON &&
                abs(targetHeight - currentHeight) < GEOMETRY_EPSILON &&
                abs(targetAbsorption - currentAbsorption) < GEOMETRY_EPSILON
        for (s in 0 until splitter.stemCount) {
            currentAzimuth[s] += (targetAzimuth[s] - currentAzimuth[s]) * glide
            currentElevation[s] += (targetElevation[s] - currentElevation[s]) * glide
            currentDistance[s] += (targetDistance[s] - currentDistance[s]) * glide
            if (!settled) continue
            if (abs(targetAzimuth[s] - currentAzimuth[s]) >= GEOMETRY_EPSILON ||
                abs(targetElevation[s] - currentElevation[s]) >= GEOMETRY_EPSILON ||
                abs(targetDistance[s] - currentDistance[s]) >= GEOMETRY_EPSILON
            ) {
                settled = false
            }
        }
        if (settled) {
            currentWidth = targetWidth
            currentDepth = targetDepth
            currentHeight = targetHeight
            currentAbsorption = targetAbsorption
            for (s in 0 until splitter.stemCount) {
                currentAzimuth[s] = targetAzimuth[s]
                currentElevation[s] = targetElevation[s]
                currentDistance[s] = targetDistance[s]
            }
            geometryActive = false
        }
        if (settled || ++sinceGeometry >= geometryEvery) {
            sinceGeometry = 0
            refreshGeometry()
        }
    }

    /**
     * Works out the placement and wall coefficients from the gliding
     * room shape as it stands. The listener stands at the room's
     * centre, ears [EAR_HEIGHT_M] up; each wall mirrors the stem, and
     * the mirror's distance is the reflection's path. Level falls with
     * path and with what the wall swallowed; the mirror's side decides
     * the ears. Paths longer than the history holds are given no gain —
     * a room that large is a hall, and its first reflections arrive as
     * tail. Wall gains are stored without the wet level, which glides
     * per frame and multiplies them as they are heard.
     */
    private fun refreshGeometry() {
        val width = currentWidth
        val depth = currentDepth
        val height = currentHeight
        val absorption = currentAbsorption
        wallTone = 1f - absorption * 0.7f
        for (s in 0 until splitter.stemCount) {
            if (!activeStem[s]) continue
            val azimuth = currentAzimuth[s] * DEG
            val elevation = currentElevation[s] * DEG
            val horizontal = cos(elevation)
            val side = sin(azimuth) * horizontal
            val ahead = cos(azimuth) * horizontal
            val distance = currentDistance[s]
            placeSide[s] = side
            placeLag[s] = HEAD_RADIUS_M / SPEED_OF_SOUND *
                    (abs(azimuth) * horizontal + abs(side)) * sampleRate
            val angle = (side.coerceIn(-1f, 1f) + 1f) * (PI.toFloat() / 4f)
            placePanL[s] = cos(angle) * 1.22f
            placePanR[s] = sin(angle) * 1.22f
            placeShade[s] = abs(side) * 0.65f
            placeDull[s] = (-ahead).coerceAtLeast(0f) * 0.5f
            placeLevel[s] = 1f / (1f + 0.35f * (distance - 1f).coerceAtLeast(0f))
            // The notch climbs with elevation, and only bites away
            // from level, where the outer ear starts to shade.
            val elevationDeg = currentElevation[s]
            val notchFreq = 5_000f + 40f * elevationDeg
            val notchDepth = -7f * abs(elevationDeg) / 80f
            notch[s][0].shape(sampleRate, notchFreq, notchDepth)
            notch[s][1].shape(sampleRate, notchFreq, notchDepth)
            // Stem position relative to the listener: x right, y up, z ahead.
            val sx = sin(azimuth) * cos(elevation) * distance
            val sy = EAR_HEIGHT_M + sin(elevation) * distance
            val sz = cos(azimuth) * cos(elevation) * distance
            val reflect = 1f - absorption
            for (wall in 0 until 6) {
                // The stem mirrored in this wall, listener at the centre.
                val ix = when (wall) {
                    0 -> -width - sx
                    1 -> width - sx
                    else -> sx
                }
                val iy = when (wall) {
                    2 -> -sy
                    3 -> 2f * height - sy
                    else -> sy
                } - EAR_HEIGHT_M
                val iz = when (wall) {
                    4 -> -depth - sz
                    5 -> depth - sz
                    else -> sz
                }
                val path = sqrt(ix * ix + iy * iy + iz * iz).coerceAtLeast(0.1f)
                val delaySamples = path / SPEED_OF_SOUND * sampleRate
                wallDelay[s][wall] = delaySamples
                if (delaySamples >= echoRing[s].size - 2) {
                    wallGainL[s][wall] = 0f
                    wallGainR[s][wall] = 0f
                } else {
                    val heard = reflect / (1f + path)
                    val mirrorSide = (ix / path).coerceIn(-1f, 1f)
                    val mirrorAngle = (mirrorSide + 1f) * (PI.toFloat() / 4f)
                    wallGainL[s][wall] = heard * cos(mirrorAngle)
                    wallGainR[s][wall] = heard * sin(mirrorAngle)
                }
            }
        }
    }

    /**
     * Six first reflections for one stem, from the standing wall
     * coefficients: each wall's history read at its path delay,
     * scaled by its gain and the gliding wet level, dulled by how
     * much the walls swallowed.
     */
    private fun wallEchoes(stem: Int) {
        var echoL = 0f
        var echoR = 0f
        for (wall in 0 until 6) {
            val gainL = wallGainL[stem][wall]
            val gainR = wallGainR[stem][wall]
            if (gainL == 0f && gainR == 0f) continue
            val heard = readEcho(stem, wallDelay[stem][wall]) * wet
            echoL += heard * gainL
            echoR += heard * gainR
        }
        echoTone[stem][0] += wallTone * (echoL - echoTone[stem][0])
        echoTone[stem][1] += wallTone * (echoR - echoTone[stem][1])
        echoOut[0] = echoTone[stem][0]
        echoOut[1] = echoTone[stem][1]
    }

    /** Sets the tail's glide targets for the gliding room as it stands, at block pace. */
    private fun shapeTail(force: Boolean = false) {
        if (!force && ++sinceShape < SHAPE_EVERY) return
        sinceShape = 0
        val rt60 = sabineRt60(currentWidth, currentDepth, currentHeight, currentAbsorption)
        if (!force && rt60 == shapedFor) return
        shapedFor = rt60
        var meanSquare = 0f
        for (i in 0 until tailLineCount) {
            val seconds = TAIL_MS[i] / 1000f
            tailDelayTarget[i] = seconds * sampleRate
            val feedback = 10f.pow(-3f * seconds / rt60)
            tailFeedbackTarget[i] = feedback
            meanSquare += feedback * feedback / tailLineCount
        }
        // A longer ring piles up more of itself; even the feed out so
        // rooms differ in length, not in a level jump.
        tailInputTarget = sqrt((1f - meanSquare).coerceAtLeast(0.05f))
    }

    private fun runTail(feed: Float) {
        val input = finite(feed) * tailInput
        var sum = 0f
        for (i in 0 until tailLineCount) {
            val raw = readTail(i)
            // One line gone wrong is cleared alone; the room stands.
            tailTone[i] =
                if (raw.isFinite()) {
                    tailTone[i] + tailToneAlpha * (raw - tailTone[i])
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

    private fun readEar(
        stem: Int,
        channel: Int,
        lag: Float,
    ): Float {
        val ring = earRing[stem][channel]
        val whole = lag.toInt().coerceIn(0, earSlots - 2)
        val frac = lag - whole
        val a = ring[(earAt - whole + earSlots) % earSlots]
        val b = ring[(earAt - whole - 1 + earSlots) % earSlots]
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
        const val EAR_HEIGHT_M = 1.6f
        const val HEAD_RADIUS_M = 0.0875f
        const val SPEED_OF_SOUND = 343f

        /** First reflections past this path belong to the tail. */
        const val MAX_ECHO_SECONDS = 0.12f
        const val MAX_TAIL_LINES = 8
        const val SHAPE_EVERY = 256
        const val GEOMETRY_EPSILON = 0.001f

        /** Unlike lengths, so the tail never rings on one note. */
        val TAIL_MS = floatArrayOf(29.7f, 37.1f, 43.9f, 53.3f, 61.7f, 71.9f, 83.3f, 97.7f)
    }
}
