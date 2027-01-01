package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt

class RoomSimTest {
    private val sampleRate = 48_000

    @Test
    fun wetOnlyLeavesTheDirectSoundOutFromTheFirstFrame() {
        // A placed room at full level: in series the first frame is
        // the direct sound standing in the room. Wet only, nothing
        // has answered yet — the earliest echo is milliseconds away
        // — so the first frame is silence, not a second dry copy.
        val series = RoomSim(sampleRate)
        val send = RoomSim(sampleRate)
        val params = RoomParams()
        val seriesFrame = floatArrayOf(1f, 1f)
        val sendFrame = floatArrayOf(1f, 1f)
        series.process(seriesFrame, params)
        send.process(sendFrame, params, wetOnly = true)
        assertTrue("series direct ${seriesFrame[0]}", seriesFrame[0] > 0.5f)
        assertEquals(0f, sendFrame[0], 0f)
        assertEquals(0f, sendFrame[1], 0f)
    }

    @Test
    fun placementOnlyIsTheSeriesDirectTerm() {
        // The mixer's dry lane takes the placed direct sound, while the
        // room bus returns wet only. Together they must equal the series
        // room, so placement and reverb can be split without losing or
        // doubling either term, even while the placed spot glides.
        val series = RoomSim(sampleRate)
        val wet = RoomSim(sampleRate)
        val placement = RoomSim(sampleRate, placementOnly = true)
        val params = RoomParams(
            azimuth = 0.7f, front = 0.2f, distance = 1.2f, elevation = 0.3f,
            wet = 0.5f, placed = true,
        )
        for (i in 0 until sampleRate / 2) {
            val v = (0.4 * sin(2 * PI * 220 * i / sampleRate)).toFloat()
            val a = floatArrayOf(v, v * 0.5f)
            val b = floatArrayOf(v, v * 0.5f)
            val c = floatArrayOf(v, v * 0.5f)
            series.process(a, params)
            wet.process(b, params, wetOnly = true)
            placement.process(c, params)
            assertEquals(c[0], a[0] - b[0], 1e-5f)
            assertEquals(c[1], a[1] - b[1], 1e-5f)
        }
    }

    @Test
    fun wetOnlyIsTheSeriesSoundWithoutItsDirectTerm() {
        // Unplaced, the direct sound is the input itself, so series
        // minus wet-only must give the input back sample for sample:
        // the same echoes and tail run in both, fed identically, and
        // only the direct term differs. A mixer at dry 1.0 with the
        // default send therefore sums dry 1.0 plus half the wet,
        // never one and a half times the dry.
        val series = RoomSim(sampleRate)
        val send = RoomSim(sampleRate)
        val params = RoomParams(placed = false)
        var wetEnergy = 0.0
        for (i in 0 until sampleRate) {
            val v = (0.5 * sin(2 * PI * 220 * i / sampleRate)).toFloat()
            val seriesFrame = floatArrayOf(v, v * 0.5f)
            val sendFrame = floatArrayOf(v, v * 0.5f)
            series.process(seriesFrame, params)
            send.process(sendFrame, params, wetOnly = true)
            assertEquals(v, seriesFrame[0] - sendFrame[0], 1e-6f)
            assertEquals(v * 0.5f, seriesFrame[1] - sendFrame[1], 1e-6f)
            if (i > sampleRate / 2) wetEnergy += sendFrame[0] * sendFrame[0]
        }
        // The wet return is really there once the room answers.
        assertTrue("wet rms ${sqrt(wetEnergy / (sampleRate / 2))}", wetEnergy > 0.0)
        assertTrue(abs(sqrt(wetEnergy / (sampleRate / 2))) > 0.001)
    }

