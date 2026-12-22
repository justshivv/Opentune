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
}
