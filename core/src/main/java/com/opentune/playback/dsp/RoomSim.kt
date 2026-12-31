package com.opentune.playback.dsp

import com.opentune.data.settings.ReverbLevel
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Where the music stands in the 3D room, as one immutable snapshot.
 * [azimuth] -1 hard left..1 hard right, [front] 1 at the front wall..-1
 * behind the listener, [distance] in room units (about 1 at the default
 * placing, height counted in), [elevation] the sine of the angle above
 * the listener's ears — 1 overhead, -1 underfoot, 0 level — and the
 * room itself: [size] scales the echoes' arrival, [wet] their level,
 * [damping] how much treble they lose, [decay] how many seconds the
 * late tail rings, [tail] how much of it is heard. With [placed] false
 * there is no placing at all — the direct stereo stands exactly as it
 * arrived, no mono fold, no ear cues, no distance — and only the
 * echoes and the tail are added around it: that is the reverb, rung
 * on this same engine instead of a second one beside it.
 */
data class RoomParams(
    val azimuth: Float = 0f,
    val front: Float = 0.6f,
    val distance: Float = 1f,
    val elevation: Float = 0f,
    val size: Float = 1f,
    val wet: Float = 0.5f,
    val damping: Float = 0.5f,
    val decay: Float = 1.1f,
    val tail: Float = 0.42f,
    val preDelayMs: Float = 20f,
    /** False is reverb only: direct sound untouched, echoes and tail added. */
    val placed: Boolean = true,
)

/**
 * This reverb level as the room engine hears it, [amount] of it heard
 * (0 none, 1 as tuned, up to 1.5): the echoes and the tail scale
 * together, the ring's length stays the level's own. Null when there
 * is nothing to hear — off, or turned down to nothing — so the chain
 * stays neutral instead of running an engine that adds silence.
 */
fun ReverbLevel.roomParams(amount: Float, preDelayMs: Float = 20f): RoomParams? {
    if (this == ReverbLevel.OFF) return null
    val heard = amount.coerceIn(0f, 1.5f)
    if (heard <= 0f) return null
    return RoomParams(
        size = size, wet = wet * heard, damping = damping,
        decay = decay, tail = tail * heard, preDelayMs = preDelayMs, placed = false,
    )
}

/**
 * The 3D room for headphones: the song plays from one place in a room
 * and is heard from another, both placed by hand in Audio Lab. The cues
 * are the ones ears actually use, kept light enough for any phone:
 *
 * - left and right: the near ear hears it louder (equal-power panning)
 *   and up to 0.65 ms sooner (a fractional delay, read interpolated so
 *   dragging never clicks), the far ear duller in the head's shadow;
 * - behind: duller again, the further back the more;
 * - height: above or below the ears the side cues soften toward the
 *   middle — overhead has no left or right — and the treble dulls a
 *   little either way, the way ears and shoulders shade it; the
 *   extra distance a raised source stands at is already counted
 *   in [RoomParams.distance], so it is quieter for that too. This
 *   is an honest shading, not a measured pinna response: it tells
 *   the ears "not level", and never claims more;
 * - distance: quieter and a little darker the further away it stands,
 *   a touch louder and brighter close up;
 * - the room: eight early echoes off the walls, alternating ears,
 *   arriving later in a bigger room and losing treble as they come;
 * - the tail: sixteen feedback lines of unlike lengths, mixed into
 *   each other so the sound keeps circulating for as long as the
 *   room rings — half a second in a studio, seconds in a hall — with
 *   the bass holding longer than the treble, the way real rooms shed
 *   high sound into their walls (see [TailEngine]). Early echoes
 *   alone fuse with the note and only colour it; the tail is what
 *   the ear hears as the room itself.
 *
 * Every parameter glides to its new value over about 30 ms, so dragging
 * the source around the room moves the sound smoothly instead of in
 * steps. Bounded by construction: two fixed ring buffers, no allocation
 * after construction, a handful of operations per sample.
 *
 * It is a placement, not a measured room: no impulse response was
 * recorded for it, and on speakers the ear cues mostly cancel — it is
 * made for headphones, and says so where it is switched on.
 */
