package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class CrossfeedTest {
    private val sampleRate = 48_000

    private fun run(
        params: CrossfeedParams,
        frames: Int,
        source: (Int) -> FloatArray,
    ): Array<FloatArray> {
        val engine = Crossfeed(sampleRate)
        val out = Array(2) { FloatArray(frames) }
        for (i in 0 until frames) {
            val frame = source(i)
            assertTrue(engine.process(frame, frame.size, params))
            out[0][i] = frame[0]
            out[1][i] = frame[1]
        }
        return out
    }

    private fun rms(
        samples: FloatArray,
        from: Int,
    ): Double {
        var sum = 0.0
        for (i in from until samples.size) sum += samples[i] * samples[i]
        return sqrt(sum / (samples.size - from))
    }

    @Test
    fun offAndZeroAmountAreBitIdentical() {
        val source = { i: Int -> floatArrayOf(sin(i * 0.1f), cos(i * 0.07f)) }
        for (params in listOf(
            CrossfeedParams(mode = CrossfeedMode.OFF),
            CrossfeedParams(mode = CrossfeedMode.CROSSFEED, amount = 0f),
            CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS, amount = 0f),
        )) {
            val engine = Crossfeed(sampleRate)
            for (i in 0 until 1_000) {
                val frame = source(i)
                val expected = frame.copyOf()
                assertTrue(engine.process(frame, 2, params))
                assertEquals(expected[0], frame[0])
                assertEquals(expected[1], frame[1])
            }
        }
    }

    @Test
    fun monoIsAnsweredHonestlyAndUntouched() {
        val engine = Crossfeed(sampleRate)
        val frame = floatArrayOf(0.5f)
        assertFalse(
            engine.process(
                frame,
                1,
                CrossfeedParams(mode = CrossfeedMode.CROSSFEED),
            ),
        )
        assertEquals(0.5f, frame[0])
    }

    @Test
    fun centredLowSoundKeepsItsLevel() {
        // A centred 100 Hz tone: what the crossing adds, the direct
        // path gave back, so the level stands.
        val params = CrossfeedParams(mode = CrossfeedMode.CROSSFEED, cutoffHz = 700f, feedDb = -6f)
        val out =
            run(params, sampleRate) { i ->
                val v = (0.5 * sin(2 * PI * 100 * i / sampleRate)).toFloat()
                floatArrayOf(v, v)
            }
        val expected = 0.5 / sqrt(2.0)
        assertEquals(expected, rms(out[0], sampleRate / 2), expected * 0.05)
        assertEquals(expected, rms(out[1], sampleRate / 2), expected * 0.05)
    }

    @Test
    fun hardLeftCrossesDulled() {
        val params = CrossfeedParams(mode = CrossfeedMode.CROSSFEED, cutoffHz = 700f, feedDb = -6f)

        fun crossedRms(freq: Double): Double {
            val out =
                run(params, sampleRate) { i ->
                    floatArrayOf((0.5 * sin(2 * PI * freq * i / sampleRate)).toFloat(), 0f)
                }
            return rms(out[1], sampleRate / 2)
        }
        val low = crossedRms(100.0)
        val high = crossedRms(8_000.0)
        // Something crosses at low frequencies, far less up high: the
        // head's shadow, not a plain mix.
        assertTrue("low crossed $low", low > 0.1)
        assertTrue("high crossed $high vs low $low", high < low * 0.25)
    }

    @Test
    fun virtualSpeakersReachTheFarEarLaterAndQuieter() {
        val params = CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS, speakerAngleDeg = 30f)
        val engine = Crossfeed(sampleRate)
        // One impulse in the left channel only.
        var leftPeakAt = -1
        var rightPeakAt = -1
        var leftPeak = 0f
        var rightPeak = 0f
        for (i in 0 until 200) {
            val frame = floatArrayOf(if (i == 10) 1f else 0f, 0f)
            assertTrue(engine.process(frame, 2, params))
            if (abs(frame[0]) > leftPeak) {
                leftPeak = abs(frame[0])
                leftPeakAt = i
            }
            if (abs(frame[1]) > rightPeak) {
                rightPeak = abs(frame[1])
                rightPeakAt = i
            }
        }
        assertEquals(10, leftPeakAt)
        // The far ear hears it after the trip around the head.
        assertTrue("right peak at $rightPeakAt", rightPeakAt > leftPeakAt)
        assertTrue("right $rightPeak vs left $leftPeak", rightPeak in 0.05f..leftPeak)
    }

    @Test
    fun virtualSpeakersKeepCentredLevelAndNeverBoost() {
        // Centred low sound reaches each ear direct and around the
        // head; the two paths are evened by their combined gain, so
        // the level stands instead of rising. At the default angle
        // the far gain is 0.8 and the centred gain is exactly one.
        for (angle in listOf(10f, 30f, 60f)) {
            val params =
                CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS, speakerAngleDeg = angle)
            val out =
                run(params, sampleRate) { i ->
                    val v = (0.5 * sin(2 * PI * 100 * i / sampleRate)).toFloat()
                    floatArrayOf(v, v)
                }
            val expected = 0.5 / sqrt(2.0)
            assertEquals("angle $angle left", expected, rms(out[0], sampleRate / 2), expected * 0.05)
            assertEquals("angle $angle right", expected, rms(out[1], sampleRate / 2), expected * 0.05)
        }
        // Loud centred material at full scale stays at full scale:
        // no sample leaves louder than the loudest that entered.
        val engine = Crossfeed(sampleRate)
        val params = CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS)
        var peak = 0f
        for (i in 0 until sampleRate) {
            val v = sin(2 * PI * 100 * i / sampleRate).toFloat()
            val frame = floatArrayOf(v, v)
            assertTrue(engine.process(frame, 2, params))
            peak = maxOf(peak, abs(frame[0]), abs(frame[1]))
        }
        assertTrue("peak $peak", peak <= 1.001f)
    }

    @Test
    fun surroundFoldsToBothEars() {
        val params = CrossfeedParams(mode = CrossfeedMode.CROSSFEED, feedDb = -12f)
        // Centre only: both ears, equally.
        val centre =
            run(params, sampleRate / 2) { i ->
                val v = (0.5 * sin(2 * PI * 200 * i / sampleRate)).toFloat()
                floatArrayOf(0f, 0f, v, 0f, 0f, 0f)
            }
        assertEquals(rms(centre[0], 4_000), rms(centre[1], 4_000), 0.01)
        assertTrue(rms(centre[0], 4_000) > 0.05)
        // Rear left only: mostly the left ear, some crossing.
        val rear =
            run(params, sampleRate / 2) { i ->
                val v = (0.5 * sin(2 * PI * 200 * i / sampleRate)).toFloat()
                floatArrayOf(0f, 0f, 0f, 0f, v, 0f)
            }
        assertTrue(rms(rear[0], 4_000) > rms(rear[1], 4_000) * 1.5)
    }

    @Test
    fun virtualSpeakersIgnoreCutoffAndFeed() {
        // Virtual speakers are shaped by the speaker angle only; the
        // cutoff and feed knobs belong to the plain crossfeed shape.
        val defaults = CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS)
        val extremes = CrossfeedParams(
            mode = CrossfeedMode.VIRTUAL_SPEAKERS,
            cutoffHz = CrossfeedParams.MAX_CUTOFF_HZ,
            feedDb = CrossfeedParams.MIN_FEED_DB,
        )
        val source = { i: Int -> floatArrayOf(if (i == 10) 1f else 0f, 0f) }
        val a = run(defaults, 200, source)
        val b = run(extremes, 200, source)
        for (c in 0 until 2) {
            assertTrue("channel $c differs", a[c].contentEquals(b[c]))
        }
    }

    @Test
    fun knobsClampToSharedLimits() {
        fun rendered(params: CrossfeedParams, frames: Int = 2_000): Array<FloatArray> =
            run(params, frames) { i ->
                floatArrayOf(
                    (0.5 * sin(2 * PI * 200 * i / sampleRate)).toFloat(),
                    (0.5 * sin(2 * PI * 150 * i / sampleRate)).toFloat(),
                )
            }
        val low = rendered(CrossfeedParams(mode = CrossfeedMode.CROSSFEED, feedDb = -40f, cutoffHz = 50f))
        val min = rendered(
            CrossfeedParams(
                mode = CrossfeedMode.CROSSFEED,
                feedDb = CrossfeedParams.MIN_FEED_DB,
                cutoffHz = CrossfeedParams.MIN_CUTOFF_HZ,
            ),
        )
        for (c in 0 until 2) assertTrue("feed clamp channel $c", low[c].contentEquals(min[c]))

        val high = rendered(CrossfeedParams(mode = CrossfeedMode.CROSSFEED, feedDb = 6f, cutoffHz = 9_000f))
        val max = rendered(
            CrossfeedParams(
                mode = CrossfeedMode.CROSSFEED,
                feedDb = CrossfeedParams.MAX_FEED_DB,
                cutoffHz = CrossfeedParams.MAX_CUTOFF_HZ,
            ),
        )
        for (c in 0 until 2) assertTrue("feed high clamp channel $c", high[c].contentEquals(max[c]))

        val narrow = rendered(CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS, speakerAngleDeg = 1f))
        val narrowMin = rendered(
            CrossfeedParams(
                mode = CrossfeedMode.VIRTUAL_SPEAKERS,
                speakerAngleDeg = CrossfeedParams.MIN_SPEAKER_ANGLE_DEG,
            ),
        )
        for (c in 0 until 2) assertTrue("angle clamp channel $c", narrow[c].contentEquals(narrowMin[c]))
    }

    @Test
    fun roomStandingStandsCrossfeedDown() {
        val params = CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS)
        assertEquals(CrossfeedMode.OFF, params.effective(roomActive = true).mode)
        assertEquals(CrossfeedMode.VIRTUAL_SPEAKERS, params.effective(roomActive = false).mode)
    }

    @Test
    fun switchingOffGlidesInsteadOfSnappingToDry() {
        // Hard-left low sound crosses audibly; switching off must
        // fade that crossing out over the glide, not cut it to dry
        // in the frame the switch moves.
        val engine = Crossfeed(sampleRate)
        val on = CrossfeedParams(mode = CrossfeedMode.CROSSFEED, amount = 1f)
        val off = CrossfeedParams(mode = CrossfeedMode.OFF)
        var crossed = 0f
        repeat(sampleRate / 2) {
            val frame = floatArrayOf(0.5f, 0f)
            engine.process(frame, 2, on)
            crossed = frame[1]
        }
        assertTrue("crossed $crossed", crossed > 0.1f)
        assertTrue(engine.audible)
        // The first frame after the switch still carries nearly all
        // of the crossing; a snap would read exactly dry.
        val first = floatArrayOf(0.5f, 0f)
        engine.process(first, 2, off)
        assertTrue("first ${first[1]} vs crossed $crossed", first[1] > crossed * 0.9f)
        // And it does arrive at dry, bit for bit, once settled.
        var settled = floatArrayOf(0f, 0f)
        repeat(sampleRate) {
            settled = floatArrayOf(0.5f, 0f)
            engine.process(settled, 2, off)
        }
        assertEquals(0.5f, settled[0])
        assertEquals(0f, settled[1])
        assertFalse(engine.audible)
    }

    @Test
    fun switchingModesCrossfadesWhatIsHeard() {
        // Crossfeed to virtual speakers on a steady hard-left tone:
        // the right ear's level must travel between the two modes'
        // levels, never step to the new one in a single frame.
        val engine = Crossfeed(sampleRate)
        val crossfeed = CrossfeedParams(mode = CrossfeedMode.CROSSFEED, amount = 1f)
        val speakers = CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS, amount = 1f)
        var before = 0f
        repeat(sampleRate / 2) {
            val frame = floatArrayOf(0.5f, 0f)
            engine.process(frame, 2, crossfeed)
            before = frame[1]
        }
        val first = floatArrayOf(0.5f, 0f)
        engine.process(first, 2, speakers)
        assertTrue(
            "step from $before to ${first[1]}",
            abs(first[1] - before) < 0.02f,
        )
        // Settled, it stands at the speakers' own level, which a
        // fresh engine reaches without any switch.
        var settled = 0f
        repeat(sampleRate) {
            val frame = floatArrayOf(0.5f, 0f)
            engine.process(frame, 2, speakers)
            settled = frame[1]
        }
        val fresh = Crossfeed(sampleRate)
        var freshLevel = 0f
        repeat(sampleRate) {
            val frame = floatArrayOf(0.5f, 0f)
            fresh.process(frame, 2, speakers)
            freshLevel = frame[1]
        }
        assertEquals(freshLevel, settled, 0.01f)
    }

    @Test
    fun nonFiniteInputCannotPoisonTheStates() {
        val params = CrossfeedParams(mode = CrossfeedMode.CROSSFEED)
        val engine = Crossfeed(sampleRate)
        repeat(100) {
            val frame = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY)
            assertTrue(engine.process(frame, 2, params))
            assertTrue(frame[0].isFinite() && frame[1].isFinite())
        }
        // And it still works afterwards.
        var heard = 0f
        repeat(2_000) {
            val frame = floatArrayOf(0.5f, 0f)
            engine.process(frame, 2, params)
            heard = frame[1]
        }
        assertTrue(heard > 0.05f)
    }
}