    @Test
    fun nonFiniteFramesDoNotSilenceTheRoomForGood() {
        val room = RoomSim(sampleRate)
        val params = RoomParams(placed = false)
        repeat(100) {
            val frame = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY)
            room.process(frame, params)
            assertTrue(frame[0].isFinite() && frame[1].isFinite())
        }
        // The room still answers afterwards.
        var energy = 0.0
        for (i in 0 until sampleRate) {
            val v = if (i == 0) 1f else 0f
            val frame = floatArrayOf(v, v)
            room.process(frame, params)
            energy += frame[0] * frame[0] + frame[1] * frame[1]
        }
        assertTrue("energy $energy", energy > 0.0)
    }

    @Test
    fun nonFiniteFramesDoNotPoisonTheOrbit() {
        val space = Space3D(sampleRate)
        repeat(100) { i ->
            val frame = floatArrayOf(Float.NaN, Float.NEGATIVE_INFINITY)
            space.process(frame, i * 0.01, i * 0.003)
            assertTrue(frame[0].isFinite() && frame[1].isFinite())
        }
        var energy = 0.0
        repeat(sampleRate / 2) { i ->
            val frame = floatArrayOf(0.5f, 0.5f)
            space.process(frame, i * 0.01, i * 0.003)
            assertTrue(frame[0].isFinite() && frame[1].isFinite())
            energy += frame[0] * frame[0] + frame[1] * frame[1]
        }
        assertTrue("energy $energy", energy > 0.0)
    }

    @Test
    fun roomEchoArrivalFollowsTimeAtAnyRate() {
        for (rate in listOf(48_000, 192_000, 384_000)) {
            val room = RoomSim(rate)
            val params = RoomParams(placed = false, wet = 1f, damping = 0f, tail = 0f)
            val frames = rate * 70 / 1000
            val out = FloatArray(frames)
            for (i in 0 until frames) {
                val impulse = if (i == 0) 1f else 0f
                val frame = floatArrayOf(impulse, impulse)
                room.process(frame, params, wetOnly = true)
                out[i] = maxOf(abs(frame[0]), abs(frame[1]))
            }
            var first = -1
            for (i in out.indices) {
                if (out[i] > 0.01f) {
                    first = i
                    break
                }
            }
            assertTrue("rate $rate no echo", first >= 0)
            val ms = first * 1000f / rate
            assertTrue("rate $rate first echo at $ms ms", ms in 5.5f..7.5f)
        }
    }

    @Test
    fun movingPreDelayAndSizeGlidesAtAnyRate() {
        for (rate in listOf(48_000, 192_000, 384_000)) {
            val base =
                RoomParams(
                    placed = true,
                    wet = 0.5f,
                    damping = 0.5f,
                    tail = 0f,
                    size = 1f,
                    preDelayMs = 20f,
                )
            fun steps(
                start: RoomParams,
                moved: RoomParams,
            ): Pair<Float, Float> {
                val room = RoomSim(rate)
                val settle = rate / 5
                val out = FloatArray(settle + rate / 10)
                for (i in out.indices) {
                    val v = (0.3 * sin(2 * PI * 220 * i / rate)).toFloat()
                    val frame = floatArrayOf(v, v * 0.6f)
                    room.process(frame, if (i < settle) start else moved)
                    out[i] = frame[0]
                }
                var steady = 0f
                var transition = 0f
                for (i in 1 until out.size) {
                    val step = abs(out[i] - out[i - 1])
                    if (i >= settle - rate / 20 && i < settle) steady = maxOf(steady, step)
                    if (i >= settle) transition = maxOf(transition, step)
                }
                return steady to transition
            }
            // Size moves the early echo taps; tail off isolates them.
            val (steady, sizeStep) = steps(base, base.copy(size = 1.8f, azimuth = 0.4f))
            // Pre-delay feeds the tail, so the tail stands for this one.
            val tailBase = base.copy(tail = 0.42f)
            val (_, preStep) = steps(tailBase, tailBase.copy(preDelayMs = 80f))
            assertTrue(
                "rate $rate pre $preStep size $sizeStep vs steady $steady",
                preStep < maxOf(steady * 4f, 0.01f) && sizeStep < maxOf(steady * 4f, 0.01f),
            )
        }
    }

    @Test
    fun togglingPlacedCrossfadesAtAnyRate() {
        for (rate in listOf(48_000, 192_000, 384_000)) {
            val room = RoomSim(rate)
            val placed = RoomParams(placed = true, wet = 0.4f, damping = 0.5f)
            val reverb = placed.copy(placed = false)
            val settle = rate / 5
            val outL = FloatArray(settle + rate / 10)
            val outR = FloatArray(settle + rate / 10)
            for (i in outL.indices) {
                val l = (0.3 * sin(2 * PI * 220 * i / rate)).toFloat()
                val r = (0.3 * sin(2 * PI * 330 * i / rate + 0.5)).toFloat()
                val frame = floatArrayOf(l, r)
                room.process(frame, if (i < settle) placed else reverb)
                outL[i] = frame[0]
                outR[i] = frame[1]
            }
            var steady = 0f
            var transition = 0f
            for (i in 1 until outL.size) {
                val step = maxOf(abs(outL[i] - outL[i - 1]), abs(outR[i] - outR[i - 1]))
                if (i >= settle - rate / 20 && i < settle) steady = maxOf(steady, step)
                if (i >= settle) transition = maxOf(transition, step)
            }
            assertTrue(
                "rate $rate step $transition vs steady $steady",
                transition < maxOf(steady * 4f, 0.01f),
            )
        }
    }

    @Test
    fun spaceRoomKeepsItsEarlyEchoesAtAnyRate() {
        for (rate in listOf(48_000, 192_000, 384_000)) {
            val space = Space3D(rate)
            val frames = rate * 50 / 1000
            val out = FloatArray(frames)
            for (i in 0 until frames) {
                val impulse = if (i == 0) 1f else 0f
                val frame = floatArrayOf(impulse, impulse)
                space.process(frame, 0.0, 0.0)
                out[i] = maxOf(abs(frame[0]), abs(frame[1]))
            }
            // The last early tap is at 37.1 ms; the old fixed 8192 slots
            // clamped it to 21.3 ms at 384 kHz and lost it.
            val lateFrom = rate * 34 / 1000
            val lateTo = rate * 40 / 1000
            var late = 0f
            for (i in lateFrom until lateTo) late = maxOf(late, out[i])
            assertTrue("rate $rate late echo $late", late > 0.015f)
            val earlyFrom = rate * 6 / 1000
            val earlyTo = rate * 9 / 1000
            var early = 0f
            for (i in earlyFrom until earlyTo) early = maxOf(early, out[i])
            assertTrue("rate $rate early echo $early", early > 0.01f)
        }
    }

    @Test
    fun spaceOrbitGlidesSmoothlyAtAnyRate() {
        for (rate in listOf(48_000, 192_000, 384_000)) {
            val space = Space3D(rate)
            val frames = rate / 2
            val out = FloatArray(frames)
            for (i in 0 until frames) {
                val v = (0.3 * sin(2 * PI * 220 * i / rate)).toFloat()
                val frame = floatArrayOf(v, v)
                val turn = 2.0 * PI * i / (rate * 4.0)
                space.process(frame, turn, turn / 3.0)
                out[i] = frame[0]
            }
            var steady = 0f
            var worst = 0f
            for (i in 1 until frames) {
                val step = abs(out[i] - out[i - 1])
                if (i >= rate / 4 && i < rate / 3) steady = maxOf(steady, step)
                if (i >= rate / 2 - rate / 20) worst = maxOf(worst, step)
            }
            assertTrue("rate $rate step $worst vs steady $steady", worst < maxOf(steady * 4f, 0.01f))
        }
    }

    @Test
    fun switchingToWetOnlyKeepsTheTailRinging() {
        // One engine, rung in series, then asked for wet only: the
        // tail it already holds keeps answering instead of cutting
        // or restarting, because the state was fed the same way.
        val room = RoomSim(sampleRate)
        val params = RoomParams(placed = false)
        for (i in 0 until sampleRate / 2) {
            val v = (0.5 * sin(2 * PI * 330 * i / sampleRate)).toFloat()
            room.process(floatArrayOf(v, v), params)
        }
        var energy = 0.0
        repeat(sampleRate / 2) {
            val frame = floatArrayOf(0f, 0f)
            room.process(frame, params, wetOnly = true)
            energy += frame[0] * frame[0] + frame[1] * frame[1]
        }
        assertTrue("tail energy $energy", energy > 0.0)
    }

    /** A room at rest stops working its figures out; asked to move, it must still get there. */
    @Test
    fun aRoomAtRestStillMovesWhenAsked() {
        for (fs in listOf(44_100, 192_000)) {
            val here = RoomParams(azimuth = 0.7f, elevation = 0.2f)
            val there = RoomParams(azimuth = -0.8f, front = -0.5f, distance = 2f)
            val moved = RoomSim(fs, placementOnly = true)
            val fresh = RoomSim(fs, placementOnly = true)
            repeat(fs) { moved.process(floatArrayOf(0f, 0f), here) }
            repeat(fs) { moved.process(floatArrayOf(0f, 0f), there) }
            for (i in 0 until fs / 50) {
                val x = sin(2 * PI * 900 * i / fs).toFloat()
                val a = floatArrayOf(x, x)
                val b = floatArrayOf(x, x)
                moved.process(a, there)
                fresh.process(b, there)
                assertEquals("$fs left $i", b[0], a[0], 1e-3f)
                assertEquals("$fs right $i", b[1], a[1], 1e-3f)
            }
        }
    }
}
