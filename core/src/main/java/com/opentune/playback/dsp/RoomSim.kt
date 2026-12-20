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
fun ReverbLevel.roomParams(amount: Float): RoomParams? {
    if (this == ReverbLevel.OFF) return null
    val heard = amount.coerceIn(0f, 1.5f)
    if (heard <= 0f) return null
    return RoomParams(
        size = size, wet = wet * heard, damping = damping,
        decay = decay, tail = tail * heard, placed = false,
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
 * - the tail: six feedback lines of unlike lengths, mixed into each
 *   other so the sound keeps circulating and darkening for as long
 *   as the room rings — half a second in a studio, seconds in a
 *   hall. Early echoes alone fuse with the note and only colour it;
 *   the tail is what the ear hears as the room itself.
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
internal class RoomSim(private val sampleRate: Int) {
    // Rings are sized by time, not by samples: the same room at any
    // rate, with the longest echo and the full ear lag fitting at
    // 192 kHz where fixed rings used to truncate them.
    private val earSlots = maxOf(16, sampleRate * 8 / 10_000 + 4)
    private val roomSlots = maxOf(1024, sampleRate * 160 / 1000)
    private val ear = Array(2) { FloatArray(earSlots) }
    private var earAt = 0
    /** One ring a channel, so unplaced reverb echoes keep the stereo they were fed. */
    private val room = Array(2) { FloatArray(roomSlots) }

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
    private val echoTone = FloatArray(2)
    private val tailLines = Array(TAIL_LINES) { FloatArray((sampleRate * 0.13f).toInt() + 8) }
    private val tailTone = FloatArray(TAIL_LINES)
    private val tailDelay = FloatArray(TAIL_LINES)
    private val tailFeedback = FloatArray(TAIL_LINES)
    private var tailAt = 0
    private var tailInput = 0f
    private var sinceTailShape = TAIL_SHAPE_EVERY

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
    private var started = false

    /** Moves [frame] (stereo, in place) into the room at [params]. */
    fun process(frame: FloatArray, params: RoomParams) {
        if (!started) {
            // First sample after switching on: start at the placed spot,
            // not glide in from wherever the last song left it.
            azimuth = params.azimuth; front = params.front; distance = params.distance
            elevation = params.elevation
            wet = params.wet; size = params.size; damping = params.damping
            decay = params.decay; tail = params.tail
            shapeTail()
            started = true
        }
        azimuth += (params.azimuth - azimuth) * glide
        front += (params.front - front) * glide
        distance += (params.distance - distance) * glide
        elevation += (params.elevation - elevation) * glide
        wet += (params.wet - wet) * glide
        size += (params.size - size) * glide
        damping += (params.damping - damping) * glide
        decay += (params.decay - decay) * glide
        tail += (params.tail - tail) * glide
        // The tail's shape follows the gliding room, reshaped at block
        // pace: six powers every few hundred samples, never per sample.
        if (++sinceTailShape >= TAIL_SHAPE_EVERY) {
            sinceTailShape = 0
            shapeTail()
        }

        // The direct sound. Placed, it is mostly one voice standing in
        // the room, a little stereo kept, and the ear cues below move
        // it to its spot. Unplaced — reverb — it stands exactly as it
        // arrived, channel for channel, and only the room's answer is
        // added around it further down.
        val mono = (frame[0] + frame[1]) * 0.5f
        var outL = frame[0]
        var outR = frame[1]
        if (params.placed) {
            val l = mono * 0.85f + frame[0] * 0.15f
            val r = mono * 0.85f + frame[1] * 0.15f

            // Height softens every horizontal cue by the cosine of the
            // elevation angle: straight overhead or underfoot there is
            // no left, right or behind left to hear, and level with the
            // ears nothing changes. One root a sample, nothing allocated.
            val horizontal = sqrt((1f - elevation * elevation).coerceAtLeast(0f))
            val side = azimuth * horizontal
            val ahead = front * horizontal

            // The far ear hears it later, by up to about 0.65 ms.
            ear[0][earAt] = l
            ear[1][earAt] = r
            val lag = abs(side) * 0.00065f * sampleRate
            outL = if (side > 0f) readEar(0, lag) else l
            outR = if (side < 0f) readEar(1, lag) else r
            earAt = (earAt + 1) % earSlots

            // The near ear louder, equal power across the head.
            val angle = (side.coerceIn(-1f, 1f) + 1f) * (PI.toFloat() / 4f)
            outL *= cos(angle) * 1.22f
            outR *= sin(angle) * 1.22f

            // The far ear in the head's shadow: duller the harder the side.
            val shade = abs(side) * 0.65f
            if (shade > 0.01f) {
                val shadowAlpha = poleAlpha(shade)
                if (side > 0f) {
                    shadow[0] += shadowAlpha * (outL - shadow[0]); outL = shadow[0]; shadow[1] = outR
                } else {
                    shadow[1] += shadowAlpha * (outR - shadow[1]); outR = shadow[1]; shadow[0] = outL
                }
            } else {
                shadow[0] = outL; shadow[1] = outR
            }

            // Behind the listener: duller, deeper the further back.
            val dull = (-ahead).coerceAtLeast(0f) * 0.5f
            behind[0] += behindAlpha * (outL - behind[0])
            behind[1] += behindAlpha * (outR - behind[1])
            outL = outL * (1f - dull) + behind[0] * dull
            outR = outR * (1f - dull) + behind[1] * dull

            // Above or below the ears: duller either way, the further
            // off level the more — ears and shoulders shade the treble
            // of a sound that is not beside them. Level, it is untouched.
            val offLevel = abs(elevation) * 0.45f
            heightTone[0] += heightAlpha * (outL - heightTone[0])
            heightTone[1] += heightAlpha * (outR - heightTone[1])
            outL = outL * (1f - offLevel) + heightTone[0] * offLevel
            outR = outR * (1f - offLevel) + heightTone[1] * offLevel

            // Distance: further is quieter and darker, closer a touch nearer.
            val far = (distance - 0.6f).coerceAtLeast(0f)
            val near = (0.6f - distance).coerceAtLeast(0f)
            val level = (1f / (1f + 0.38f * far)) * (1f + 0.25f * near)
            val airMix = (far * 0.22f).coerceAtMost(0.45f)
            air[0] += airAlpha * (outL - air[0])
            air[1] += airAlpha * (outR - air[1])
            outL = (outL * (1f - airMix) + air[0] * airMix) * level
            outR = (outR * (1f - airMix) + air[1] * airMix) * level
        }

        // The room answers: early echoes off the walls, alternating ears,
        // later and quieter as they come, darker with damping. Further
        // away, more of what is heard is the room and less the source.
        // Placed, both rings carry the one voice; unplaced, each
        // carries its own channel, so the echoes keep the stereo.
        room[0][roomAt] = if (params.placed) mono else frame[0]
        room[1][roomAt] = if (params.placed) mono else frame[1]
        var echoL = 0f
        var echoR = 0f
        // Placed, further away more of what is heard is the room;
        // unplaced there is no distance, and wet means wet.
        val echoLevel = if (params.placed) {
            wet * (0.55f + 0.45f * (distance / 2f).coerceAtMost(1f))
        } else {
            wet
        }
        for (i in TAP_MS.indices) {
            val delay = (TAP_MS[i] * size * sampleRate / 1000f).toInt().coerceIn(1, roomSlots - 1)
            val v = room[i % 2][(roomAt - delay + roomSlots) % roomSlots] * TAP_GAINS[i] * echoLevel
            if (i % 2 == 0) echoL += v else echoR += v
        }
        roomAt = (roomAt + 1) % roomSlots
        val tone = poleAlpha(damping.coerceIn(0f, 1f) * 0.75f)
        echoTone[0] += tone * (echoL - echoTone[0])
        echoTone[1] += tone * (echoR - echoTone[1])

        // The late tail, fed a little after the note — later in a
        // bigger room — so the direct sound stays clear of it.
        val preDelay = ((10f + 22f * size) * sampleRate / 1000f).toInt()
            .coerceIn(1, roomSlots - 1)
        val tailAtRing = (roomAt - preDelay + roomSlots) % roomSlots
        // The tail is diffuse: fed the two channels together, which
        // placed is the one voice again, exactly as before.
        val feed = (room[0][tailAtRing] + room[1][tailAtRing]) * 0.5f * tailInput
        val toneAlpha = poleAlpha(damping.coerceIn(0f, 1f) * 0.55f)
        var sum = 0f
        for (i in 0 until TAIL_LINES) {
            val raw = readTail(i)
            tailTone[i] += toneAlpha * (raw - tailTone[i])
            sum += tailTone[i] * tailFeedback[i]
        }
        var tailL = 0f
        var tailR = 0f
        for (i in 0 until TAIL_LINES) {
            val out = tailTone[i] * tailFeedback[i]
            // Each line hears itself and a share of all the others
            // taken away, so energy circulates instead of piling up
            // on one ringing note.
            tailLines[i][tailAt] = feed + out - sum / 3f
            if (i % 2 == 0) tailL += if (i == 2) -out else out
            else tailR += if (i == 3) -out else out
        }
        tailAt = (tailAt + 1) % tailLines[0].size

        frame[0] = outL + echoTone[0] + tailL * TAIL_OUT
        frame[1] = outR + echoTone[1] + tailR * TAIL_OUT
    }

    /** Sizes the tail lines and their feedback for the room as it stands now. */
    private fun shapeTail() {
        val scale = 0.65f + 0.35f * size
        var meanSquare = 0f
        for (i in 0 until TAIL_LINES) {
            val seconds = TAIL_MS[i] * scale / 1000f
            tailDelay[i] = seconds * sampleRate
            tailFeedback[i] = 10f.pow(-3f * seconds / decay.coerceAtLeast(0.1f))
            meanSquare += tailFeedback[i] * tailFeedback[i] / TAIL_LINES
        }
        // A longer-ringing room piles up more of itself, so what is
        // fed in is evened out by how long it will circulate: presets
        // differ in how long they ring and how much tail they carry,
        // not in a level jump nobody asked for.
        tailInput = tail * sqrt((1f - meanSquare).coerceAtLeast(0.05f))
    }

    /** One tail line [tailDelay] samples back, read between samples so a reshaping room never clicks. */
    private fun readTail(line: Int): Float {
        val ring = tailLines[line]
        val whole = tailDelay[line].toInt().coerceIn(0, ring.size - 2)
        val frac = tailDelay[line] - whole
        val a = ring[(tailAt - whole + ring.size) % ring.size]
        val b = ring[(tailAt - whole - 1 + ring.size) % ring.size]
        return a + (b - a) * frac
    }

    /** The ear's ring [lag] samples back, read between samples so a moving lag never clicks. */
    private fun readEar(channel: Int, lag: Float): Float {
        val whole = lag.toInt().coerceIn(0, earSlots - 2)
        val frac = lag - whole
        val a = ear[channel][(earAt - whole + earSlots) % earSlots]
        val b = ear[channel][(earAt - whole - 1 + earSlots) % earSlots]
        return a + (b - a) * frac
    }

    fun reset() {
        ear.forEach { it.fill(0f) }
        room.forEach { it.fill(0f) }
        shadow.fill(0f); behind.fill(0f); heightTone.fill(0f); air.fill(0f); echoTone.fill(0f)
        tailLines.forEach { it.fill(0f) }
        tailTone.fill(0f)
        started = false
    }

    private companion object {
        val TAP_MS = floatArrayOf(6.1f, 9.7f, 14.3f, 19.9f, 27.7f, 36.1f, 47.3f, 61.9f)
        val TAP_GAINS = floatArrayOf(0.16f, 0.14f, 0.11f, 0.095f, 0.07f, 0.055f, 0.04f, 0.03f)
        const val TAIL_LINES = 6
        /** Unlike lengths, so no two lines share a pattern and the tail never rings on one note. */
        val TAIL_MS = floatArrayOf(31.7f, 41.3f, 47.9f, 59.3f, 67.1f, 79.7f)
        /** Three lines a side, evened to one voice's worth of level. */
        const val TAIL_OUT = 0.577f
        const val TAIL_SHAPE_EVERY = 256
    }
}
