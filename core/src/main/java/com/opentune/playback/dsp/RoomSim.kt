package com.opentune.playback.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Where the music stands in the 3D room, as one immutable snapshot.
 * [azimuth] -1 hard left..1 hard right, [front] 1 at the front wall..-1
 * behind the listener, [distance] in room units (about 1 at the default
 * placing), and the room itself: [size] scales the echoes' arrival,
 * [wet] their level, [damping] how much treble they lose.
 */
data class RoomParams(
    val azimuth: Float = 0f,
    val front: Float = 0.6f,
    val distance: Float = 1f,
    val size: Float = 1f,
    val wet: Float = 0.55f,
    val damping: Float = 0.45f,
)

/**
 * The 3D room for headphones: the song plays from one place in a room
 * and is heard from another, both placed by hand in Audio Lab. The cues
 * are the ones ears actually use, kept light enough for any phone:
 *
 * - left and right: the near ear hears it louder (equal-power panning)
 *   and up to 0.65 ms sooner (a fractional delay, read interpolated so
 *   dragging never clicks), the far ear duller in the head's shadow;
 * - behind: duller again, the further back the more;
 * - distance: quieter and a little darker the further away it stands,
 *   a touch louder and brighter close up;
 * - the room: eight early echoes off the walls, alternating ears,
 *   arriving later in a bigger room and losing treble as they come.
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
    private val ear = Array(2) { FloatArray(EAR_SLOTS) }
    private var earAt = 0
    private val room = FloatArray(ROOM_SLOTS)
    private var roomAt = 0
    private val shadow = FloatArray(2)
    private val behind = FloatArray(2)
    private val air = FloatArray(2)
    private val echoTone = FloatArray(2)

    // Where the sound is heard from now, gliding toward the placed spot.
    private var azimuth = 0f
    private var front = 0.6f
    private var distance = 1f
    private var wet = 0f
    private var size = 1f
    private var damping = 0.45f
    private var placed = false

    /** Moves [frame] (stereo, in place) into the room at [params]. */
    fun process(frame: FloatArray, params: RoomParams) {
        if (!placed) {
            // First sample after switching on: start at the placed spot,
            // not glide in from wherever the last song left it.
            azimuth = params.azimuth; front = params.front; distance = params.distance
            wet = params.wet; size = params.size; damping = params.damping
            placed = true
        }
        val glide = GLIDE
        azimuth += (params.azimuth - azimuth) * glide
        front += (params.front - front) * glide
        distance += (params.distance - distance) * glide
        wet += (params.wet - wet) * glide
        size += (params.size - size) * glide
        damping += (params.damping - damping) * glide

        // Mostly one voice standing in the room, a little stereo kept.
        val mono = (frame[0] + frame[1]) * 0.5f
        val l = mono * 0.85f + frame[0] * 0.15f
        val r = mono * 0.85f + frame[1] * 0.15f

        // The far ear hears it later, by up to about 0.65 ms.
        ear[0][earAt] = l
        ear[1][earAt] = r
        val lag = abs(azimuth) * 0.00065f * sampleRate
        var outL = if (azimuth > 0f) readEar(0, lag) else l
        var outR = if (azimuth < 0f) readEar(1, lag) else r
        earAt = (earAt + 1) % EAR_SLOTS

        // The near ear louder, equal power across the head.
        val angle = (azimuth.coerceIn(-1f, 1f) + 1f) * (PI.toFloat() / 4f)
        outL *= cos(angle) * 1.22f
        outR *= sin(angle) * 1.22f

        // The far ear in the head's shadow: duller the harder the side.
        val shade = abs(azimuth) * 0.65f
        if (shade > 0.01f) {
            if (azimuth > 0f) {
                shadow[0] += (1f - shade) * (outL - shadow[0]); outL = shadow[0]; shadow[1] = outR
            } else {
                shadow[1] += (1f - shade) * (outR - shadow[1]); outR = shadow[1]; shadow[0] = outL
            }
        } else {
            shadow[0] = outL; shadow[1] = outR
        }

        // Behind the listener: duller, deeper the further back.
        val dull = (-front).coerceAtLeast(0f) * 0.5f
        behind[0] += 0.3f * (outL - behind[0])
        behind[1] += 0.3f * (outR - behind[1])
        outL = outL * (1f - dull) + behind[0] * dull
        outR = outR * (1f - dull) + behind[1] * dull

        // Distance: further is quieter and darker, closer a touch nearer.
        val far = (distance - 0.6f).coerceAtLeast(0f)
        val near = (0.6f - distance).coerceAtLeast(0f)
        val level = (1f / (1f + 0.38f * far)) * (1f + 0.25f * near)
        val airMix = (far * 0.22f).coerceAtMost(0.45f)
        air[0] += 0.35f * (outL - air[0])
        air[1] += 0.35f * (outR - air[1])
        outL = (outL * (1f - airMix) + air[0] * airMix) * level
        outR = (outR * (1f - airMix) + air[1] * airMix) * level

        // The room answers: early echoes off the walls, alternating ears,
        // later and quieter as they come, darker with damping. Further
        // away, more of what is heard is the room and less the source.
        room[roomAt] = mono
        var echoL = 0f
        var echoR = 0f
        val echoLevel = wet * (0.55f + 0.45f * (distance / 2f).coerceAtMost(1f))
        for (i in TAP_MS.indices) {
            val delay = (TAP_MS[i] * size * sampleRate / 1000f).toInt().coerceIn(1, ROOM_SLOTS - 1)
            val v = room[(roomAt - delay + ROOM_SLOTS) % ROOM_SLOTS] * TAP_GAINS[i] * echoLevel
            if (i % 2 == 0) echoL += v else echoR += v
        }
        roomAt = (roomAt + 1) % ROOM_SLOTS
        val tone = 1f - damping.coerceIn(0f, 1f) * 0.75f
        echoTone[0] += tone * (echoL - echoTone[0])
        echoTone[1] += tone * (echoR - echoTone[1])

        frame[0] = outL + echoTone[0]
        frame[1] = outR + echoTone[1]
    }

    /** The ear's ring [lag] samples back, read between samples so a moving lag never clicks. */
    private fun readEar(channel: Int, lag: Float): Float {
        val whole = lag.toInt().coerceIn(0, EAR_SLOTS - 2)
        val frac = lag - whole
        val a = ear[channel][(earAt - whole + EAR_SLOTS) % EAR_SLOTS]
        val b = ear[channel][(earAt - whole - 1 + EAR_SLOTS) % EAR_SLOTS]
        return a + (b - a) * frac
    }

    fun reset() {
        ear.forEach { it.fill(0f) }
        room.fill(0f)
        shadow.fill(0f); behind.fill(0f); air.fill(0f); echoTone.fill(0f)
        placed = false
    }

    private companion object {
        const val EAR_SLOTS = 128
        const val ROOM_SLOTS = 16_384
        /** About 30 ms to glide to a dragged position at any sample rate near 48 kHz. */
        const val GLIDE = 0.0007f
        val TAP_MS = floatArrayOf(6.1f, 9.7f, 14.3f, 19.9f, 27.7f, 36.1f, 47.3f, 61.9f)
        val TAP_GAINS = floatArrayOf(0.16f, 0.14f, 0.11f, 0.095f, 0.07f, 0.055f, 0.04f, 0.03f)
    }
}