internal class RoomSim(
    private val sampleRate: Int,
    /** True for a placement-only engine: the direct cues run, the room answer is never kept. */
    private val placementOnly: Boolean = false,
) {
    // Rings are sized by time, not by samples: the same room at any
    // rate, with the longest echo and the full ear lag fitting at
    // 192 kHz where fixed rings used to truncate them.
    private val earSlots = maxOf(16, sampleRate * 8 / 10_000 + 4)
    private val roomSlots = maxOf(1024, sampleRate * 160 / 1000)
    private val ear = Array(2) { FloatArray(earSlots) }
    private var earAt = 0
    /** One ring a channel, so unplaced reverb echoes keep the stereo they were fed. */
    private val room = Array(2) { FloatArray(if (placementOnly) 0 else roomSlots) }

    /**
     * The tone poles below were tuned as per-sample coefficients at
     * 48 kHz. A pole keeps its time constant at another rate when it is
     * raised to 48000/rate, so the room darkens the same at 192 kHz
     * instead of turning four times brighter. At 48 kHz every value
     * here is exactly what it was.
     */
    private val rateRatio = 48_000f / sampleRate.coerceAtLeast(1)

    private fun poleAlpha(pole48: Float): Float = 1f - pole48.coerceIn(0f, 1f).pow(rateRatio)

    private val behindAlpha = poleAlpha(0.7f)
    private val heightAlpha = poleAlpha(0.75f)
    private val airAlpha = poleAlpha(0.65f)

    /** Every placed parameter glides over about 30 ms, at any rate. */
    private val glide = glideAlpha(30f, sampleRate)
    private var roomAt = 0
    private val shadow = FloatArray(2)
    private val behind = FloatArray(2)
    private val heightTone = FloatArray(2)
    private val air = FloatArray(2)
    private val pinnaNotch = Array(2) { PinnaFilter() }
    private val echoTone = FloatArray(2)
    private val tailEngine: TailEngine? = if (placementOnly) null else TailEngine(sampleRate)
    private var sinceTailShape = TAIL_SHAPE_EVERY - 1

    // Where the sound is heard from now, gliding toward the placed spot.
    private var azimuth = 0f
    private var front = 0.6f
    private var distance = 1f
    private var elevation = 0f
    private var wet = 0f
    private var size = 1f
    private var damping = 0.5f
    private var decay = 1.1f
    private var tail = 0f
    private var preDelayMs = 20f
    /** 1 placed, 0 unplaced; glides so switching between room and reverb crossfades. */
    private var placedMix = 0f
    private var started = false

    // The placed cues and echo geometry depend only on the gliding
    // parameters, which move over about 30 ms. Their trigonometry
    // and pole shapes are worked out every [COEFF_EVERY] frames
    // instead of on every frame; between refreshes the coefficients
    // stand, and a refresh steps them by less than the glide moved
    // in that span, far under a click.
    private var sinceCoeff = COEFF_EVERY - 1
    private var coeffPlaced: Boolean? = null
    private var coeffSide = 0f
    private var coeffLag = 0f
    private var coeffPanL = 1f
    private var coeffPanR = 1f
    private var coeffShade = 0f
    private var coeffShadowAlpha = 0f
    private var coeffDull = 0f
    private var coeffOffLevel = 0f
    private var coeffLevel = 1f
    private var coeffAirMix = 0f
    private var coeffEchoLevel = 0f
    private var coeffTone = 0f

    // The echoes' and pre-delay's read points: whole samples back, and the rest.
    private val tapWhole = IntArray(TAP_MS.size)
    private val tapFrac = FloatArray(TAP_MS.size)
    private var preDelayWhole = 1
    private var preDelayFrac = 0f

    /**
     * True once the glide to [settledFor] has run out and everything
     * drawn from it stands. Until the room is asked to move again,
     * working it out would give the same figures frame after frame.
     */
    private var settled = false
    private var settledFor: RoomParams? = null

    /** Frames gone by settled (whole rounds left out), so the refreshes below keep their pace once the room moves again. */
    private var stood = 0

    /**
     * Moves [frame] (stereo, in place) into the room at [params].
     * With [wetOnly] the direct sound is left out and only the
     * room's answer — early echoes and late tail — is written: the
     * shape a mixer send return needs, where the dry sound already
     * stands beside it. The engine's state is fed exactly as in
     * series either way, so the tail rings on unchanged when the
     * routing switches; only the direct term is omitted, never
     * subtracted back out of a placed direct sound that was panned,
     * delayed and shaded on its way through.
     */
    fun process(frame: FloatArray, params: RoomParams, wetOnly: Boolean = false) {
        // A non-finite sample is silence for that frame, never state:
        // the rings, tone poles and tail below would otherwise carry
        // it forever, and the room would stay silent for the song.
        if (!frame[0].isSound()) frame[0] = 0f
        if (!frame[1].isSound()) frame[1] = 0f
        if (!started) {
            // First sample after switching on: start at the placed spot,
            // not glide in from wherever the last song left it.
            azimuth = params.azimuth; front = params.front; distance = params.distance
            elevation = params.elevation
            wet = params.wet; size = params.size; damping = params.damping
            decay = params.decay; tail = params.tail
            preDelayMs = params.preDelayMs.coerceIn(0f, 100f)
            placedMix = if (params.placed) 1f else 0f
            if (!placementOnly) shapeTail()
            started = true
        }
        if (!settled || params !== settledFor) move(params) else stood = (stood + 1) % TAIL_SHAPE_EVERY

        // The direct sound. Placed, it is mostly one voice standing in
        // the room, a little stereo kept, and the ear cues below move
        // it to its spot. Unplaced — reverb — it stands exactly as it
        // arrived, channel for channel, and only the room's answer is
        // added around it further down. Between the two shapes the
        // direct term crossfades over the same glide.
        val mono = (frame[0] + frame[1]) * 0.5f
        var outL = frame[0]
        var outR = frame[1]
        val l = mono * 0.85f + frame[0] * 0.15f
        val r = mono * 0.85f + frame[1] * 0.15f
        ear[0][earAt] = l
        ear[1][earAt] = r
        if (!wetOnly && placedMix > 0.0001f) {
            // Height softens every horizontal cue by the cosine of
            // the elevation angle: straight overhead or underfoot
            // there is no left, right or behind left to hear, and
            // level with the ears nothing changes. The coefficients
            // stand between refreshes (see refreshCoefficients).
            val side = coeffSide

            // The far ear hears it later, by up to about 0.65 ms.
            var placedL = if (side > 0f) readEar(0, coeffLag) else l
            var placedR = if (side < 0f) readEar(1, coeffLag) else r

            // The near ear louder, equal power across the head.
            placedL *= coeffPanL
            placedR *= coeffPanR

            // The far ear in the head's shadow: duller the harder the side.
            if (coeffShade > 0.01f) {
                val shadowAlpha = coeffShadowAlpha
                if (side > 0f) {
                    shadow[0] += shadowAlpha * (placedL - shadow[0]); placedL = shadow[0]; shadow[1] = placedR
                } else {
                    shadow[1] += shadowAlpha * (placedR - shadow[1]); placedR = shadow[1]; shadow[0] = placedL
                }
            } else {
                shadow[0] = placedL; shadow[1] = placedR
            }

            // Behind the listener: duller, deeper the further back.
            val dull = coeffDull
            behind[0] += behindAlpha * (placedL - behind[0])
            behind[1] += behindAlpha * (placedR - behind[1])
            placedL = placedL * (1f - dull) + behind[0] * dull
            placedR = placedR * (1f - dull) + behind[1] * dull

            // Above or below the ears: duller either way, the further
            // off level the more — ears and shoulders shade the treble
            // of a sound that is not beside them. Level, it is untouched.
            val offLevel = coeffOffLevel
            heightTone[0] += heightAlpha * (placedL - heightTone[0])
            heightTone[1] += heightAlpha * (placedR - heightTone[1])
            placedL = placedL * (1f - offLevel) + heightTone[0] * offLevel
            placedR = placedR * (1f - offLevel) + heightTone[1] * offLevel

            // Pinna spectral notch filter for HRTF elevation & front/back discrimination.
            placedL = pinnaNotch[0].process(placedL)
            placedR = pinnaNotch[1].process(placedR)

            // Distance: further is quieter and darker, closer a touch nearer.
            val level = coeffLevel
            val airMix = coeffAirMix
            air[0] += airAlpha * (placedL - air[0])
            air[1] += airAlpha * (placedR - air[1])
            placedL = (placedL * (1f - airMix) + air[0] * airMix) * level
            placedR = (placedR * (1f - airMix) + air[1] * airMix) * level

            outL = frame[0] + (placedL - frame[0]) * placedMix
            outR = frame[1] + (placedR - frame[1]) * placedMix
        }
        if (++earAt == earSlots) earAt = 0
        if (placementOnly) {
            // A placement engine stands beside a wet-only send: it
            // carries the direct term alone, the dry lane of a mixer.
            frame[0] = outL
            frame[1] = outR
            if (!frame[0].isSound() || !frame[1].isSound()) {
                reset()
                frame[0] = 0f
                frame[1] = 0f
            }
            return
        }

        // The room answers: early echoes off the walls, alternating ears,
        // later and quieter as they come, darker with damping. Further
        // away, more of what is heard is the room and less the source.
        // Placed, both rings carry the one voice; unplaced, each
        // carries its own channel, so the echoes keep the stereo.
        room[0][roomAt] = frame[0] + (mono - frame[0]) * placedMix
        room[1][roomAt] = frame[1] + (mono - frame[1]) * placedMix
        var echoL = 0f
        var echoR = 0f
        val roomL = room[0]
        val roomR = room[1]
        val gains = TAP_GAINS
        val echoLevel = coeffEchoLevel
        for (i in 0 until gains.size step 2) {
            echoL += roomL.between(0, roomSlots, roomAt - tapWhole[i], tapFrac[i]) * gains[i] * echoLevel
            echoR += roomR.between(0, roomSlots, roomAt - tapWhole[i + 1], tapFrac[i + 1]) * gains[i + 1] * echoLevel
        }
        if (++roomAt == roomSlots) roomAt = 0
        val tone = coeffTone
        echoTone[0] += tone * (echoL - echoTone[0])
        echoTone[1] += tone * (echoR - echoTone[1])

        // The late tail, fed a little after the note — later in a
        // bigger room — so the direct sound stays clear of it. The
        // tail is diffuse: fed the two channels together, which
        // placed is the one voice again, exactly as before. The early
        // echoes pass through the engine's allpass diffusers on their
        // way out, so the taps arrive smeared instead of discrete.
        val feed =
            (
                roomL.between(0, roomSlots, roomAt - preDelayWhole, preDelayFrac) +
                    roomR.between(0, roomSlots, roomAt - preDelayWhole, preDelayFrac)
            ) * 0.5f
        val tail = tailEngine ?: return
        tail.process(feed)

        val wetL = tail.diffuse(0, echoTone[0]) + tail.wetLeft
        val wetR = tail.diffuse(1, echoTone[1]) + tail.wetRight
        frame[0] = if (wetOnly) wetL else outL + wetL
        frame[1] = if (wetOnly) wetR else outR + wetR
        if (!frame[0].isSound() || !frame[1].isSound()) {
            // Something inside went non-finite anyway — a gliding
            // parameter, a tone pole: this frame is silence and the
            // engine starts clean on the next, rather than ringing
            // poison for the rest of the song.
            reset()
            frame[0] = 0f
            frame[1] = 0f
        }
    }

    /** Glides every parameter one frame toward [params] and refreshes what is drawn from them. */
    private fun move(params: RoomParams) {
        val preDelay = params.preDelayMs.coerceIn(0f, 100f)
        val placedTarget = if (params.placed) 1f else 0f
        var moved = params.placed != coeffPlaced
        fun glided(
            from: Float,
            to: Float,
        ): Float {
            val now = from + (to - from) * glide
            if (now != from) moved = true
            return now
        }
        azimuth = glided(azimuth, params.azimuth)
        front = glided(front, params.front)
        distance = glided(distance, params.distance)
        elevation = glided(elevation, params.elevation)
        wet = glided(wet, params.wet)
        size = glided(size, params.size)
        damping = glided(damping, params.damping)
        decay = glided(decay, params.decay)
        tail = glided(tail, params.tail)
        preDelayMs = glided(preDelayMs, preDelay)
        placedMix = glided(placedMix, placedTarget)
        if (abs(placedTarget - placedMix) < 0.0001f) placedMix = placedTarget
        settled = !moved
        settledFor = params
        // The tail's shape follows the gliding room, reshaped at block
        // pace and only while it is actually moving, never per sample.
        // A glide's last frame refreshes both, so what stands is its end.
        sinceTailShape = (sinceTailShape + stood) % TAIL_SHAPE_EVERY + 1
        sinceCoeff = (sinceCoeff + stood) % COEFF_EVERY + 1
        stood = 0
        if (!placementOnly && (sinceTailShape == TAIL_SHAPE_EVERY || settled)) shapeTail()
        if (coeffPlaced != params.placed) {
            coeffPlaced = params.placed
            sinceCoeff = 0
            refreshCoefficients()
        } else if (sinceCoeff == COEFF_EVERY || settled) {
            refreshCoefficients()
        }
        // Taps and pre-delay are linear in the gliding size and
        // pre-delay, so they follow every frame and are read
        // fractionally instead of stepping at the coefficient refresh.
        for (i in TAP_MS.indices) {
            val lag = roomLag(TAP_MS[i] * size * sampleRate / 1000f)
            tapWhole[i] = lag.toInt()
            tapFrac[i] = lag - tapWhole[i]
        }
        val lag = roomLag((preDelayMs + 10f * size) * sampleRate / 1000f)
        preDelayWhole = lag.toInt()
        preDelayFrac = lag - preDelayWhole
    }

    /** A lag the room's ring can answer; one that is no number at all reads the newest sample. */
    private fun roomLag(lag: Float): Float = if (lag >= 1f) minOf(lag, (roomSlots - 2).toFloat()) else 1f

    /**
     * Works out the placed cues and echo geometry from the gliding
     * parameters as they stand: side and ahead softened by height,
     * the far ear's lag and shadow, equal-power pan, behind and
     * height dullness, distance level and air, the echo level and
     * tap delays, the echo tone and the tail's pre-delay.
     */
    private fun refreshCoefficients() {
        val placed = placedMix.coerceIn(0f, 1f)
        val horizontal = sqrt((1f - elevation * elevation).coerceAtLeast(0f))
        val side = azimuth * horizontal
        val ahead = front * horizontal
        coeffSide = side
        coeffLag = abs(side) * 0.00065f * sampleRate
        val angle = (side.coerceIn(-1f, 1f) + 1f) * (PI.toFloat() / 4f)
        coeffPanL = cos(angle) * 1.22f
        coeffPanR = sin(angle) * 1.22f
        coeffShade = abs(side) * 0.65f
        coeffShadowAlpha = poleAlpha(coeffShade)
        coeffDull = (-ahead).coerceAtLeast(0f) * 0.5f
        coeffOffLevel = abs(elevation) * 0.45f
        val far = (distance - 0.6f).coerceAtLeast(0f)
        val near = (0.6f - distance).coerceAtLeast(0f)
        coeffLevel = (1f / (1f + 0.38f * far)) * (1f + 0.25f * near)
        coeffAirMix = (far * 0.22f).coerceAtMost(0.45f)
        // Placed, further away more of what is heard is the room;
        // unplaced there is no distance, and wet means wet. Between
        // the two shapes the echo level follows the same crossfade.
        val placedEcho = 0.55f + 0.45f * (distance / 2f).coerceAtMost(1f)
        coeffEchoLevel = wet * (1f + (placedEcho - 1f) * placed)
        coeffTone = poleAlpha(damping.coerceIn(0f, 1f) * 0.75f)

        if (placed > 0.001f) {
            val fs = sampleRate.toDouble()
            val notchHz = (6500.0 + 2500.0 * elevation).coerceIn(4000.0, 11000.0)
            val notchDepth = if (ahead < 0f) -7.5 else -4.5 * abs(elevation).toDouble()
            pinnaNotch[0].updateNotch(fs, notchHz, 2.2, notchDepth)
            pinnaNotch[1].updateNotch(fs, notchHz, 2.2, notchDepth)
        }
    }

    /** Shapes the tail for the room as it stands now. */
    private fun shapeTail() {
        tailEngine?.shape(size, damping, decay, tail)
    }

    /** The ear's ring [lag] samples back, read between samples so a moving lag never clicks. */
    private fun readEar(channel: Int, lag: Float): Float {
        val whole = lag.toInt().coerceIn(0, earSlots - 2)
        return ear[channel].between(0, earSlots, earAt - whole, lag - whole)
    }

    fun reset() {
        ear.forEach { it.fill(0f) }
        room.forEach { it.fill(0f) }
        shadow.fill(0f); behind.fill(0f); heightTone.fill(0f); air.fill(0f); echoTone.fill(0f)
        pinnaNotch.forEach { it.reset() }
        tailEngine?.reset()
        started = false
        settled = false
        settledFor = null
        stood = 0
        sinceCoeff = COEFF_EVERY - 1
        coeffPlaced = null
        placedMix = 0f
        preDelayMs = 20f
        sinceTailShape = TAIL_SHAPE_EVERY - 1
    }

    /** A swept pinna notch filter for 3D elevation and front/back HRTF spectral cues. */
    private class PinnaFilter {
        private var b0 = 1.0; private var b1 = 0.0; private var b2 = 0.0; private var a1 = 0.0; private var a2 = 0.0
        private var z1 = 0.0; private var z2 = 0.0

        fun process(x: Float): Float {
            val xd = x.toDouble()
            val y = b0 * xd + z1
            z1 = b1 * xd - a1 * y + z2
            z2 = b2 * xd - a2 * y
            if (!(abs(y) + abs(z1) + abs(z2) <= Double.MAX_VALUE)) {
                reset()
                return 0f
            }
            return y.toFloat()
        }

        fun reset() { z1 = 0.0; z2 = 0.0 }

        fun updateNotch(fs: Double, freqHz: Double, q: Double, gainDb: Double) {
            val a = 10.0.pow(gainDb / 40.0)
            // Kept under half the sample rate: above it the filter runs away, into full-scale noise.
            val w0 = 2 * PI * freqHz.coerceAtMost(0.45 * fs) / fs
            val alpha = sin(w0) / (2 * q)
            val cw = cos(w0)
            val a0 = 1 + alpha / a
            b0 = (1 + alpha * a) / a0
            b1 = -2 * cw / a0
            b2 = (1 - alpha * a) / a0
            a1 = -2 * cw / a0
            a2 = (1 - alpha / a) / a0
        }
    }

    private companion object {
        val TAP_MS = floatArrayOf(6.1f, 9.7f, 14.3f, 19.9f, 27.7f, 36.1f, 47.3f, 61.9f)
        val TAP_GAINS = floatArrayOf(0.16f, 0.14f, 0.11f, 0.095f, 0.07f, 0.055f, 0.04f, 0.03f)
        const val TAIL_SHAPE_EVERY = 256

        /** Frames between coefficient refreshes: under a millisecond at 48 kHz. */
        const val COEFF_EVERY = 32
    }
}
