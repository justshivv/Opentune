package com.opentune.playback.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class StemRoomTest {
    private val sampleRate = 48_000

    /** Runs the splitter and collects each stem's left channel. */
    private fun split(
        frames: Int,
        tier: StemTier = StemTier.MEDIUM,
        source: (Int) -> Pair<Float, Float>,
    ): Pair<StemSplitter, Array<FloatArray>> {
        val splitter = StemSplitter(sampleRate, tier)
        val out = FloatArray(splitter.stemCount * 2)
        val stems = Array(splitter.stemCount) { FloatArray(frames) }
        for (i in 0 until frames) {
            val (left, right) = source(i)
            splitter.process(left, right, out)
            for (s in 0 until splitter.stemCount) stems[s][i] = out[s * 2]
        }
        return splitter to stems
    }

    @Test
    fun stemsSumBackToTheSong() {
        var state = 7L

        fun noise(): Float {
            state = state xor (state shl 13)
            state = state xor (state ushr 7)
            state = state xor (state shl 17)
            return ((state ushr 40).toInt() and 0xFFFF) / 32768f - 1f
        }
        val frames = sampleRate
        val inputL = FloatArray(frames)
        val inputR = FloatArray(frames)
        for (i in 0 until frames) {
            inputL[i] = noise() * 0.4f +
                    (0.3 * sin(2 * PI * 440 * i / sampleRate)).toFloat()
            inputR[i] = noise() * 0.4f +
                    (0.3 * sin(2 * PI * 554 * i / sampleRate)).toFloat()
        }
        val splitter = StemSplitter(sampleRate)
        val out = FloatArray(splitter.stemCount * 2)
        var errorEnergy = 0.0
        var signalEnergy = 0.0
        for (i in 0 until frames) {
            splitter.process(inputL[i], inputR[i], out)
            if (i < 4_096) continue
            var sumL = 0f
            var sumR = 0f
            for (s in 0 until splitter.stemCount) {
                sumL += out[s * 2]
                sumR += out[s * 2 + 1]
            }
            val heard = i - splitter.latencyFrames
            val errL = sumL - inputL[heard]
            val errR = sumR - inputR[heard]
            errorEnergy += errL * errL + errR * errR
            signalEnergy += inputL[heard] * inputL[heard] + inputR[heard] * inputR[heard]
        }
        val relative = sqrt(errorEnergy / signalEnergy)
        assertTrue("reconstruction error $relative", relative < 0.01)
    }

    @Test
    fun lowTierAlsoSumsBack() {
        val frames = sampleRate / 2
        val (splitter, stems) =
            split(frames, StemTier.LOW) { i ->
                val v = (0.5 * sin(2 * PI * 330 * i / sampleRate)).toFloat()
                v to v * 0.5f
            }
        assertEquals(512, splitter.latencyFrames)
        var error = 0.0
        var signal = 0.0
        for (i in 2_048 until frames) {
            var sum = 0f
            for (s in stems.indices) sum += stems[s][i]
            val heard = (0.5 * sin(2 * PI * 330 * (i - splitter.latencyFrames) / sampleRate)).toFloat()
            error += (sum - heard) * (sum - heard)
            signal += heard * heard
        }
        assertTrue(sqrt(error / signal) < 0.01)
    }

    @Test
    fun subTakesTheBottomAndVoiceTakesTheCentre() {
        val frames = sampleRate
        val (_, lowStems) =
            split(frames) { i ->
                val v = (0.5 * sin(2 * PI * 50 * i / sampleRate)).toFloat()
                v to v
            }
        val sub = rmsOf(lowStems[Stem.SUB.ordinal], 8_192)
        val voiceFromLow = rmsOf(lowStems[Stem.VOICE.ordinal], 8_192)
        assertTrue("sub $sub vs voice $voiceFromLow", sub > voiceFromLow * 4)

        val (_, centreStems) =
            split(frames) { i ->
                val v = (0.5 * sin(2 * PI * 1_000 * i / sampleRate)).toFloat()
                v to v
            }
        val voice = rmsOf(centreStems[Stem.VOICE.ordinal], 8_192)
        val left = rmsOf(centreStems[Stem.LEFT.ordinal], 8_192)
        val right = rmsOf(centreStems[Stem.RIGHT.ordinal], 8_192)
        assertTrue("voice $voice vs sides $left/$right", voice > left * 4 && voice > right * 4)
    }

    @Test
    fun hardLeftLeansToTheLeftStem() {
        val (_, stems) =
            split(sampleRate) { i ->
                (0.5 * sin(2 * PI * 1_000 * i / sampleRate)).toFloat() to 0f
            }
        val left = rmsOf(stems[Stem.LEFT.ordinal], 8_192)
        val right = rmsOf(stems[Stem.RIGHT.ordinal], 8_192)
        assertTrue("left $left vs right $right", left > right * 3)
    }

    @Test
    fun sabineFollowsSizeAndAbsorption() {
        val small = sabineRt60(5f, 6f, 3f, 0.35f)
        assertEquals(0.33f, small, 0.03f)
        assertTrue(sabineRt60(12f, 15f, 6f, 0.2f) > small)
        assertTrue(sabineRt60(5f, 6f, 3f, 0.9f) < small)
        assertTrue(sabineRt60(0f, 0f, 0f, 0.5f) >= 0.2f)
    }

    @Test
    fun placedVoiceStandsWherePut() {
        val room = StemRoom(sampleRate)
        val placements =
            StemRoomParams.DEFAULT_PLACEMENTS.mapIndexed { index, placement ->
                if (index == Stem.VOICE.ordinal) {
                    placement.copy(azimuthDeg = -60f, gain = 1f)
                } else {
                    placement.copy(gain = 0f)
                }
            }
        val params = StemRoomParams(wet = 0f, placements = placements)
        var leftEnergy = 0.0
        var rightEnergy = 0.0
        for (i in 0 until sampleRate) {
            val v = (0.5 * sin(2 * PI * 1_000 * i / sampleRate)).toFloat()
            val frame = floatArrayOf(v, v)
            room.process(frame, params)
            if (i > 8_192) {
                leftEnergy += frame[0] * frame[0]
                rightEnergy += frame[1] * frame[1]
            }
        }
        assertTrue("left $leftEnergy vs right $rightEnergy", leftEnergy > rightEnergy * 4)
    }

    @Test
    fun roomAnswersAfterTheSoundStops() {
        fun tailEnergy(wet: Float): Double {
            val room = StemRoom(sampleRate)
            val params =
                StemRoomParams(
                    widthM = 10f,
                    depthM = 12f,
                    heightM = 5f,
                    absorption = 0.15f,
                    wet = wet,
                )
            var energy = 0.0
            for (i in 0 until sampleRate * 2) {
                val v =
                    if (i < sampleRate / 5) {
                        (0.5 * sin(2 * PI * 440 * i / sampleRate)).toFloat()
                    } else {
                        0f
                    }
                val frame = floatArrayOf(v, v)
                room.process(frame, params)
                assertTrue(frame[0].isFinite() && frame[1].isFinite())
                if (i > sampleRate * 3 / 2) energy += frame[0] * frame[0] + frame[1] * frame[1]
            }
            return energy
        }
        assertTrue(tailEnergy(0.8f) > tailEnergy(0f) * 10 + 1e-6)
    }

    @Test
    fun voiceBudgetFollowsTier() {
        assertEquals(2, StemRoom(sampleRate, StemTier.LOW).voiceBudget)
        assertEquals(5, StemRoom(sampleRate, StemTier.MEDIUM).voiceBudget)
        assertEquals(512, StemRoom(sampleRate, StemTier.LOW).latencyFrames)
        assertEquals(1_024, StemRoom(sampleRate, StemTier.MEDIUM).latencyFrames)
    }

    @Test
    fun lowTierTailLevelUsesOnlyTheActiveStems() {
        // On LOW only sub and centre are placed, so the tail's feed must
        // be shared between those two voices, not all five splitter stems.
        // Dividing by five made the tail 2.5x quieter (about 0.16x in
        // energy), well below the full tier's tail.
        fun tailEnergy(tier: StemTier): Double {
            val room = StemRoom(sampleRate, tier)
            val params =
                StemRoomParams(
                    widthM = 10f,
                    depthM = 12f,
                    heightM = 5f,
                    absorption = 0.15f,
                    wet = 0.8f,
                )
            var energy = 0.0
            for (i in 0 until sampleRate * 2) {
                val v =
                    if (i < sampleRate / 5) {
                        (0.5 * sin(2 * PI * 440 * i / sampleRate)).toFloat()
                    } else {
                        0f
                    }
                val frame = floatArrayOf(v, v)
                room.process(frame, params)
                assertTrue(frame[0].isFinite() && frame[1].isFinite())
                if (i > sampleRate * 3 / 2) energy += frame[0] * frame[0] + frame[1] * frame[1]
            }
            return energy
        }
        val low = tailEnergy(StemTier.LOW)
        val medium = tailEnergy(StemTier.MEDIUM)
        assertTrue("LOW tail $low vs MEDIUM $medium", low > 0.0 && low > medium)
    }

    @Test
    fun changingRoomShapeAndAbsorptionGlidesInsteadOfStepping() {
        val room = StemRoom(sampleRate)
        val base = StemRoomParams(wet = 0.8f)
        val changed =
            base.copy(widthM = 20f, depthM = 20f, heightM = 10f, absorption = 1f)
        val frame = FloatArray(2)
        var prev = 0f
        var baselineMax = 0f
        for (i in 0 until sampleRate) {
            frame[0] = 0.3f
            frame[1] = 0.3f
            room.process(frame, base)
            if (i >= sampleRate - 2_048) {
                baselineMax = maxOf(baselineMax, abs(frame[0] - prev))
            }
            prev = frame[0]
        }
        var transitionMax = 0f
        for (i in 0 until 4_096) {
            frame[0] = 0.3f
            frame[1] = 0.3f
            room.process(frame, changed)
            val step = abs(frame[0] - prev)
            transitionMax = maxOf(transitionMax, step)
            prev = frame[0]
        }
        println("geometry step $transitionMax baseline $baselineMax")
        assertTrue(
            "step $transitionMax vs baseline $baselineMax",
            transitionMax < maxOf(baselineMax * 6f, 0.005f),
        )
    }

    @Test
    fun nonFiniteInputCannotPoisonTheRoom() {
        val room = StemRoom(sampleRate)
        val params = StemRoomParams()
        repeat(4_096) {
            val frame = floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY)
            room.process(frame, params)
            assertTrue(frame[0].isFinite() && frame[1].isFinite())
        }
        var heard = 0f
        for (i in 0 until sampleRate / 2) {
            val v = (0.5 * sin(2 * PI * 440 * i / sampleRate)).toFloat()
            val frame = floatArrayOf(v, v)
            room.process(frame, params)
            heard = maxOf(heard, kotlin.math.abs(frame[0]))
        }
        assertTrue(heard > 0.01f)
    }

    /**
     * The splitter takes both channels through one transform and never
     * transforms the centre. Each stem must still be what its weights
     * make of the plain spectrum of the window, worked out here the long way.
     */
    @Test
    fun everyStemIsItsShareOfThePlainSpectrum() {
        for (tier in listOf(StemTier.LOW, StemTier.MEDIUM)) {
            val n = if (tier == StemTier.LOW) 512 else 1024
            val random = java.util.Random(3)
            val sound = Array(2) { c -> DoubleArray(n) { 0.3 * sin(2 * PI * 9.3 * it / n + c) + 0.2 * random.nextGaussian() } }
            val splitter = StemSplitter(48_000, tier)
            val out = FloatArray(splitter.stemCount * 2)
            for (i in 0 until n) splitter.process(sound[0][i].toFloat(), sound[1][i].toFloat(), out)
            val window = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / n) }
            val re = Array(2) { DoubleArray(n / 2 + 1) }
            val im = Array(2) { DoubleArray(n / 2 + 1) }
            for (c in 0..1) for (bin in 0..n / 2) for (i in 0 until n) {
                val turn = 2 * PI * (bin.toLong() * i % n) / n
                re[c][bin] += sound[c][i] * window[i] * cos(turn)
                im[c][bin] -= sound[c][i] * window[i] * sin(turn)
            }
            fun step(a: Double, b: Double, x: Double) = ((x - a) / (b - a)).coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
            val shares = Array(n / 2 + 1) { bin ->
                val freq = bin * 48_000.0 / n
                val l = re[0][bin] * re[0][bin] + im[0][bin] * im[0][bin]
                val r = re[1][bin] * re[1][bin] + im[1][bin] * im[1][bin]
                val pan = (r - l) / (l + r)
                val alike = 2 * abs(re[0][bin] * re[1][bin] + im[0][bin] * im[1][bin]) / (l + r)
                val centred = (1 - abs(pan) * 1.6).coerceIn(0.0, 1.0) * (0.35 + 0.65 * alike)
                val sub = 1 - step(90.0, 160.0, freq)
                val voice = (1 - sub) * centred * step(250.0, 400.0, freq) * (1 - step(3_000.0, 4_500.0, freq))
                val left = (1 - sub) * (1 - centred) * (0.5 - 0.5 * pan)
                val right = (1 - sub) * (1 - centred) * (0.5 + 0.5 * pan)
                if (tier == StemTier.LOW) doubleArrayOf(sub, 0.0, 1 - sub, 0.0, 0.0)
                else doubleArrayOf(sub, voice, 1 - sub - voice - left - right, left, right)
            }
            // Until the next window is judged, a hop on, all that is heard is this one.
            for (i in 0 until n / 4 - 1) {
                splitter.process(0f, 0f, out)
                if (window[i] * window[i] < 1e-3) continue
                for (s in 0 until splitter.stemCount) for (c in 0..1) {
                    var want = 0.0
                    for (bin in 0..n / 2) {
                        val turn = 2 * PI * (bin.toLong() * i % n) / n
                        val both = if (bin == 0 || bin == n / 2) 1.0 else 2.0
                        want += both * shares[bin][s] * (re[c][bin] * cos(turn) - im[c][bin] * sin(turn)) / n
                    }
                    assertEquals("$tier stem $s side $c at $i", want / window[i], out[s * 2 + c].toDouble(), 1e-4)
                }
            }
        }
    }
}
