package com.opentune.playback.dsp

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import com.opentune.data.NerdStats
import com.opentune.data.settings.EightD
import com.opentune.data.settings.EqualizerSettings
import com.opentune.data.settings.FilterType
import com.opentune.data.settings.HeadphoneEq
import com.opentune.data.settings.ParametricFilter
import com.opentune.data.settings.PlaybackSettings
import com.opentune.data.settings.RemixPreset
import com.opentune.data.settings.ReverbLevel
import com.opentune.data.settings.RoomSettings
import com.opentune.data.settings.SettingsState
import com.opentune.data.settings.SoundSettings
import com.opentune.data.settings.Space3DSpeed
import com.opentune.data.settings.reconcileOrbitAndRoom
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BiquadTest {
    private val fs = 48_000.0

    @Test
    fun peakingHitsItsGainAtTheCentreAndLeavesFarFrequenciesAlone() {
        val f = Biquad.peaking(fs, 1_000.0, 1.1, 6.0)
        assertEquals(6.0, f.magnitudeDb(1_000.0, fs), 0.05)
        assertEquals(0.0, f.magnitudeDb(30.0, fs), 0.3)
        assertEquals(0.0, f.magnitudeDb(18_000.0, fs), 0.3)
    }

    @Test
    fun shelvesReachTheirGainAtTheExtremes() {
        assertEquals(9.0, Biquad.lowShelf(fs, 120.0, 9.0).magnitudeDb(20.0, fs), 0.3)
        assertEquals(0.0, Biquad.lowShelf(fs, 120.0, 9.0).magnitudeDb(5_000.0, fs), 0.2)
        assertEquals(-6.0, Biquad.highShelf(fs, 8_000.0, -6.0).magnitudeDb(20_000.0, fs), 0.5)
        assertEquals(0.0, Biquad.highShelf(fs, 8_000.0, -6.0).magnitudeDb(200.0, fs), 0.2)
    }

    @Test
    fun timeDomainOutputMatchesTheDesignedGain() {
        val f = Biquad.peaking(fs, 1_000.0, 1.1, -6.0)
        val n = 48_000
        var inSq = 0.0; var outSq = 0.0
        for (i in 0 until n) {
            val x = sin(2 * PI * 1_000 * i / fs)
            val y = f.process(x)
            if (i > n / 2) { inSq += x * x; outSq += y * y }
        }
        assertEquals(-6.0, 10 * kotlin.math.log10(outSq / inSq), 0.1)
    }
}

class DspAudioProcessorTest {
    private fun pcm16Stereo(frames: Int, gen: (Int) -> Float): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        repeat(frames) { i -> val s = (gen(i) * 32767).toInt().toShort(); b.putShort(s); b.putShort(s) }
        b.flip()
        return b
    }

    private fun run(p: DspAudioProcessor, input: ByteBuffer): ByteBuffer {
        p.queueInput(input)
        return p.output
    }

    private fun configured(params: DspParams): DspAudioProcessor = DspAudioProcessor().apply {
        this.params = params
        configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
        flush()
    }

    @Test
    fun neutralSettingsPassSamplesThroughUnchanged() {
        val p = configured(DspParams())
        val input = pcm16Stereo(1_000) { sin(it / 10.0).toFloat() * 0.5f }
        val copy = ByteBuffer.allocate(input.remaining()).put(input.duplicate()).apply { flip() }
        val out = run(p, input)
        assertEquals(copy.remaining(), out.remaining())
        while (copy.hasRemaining()) assertEquals(copy.get(), out.get())
    }

    @Test
    fun sleepTimerGainTurnsTheSignalDown() {
        try {
            for (params in listOf(DspParams(), DspParams(EqualizerSettings(enabled = true, preampDb = 0.5f)))) {
                DspAudioProcessor.masterGain = 0.5f
                val out = run(configured(params), pcm16Stereo(4_800) { 0.6f })
                // Past the limiter's 4 ms lookahead: a boosting chain
                // is a pure delay below the ceiling, so the first
                // frames are the delay filling, not the gain. Steady
                // state is input * preamp * master.
                val steady = out.getShort(2_400 * 2 * 2).toInt()
                assertEquals(0.6 * params.preampGain * 0.5 * 32767, steady.toDouble(), 32767 * 0.01)
            }
        } finally {
            DspAudioProcessor.masterGain = 1f
        }
        // The fade: a little over three minutes at most, gentle at first, silent at the end.
        assertEquals(180_000L, com.opentune.playback.SleepTimer.fadeMsFor(60 * 60_000L))
        assertEquals(5 * 60_000L / 3, com.opentune.playback.SleepTimer.fadeMsFor(5 * 60_000L))
        assertEquals(1f, com.opentune.playback.SleepTimer.gainAt(0f), 0.001f)
        assertEquals(0f, com.opentune.playback.SleepTimer.gainAt(1f), 0.001f)
        assert(com.opentune.playback.SleepTimer.gainAt(0.25f) > 0.7f)
    }

    @Test
    fun eightDCirclesFromOneEarToTheOther() {
        // A 4-second circle at 48 kHz: a quarter of the way round the sound is on the right, three quarters on the left.
        val p = configured(DspParams(eightDPeriod = 4f))
        val frames = 48_000 * 4
        val out = run(p, pcm16Stereo(frames) { 0.4f })
        fun level(from: Int, to: Int, channel: Int): Double {
            var sum = 0.0
            for (i in from until to) sum += kotlin.math.abs(out.getShort((i * 2 + channel) * 2).toInt())
            return sum / (to - from)
        }
        val q = frames / 4
        assert(level(q - 2_000, q + 2_000, 1) > 3 * level(q - 2_000, q + 2_000, 0)) { "right ear louder at a quarter turn" }
        assert(level(3 * q - 2_000, 3 * q + 2_000, 0) > 3 * level(3 * q - 2_000, 3 * q + 2_000, 1)) { "left ear louder at three quarters" }
        assertEquals(false, DspParams(eightDPeriod = 4f).isNeutral)
    }

    @Test
    fun spaceGoesRoundEverySide() {
        // Over a few turns the sound passes right, left, in front, behind, overhead and below.
        val fs = 48_000
        val space = Space3D(fs)
        val frame = FloatArray(2)
        var maxX = 0f; var minX = 0f; var maxY = 0f; var minY = 0f; var maxZ = 0f; var minZ = 0f
        // The phase is integrated by the processor now, once for both
        // modes; here it is advanced the same way, a 4-second turn
        // with the tilt swinging once per three turns.
        var turn = 0.0
        var tilt = 0.0
        repeat(fs * 4 * 3) {
            frame[0] = 0.3f; frame[1] = 0.3f
            val step = 2 * PI / (4.0 * fs)
            turn += step
            tilt += step / 3.0
            space.process(frame, turn, tilt)
            maxX = maxOf(maxX, space.x); minX = minOf(minX, space.x)
            maxY = maxOf(maxY, space.y); minY = minOf(minY, space.y)
            maxZ = maxOf(maxZ, space.z); minZ = minOf(minZ, space.z)
            assert(frame[0].isFinite() && frame[1].isFinite())
        }
        assert(maxX > 0.99f && minX < -0.99f) { "side to side" }
        assert(maxY > 0.9f && minY < -0.9f) { "front and back" }
        assert(maxZ > 0.8f && minZ < -0.8f) { "overhead and below" }
    }

    @Test
    fun spaceMovesTheSoundBetweenTheEars() {
        val p = configured(DspParams(spacePeriod = 4f))
        val frames = 48_000 * 4
        val out = run(p, pcm16Stereo(frames) { 0.4f })
        fun level(from: Int, to: Int, channel: Int): Double {
            var sum = 0.0
            for (i in from until to) sum += kotlin.math.abs(out.getShort((i * 2 + channel) * 2).toInt())
            return sum / (to - from)
        }
        val q = frames / 4
        assert(level(q - 1_000, q + 1_000, 1) > 2 * level(q - 1_000, q + 1_000, 0)) { "right ear louder at a quarter turn" }
        assert(level(3 * q - 1_000, 3 * q + 1_000, 0) > 2 * level(3 * q - 1_000, 3 * q + 1_000, 1)) { "left ear louder at three quarters" }
        assertEquals(false, DspParams(spacePeriod = 4f).isNeutral)
        assertEquals(true, DspParams(spacePeriod = 4f).canBoost)
    }

    @Test
    fun switchingOrbitModesKeepsThePhase() {
        // One integrator turns both modes: a second of 8D at a
        // 4-second period stands a quarter turn round, and switching
        // to 3D (or changing speed) carries on from there at the new
        // rate — the sound never jumps to wherever a second clock
        // had wandered, and the tilt keeps its place in the swing.
        val p = configured(DspParams(eightDPeriod = 4f))
        run(p, pcm16Stereo(48_000) { 0.4f })
        assertEquals(PI / 2, p.orbitPhase, 1e-9)
        assertEquals(PI / 6, p.orbitTiltPhase, 1e-9)

        p.params = DspParams(spacePeriod = 2f)
        run(p, pcm16Stereo(48_000) { 0.4f })
        // Half a turn more at the faster period, from the same place.
        assertEquals(PI / 2 + PI, p.orbitPhase, 1e-9)
        assertEquals(PI / 6 + PI / 3, p.orbitTiltPhase, 1e-9)

        // Off means off: the phase stands still.
        p.params = DspParams()
        run(p, pcm16Stereo(48_000) { 0.4f })
        assertEquals(PI / 2 + PI, p.orbitPhase, 1e-9)
    }

    @Test
    fun orbitAnchorReadsBackWhereTheSoundStands() {
        // Buffers starting at song positions 10.0s and 11.0s, one
        // second of frames each at a 4-second period. The limiter's
        // 4 ms lookahead delays the sound, so the anchor after the
        // second buffer stands at 11.004s with a quarter turn of
        // phase, and reading it back at 10.004s — behind the
        // anchor, where the ear still is — gives the phase the
        // sound had there. Rate is measured from the starts.
        val p = configured(DspParams(eightDPeriod = 4f))
        p.bufferSongUs = 10_000_000L
        run(p, pcm16Stereo(48_000) { 0.4f })
        p.bufferSongUs = 11_000_000L
        run(p, pcm16Stereo(48_000) { 0.4f })
        val into = DoubleArray(2)
        OrbitTurn.phaseAt(11_004L, 4f, into)
        assertEquals(PI / 2, into[0], 1e-9)
        OrbitTurn.phaseAt(10_004L, 4f, into)
        assertEquals(0.0, into[0], 1e-9)
        OrbitTurn.phaseAt(12_004L, 4f, into)
        assertEquals(PI, into[0], 1e-9)
        assertEquals(1.0, OrbitTurn.rate(), 1e-9)
    }

    @Test
    fun roomPlacesTheSoundWhereItStands() {
        fun level(params: DspParams, channel: Int): Double {
            val out = run(configured(params), pcm16Stereo(48_000) { 0.4f })
            var sum = 0.0
            for (i in 24_000 until 48_000) sum += kotlin.math.abs(out.getShort((i * 2 + channel) * 2).toInt())
            return sum / 24_000
        }
        val right = DspParams(room = RoomParams(azimuth = 1f, front = 0.2f, distance = 1f, wet = 0f))
        assert(level(right, 1) > 3 * level(right, 0)) { "source on the right is heard on the right" }
        val left = DspParams(room = RoomParams(azimuth = -1f, front = 0.2f, distance = 1f, wet = 0f))
        assert(level(left, 0) > 3 * level(left, 1)) { "source on the left is heard on the left" }
        val near = DspParams(room = RoomParams(azimuth = 0f, front = 0.6f, distance = 0.4f, wet = 0f))
        val far = DspParams(room = RoomParams(azimuth = 0f, front = 0.6f, distance = 2.4f, wet = 0f))
        assert(level(near, 0) > 1.4 * level(far, 0)) { "further away is quieter" }
        assertEquals(false, right.isNeutral)
        assertEquals(true, right.canBoost)
    }

    @Test
    fun roomSourceByTheListenersLeftEarIsHeardOnTheLeft() {
        // The listener's back is to the viewer in the room picture:
        // they face the front wall, away from us, so their left ear
        // is toward smaller x — the picture's left, and the Left to
        // right slider's left. A source placed at smaller x than the
        // listener stands by the left ear. Its azimuth must be
        // negative, and through the whole chain the left channel
        // must carry it louder.
        val placed = RoomSettings(sourceX = -0.8f, sourceY = -0.45f, listenerX = 0f, listenerY = -0.45f)
        assertTrue("source by the left ear has negative azimuth", placed.azimuth < 0f)
        fun level(channel: Int): Double {
            val params = DspParams(
                room = RoomParams(
                    azimuth = placed.azimuth, front = placed.front,
                    distance = placed.distance, wet = 0f,
                ),
            )
            val out = run(configured(params), pcm16Stereo(48_000) { 0.4f })
            var sum = 0.0
            for (i in 24_000 until 48_000) sum += abs(out.getShort((i * 2 + channel) * 2).toInt())
            return sum / 24_000
        }
        assertTrue("left ear hears it louder", level(0) > 2 * level(1))
        // And mirrored: larger x than the listener is their right side.
        val mirrored = RoomSettings(sourceX = 0.8f, sourceY = -0.45f, listenerX = 0f, listenerY = -0.45f)
        assertTrue("source by the right ear has positive azimuth", mirrored.azimuth > 0f)
        // Front is the deep end, beyond the listener: a source at
        // larger y stands in front of them, at smaller y behind.
        val ahead = RoomSettings(sourceX = 0f, sourceY = 0.55f, listenerX = 0f, listenerY = -0.45f)
        assertTrue("source beyond the listener is in front", ahead.front > 0f)
        val behind = RoomSettings(sourceX = 0f, sourceY = -0.9f, listenerX = 0f, listenerY = -0.45f)
        assertTrue("source toward the viewer is behind", behind.front < 0f)
    }

    @Test
    fun roomEchoesOutliveTheSource() {
        // A short burst, then silence: the room keeps answering after it.
        val room = RoomSim(48_000)
        val frame = FloatArray(2)
        var tail = 0f
        repeat(48_000) { i ->
            frame[0] = if (i < 480) 0.5f else 0f
            frame[1] = frame[0]
            room.process(frame, RoomParams(azimuth = 0f, front = 0.6f, distance = 1f, size = 1f, wet = 0.8f))
            if (i in 4_800 until 24_000) tail = maxOf(tail, kotlin.math.abs(frame[0]), kotlin.math.abs(frame[1]))
            assert(frame[0].isFinite() && frame[1].isFinite())
        }
        assert(tail > 0.005f) { "early echoes still audible 100-500 ms after the burst" }
    }

    @Test
    fun reverbLeavesTheDirectStereoAloneAndRingsAfterIt() {
        // Unplaced, the direct sound stands exactly as it arrived —
        // no mono fold, no ear cues — and only the room's answer is
        // added around it, outliving the burst that fed it.
        val params = ReverbLevel.LARGE_HALL.roomParams(1f)!!
        assertEquals(false, params.placed)
        val room = RoomSim(48_000)
        val frame = FloatArray(2)
        var tail = 0f
        repeat(48_000) { i ->
            frame[0] = if (i < 480) 0.5f else 0f
            frame[1] = if (i < 480) 0.1f else 0f
            room.process(frame, params)
            if (i < 100) {
                // Before the first echo can arrive, out is in, channel
                // for channel: the stereo difference is kept whole.
                assertEquals(0.5f, frame[0], 0f)
                assertEquals(0.1f, frame[1], 0f)
            }
            if (i in 4_800 until 24_000) tail = maxOf(tail, abs(frame[0]), abs(frame[1]))
            assert(frame[0].isFinite() && frame[1].isFinite())
        }
        assert(tail > 0.01f) { "the hall still answers 100-500 ms after the burst" }
    }

    @Test
    fun largerReverbRingsLongerThanSmaller() {
        fun lateEnergy(level: ReverbLevel): Double {
            val room = RoomSim(48_000)
            val frame = FloatArray(2)
            var energy = 0.0
            repeat(96_000) { i ->
                frame[0] = if (i < 480) 0.5f else 0f
                frame[1] = frame[0]
                room.process(frame, level.roomParams(1f)!!)
                if (i >= 48_000) energy += frame[0] * frame[0] + frame[1] * frame[1]
            }
            return energy
        }
        val small = lateEnergy(ReverbLevel.SMALL_ROOM)
        val hall = lateEnergy(ReverbLevel.LARGE_HALL)
        // A second after a 10 ms burst the small room is done and the
        // large hall is still ringing: ordering, not just presence.
        assertTrue("large hall still rings at 1-2 s", hall > 0.1)
        assertTrue("and far longer than the small room", hall > 10 * small)
    }

    @Test
    fun reverbRoomParamsCarryPreDelay() {
        assertEquals(60f, ReverbLevel.LARGE_HALL.roomParams(1f, 60f)!!.preDelayMs, 0f)
        assertEquals(0f, ReverbLevel.LARGE_HALL.roomParams(1f, 0f)!!.preDelayMs, 0f)
    }

    @Test
    fun reverbOffOrTurnedDownIsNeutral() {
        // Nothing to hear is null, so the chain stays neutral instead
        // of running an engine that adds silence.
        assertEquals(null, ReverbLevel.OFF.roomParams(1f))
        assertEquals(null, ReverbLevel.LARGE_HALL.roomParams(0f))
        assertTrue(DspParams(room = ReverbLevel.OFF.roomParams(1f)).isNeutral)
        // The amount scales the echoes and the tail together, bounded.
        val full = ReverbLevel.PLATE.roomParams(1f)!!
        val more = ReverbLevel.PLATE.roomParams(3f)!!
        assertEquals(full.wet * 1.5f, more.wet, 0.001f)
        assertEquals(full.tail * 1.5f, more.tail, 0.001f)
        assertEquals(full.decay, more.decay, 0f)
        // Presets still match at the tuned amount, and only there.
        assertEquals(
            RemixPreset.SLOWED_REVERB,
            RemixPreset.matching(SoundSettings(0.82f, 0.82f, ReverbLevel.LARGE_HALL)),
        )
        assertEquals(
            null,
            RemixPreset.matching(
                SoundSettings(0.82f, 0.82f, ReverbLevel.LARGE_HALL, reverbAmount = 0.5f),
            ),
        )
    }

    @Test
    fun roomHeightSignAndDistanceOrdering() {
        // Level with the ears: no elevation. The defaults stand the
        // music a touch above the listener, as the picture draws it.
        val level = RoomSettings(sourceHeight = 0.39f, listenerHeight = 0.39f)
        assertEquals(0f, level.elevation, 0.001f)
        assertTrue("defaults stand slightly above", RoomSettings().elevation > 0f)
        // Raised music is above, lowered music below, and raising
        // the listener past the music puts the music below instead:
        // only the gap between the heights is heard.
        val raised = RoomSettings(sourceHeight = 1f)
        val lowered = RoomSettings(sourceHeight = 0f)
        val listenerUp = RoomSettings(listenerHeight = 1f)
        assertTrue("raised source is above the ears", raised.elevation > 0.5f)
        assertTrue("lowered source is below the ears", lowered.elevation < -0.4f)
        assertTrue("raised listener hears it from below", listenerUp.elevation < -0.5f)
        // Either way off level is further away than level, at the
        // same spot on the floor — height is distance too.
        assertTrue("raised is further than level", raised.distance > level.distance)
        assertTrue("lowered is further than level", lowered.distance > level.distance)
        // Both points lifted together: same gap, same hearing.
        val bothUp = RoomSettings(sourceHeight = 0.92f, listenerHeight = 0.89f)
        assertEquals(RoomSettings().elevation, bothUp.elevation, 0.001f)
        assertEquals(RoomSettings().distance, bothUp.distance, 0.001f)
        // Same spot on the floor, music at the ceiling: overhead.
        val overhead = RoomSettings(
            sourceX = 0f, sourceY = -0.2f, sourceHeight = 1f,
            listenerX = 0f, listenerY = -0.2f, listenerHeight = 0.39f,
        )
        assertEquals(1f, overhead.elevation, 0.001f)
    }

    @Test
    fun roomHeightDullsTrebleAndCentresTheSideCues() {
        fun level(freq: Double, params: RoomParams, channel: Int): Double {
            val room = RoomSim(48_000)
            val frame = FloatArray(2)
            var sum = 0.0
            repeat(48_000) { i ->
                frame[0] = (0.4 * sin(2 * PI * freq * i / 48_000)).toFloat()
                frame[1] = frame[0]
                room.process(frame, params)
                if (i >= 24_000) sum += abs(frame[channel])
            }
            return sum / 24_000
        }
        val atEars = RoomParams(azimuth = 0f, front = 0.6f, distance = 0.65f, elevation = 0f, wet = 0f, tail = 0f)
        val above = atEars.copy(elevation = 0.8f)
        val below = atEars.copy(elevation = -0.8f)
        // Off level either way, the treble dulls — above and below
        // alike — while the low end stands where it was: a shading,
        // not a volume cut.
        assertTrue(
            "above the ears is duller up top",
            level(8_000.0, above, 0) < 0.85 * level(8_000.0, atEars, 0),
        )
        assertTrue(
            "below the ears is duller up top",
            level(8_000.0, below, 0) < 0.85 * level(8_000.0, atEars, 0),
        )
        assertTrue(
            "the low end is untouched by height",
            level(200.0, above, 0) > 0.95 * level(200.0, atEars, 0),
        )
        // Hard right at ear level is all right ear; the same placing
        // lifted overhead keeps its side but softens toward the
        // middle — overhead has little left or right in it.
        val side = RoomParams(azimuth = 1f, front = 0.2f, distance = 1f, elevation = 0f, wet = 0f, tail = 0f)
        val sideHigh = side.copy(elevation = 0.95f)
        val ratioLevel = level(1_000.0, side, 1) / level(1_000.0, side, 0).coerceAtLeast(1e-9)
        val ratioHigh = level(1_000.0, sideHigh, 1) / level(1_000.0, sideHigh, 0)
        assertTrue("hard right at ear level", ratioLevel > 10)
        assertTrue("lifted, the side softens toward the middle", ratioHigh in 1.2..3.0)
    }

    @Test
    fun balanceFullyRightSilencesTheLeftChannel() {
        val p = configured(DspParams(EqualizerSettings(enabled = true, balance = 1f)))
        val out = run(p, pcm16Stereo(500) { 0.5f })
        repeat(500) { assertEquals(0, out.getShort().toInt()); assertTrue(out.getShort() > 15_000) }
    }

    @Test
    fun boostsAreLimitedInsteadOfClipping() {
        val p = configured(DspParams(EqualizerSettings(enabled = true, preampDb = 12f)))
        val out = run(p, pcm16Stereo(2_000) { sin(2 * PI * 440 * it / 48_000).toFloat() * 0.9f })
        var peak = 0
        while (out.hasRemaining()) peak = maxOf(peak, abs(out.getShort().toInt()))
        assertTrue("peak $peak stays under full scale", peak < 32_767)
        assertTrue("but is still loud", peak > 28_000)
    }

    @Test
    fun cutsOnlyLeaveFullScalePeaksUntouched() {
        // A cut can't clip, so nothing should limit. A 1 kHz cut has unity gain
        // at DC, so near-full-scale DC must come out at the same level; with the
        // limiter engaged it would be squeezed to about 0.95.
        val p = configured(DspParams(EqualizerSettings(enabled = true, bands = List(15) { if (it == 8) -3f else 0f })))
        val out = run(p, pcm16Stereo(5_000) { 0.99f })
        var last = 0
        while (out.hasRemaining()) last = out.getShort().toInt()
        assertTrue("got $last", last > 32_300)
    }

    @Test
    fun onlyBoostingChainsUseTheLimiter() {
        assertTrue(!DspParams().canBoost)
        assertTrue(!DspParams(EqualizerSettings(enabled = true, bands = List(15) { if (it == 0) -2f else 0f })).canBoost)
        assertTrue(DspParams(EqualizerSettings(enabled = true, bassDb = 2f)).canBoost)
        assertTrue(DspParams(bassBoost = 100).canBoost)
    }

    @Test
    fun eqBoostsGetMatchingHeadroom() {
        // A single +6 dB band: the limiter absorbs 3 dB of it on peaks,
        // so headroom pays only the other 3 instead of the whole boost.
        val p = DspParams(EqualizerSettings(enabled = true, bands = List(15) { if (it == 0) 6f else 0f }))
        assertEquals(dbToGain(-3f), p.preampGain, 1e-4f)
        // A boost inside the limiter's room pays no headroom at all.
        val small = DspParams(EqualizerSettings(enabled = true, bands = List(15) { if (it == 0) 2f else 0f }))
        assertEquals(1f, small.preampGain, 1e-4f)
        // Cuts never pay.
        assertEquals(1f, DspParams(EqualizerSettings(enabled = true, bands = List(15) { if (it == 0) -3f else 0f })).preampGain, 1e-4f)
    }

    @Test
    fun preampHeadroomOnlyPaysForStagesThatRun() {
        val eq = EqualizerSettings(enabled = true, bands = List(15) { if (it == 0) 6f else 0f })
        val p = DspParams(equalizer = eq, bassBoost = 1_000, clarity = true)
        assertEquals(
            dbToGain(-(kotlin.math.sqrt(36f + 144f) - 3f)),
            p.preampGain(EqLevel.FULL),
            1e-4f,
        )
        assertEquals(dbToGain(-3f), p.preampGain(EqLevel.SIMPLE), 1e-4f)
        assertEquals(1f, p.preampGain(EqLevel.OFF), 1e-4f)
        val headphone = HeadphoneEq(
            name = "test",
            source = "test",
            preampDb = -6f,
            filters = listOf(ParametricFilter(FilterType.PEAK, 1_000f, 1f, 6f)),
        )
        val onlyHeadphone = DspParams(equalizer = EqualizerSettings(headphone = headphone))
        assertEquals(dbToGain(-6f), onlyHeadphone.preampGain(EqLevel.FULL), 1e-4f)
        assertEquals(1f, onlyHeadphone.preampGain(EqLevel.SIMPLE), 1e-4f)
        assertEquals(1f, onlyHeadphone.preampGain(EqLevel.OFF), 1e-4f)
    }

    @Test
    fun planShedHeadphonePreampDoesNotAttenuateTheSignal() {
        val heavy = HeadphoneEq(
            name = "test",
            source = "test",
            preampDb = -6f,
            filters = List(100) { ParametricFilter(FilterType.PEAK, 1_000f, 1f, 1f) },
        )
        val params = DspParams(
            equalizer = EqualizerSettings(headphone = heavy),
            tier = DeviceTier.LOW,
        )
        assertEquals(EqLevel.SIMPLE, planEngines(params).eqLevel)
        val out = run(configured(params), pcm16Stereo(4_800) { 0.6f })
        val steady = out.getShort(2_400 * 2 * 2).toInt()
        assertEquals(0.6 * 32767, steady.toDouble(), 32767 * 0.01)
    }

    @Test
    fun softLimitIsTransparentBelowTheKnee() {
        assertEquals(0.5f, DspAudioProcessor.softLimit(0.5f), 0f)
        assertTrue(DspAudioProcessor.softLimit(3f) < 1f)
        assertTrue(DspAudioProcessor.softLimit(-3f) > -1f)
    }

    @Test
    fun spatialWideningKeepsMonoContentIntact() {
        val p = configured(DspParams(spatial = true))
        val out = run(p, pcm16Stereo(200) { 0.3f })
        repeat(200) { val l = out.getShort(); val r = out.getShort(); assertEquals(l, r) }
    }
}

class ClarityTest {
    private val fs = 48_000.0

    /** The combined response of every clarity stage at [freq], in dB. */
    private fun responseDb(freq: Double): Double =
        DspParams(clarity = true).stages(fs.toInt()).sumOf { it().magnitudeDb(freq, fs) }

    @Test
    fun liftsPresenceAndAirCutsMud() {
        assertTrue("presence lifted", responseDb(3_400.0) > 2.0)
        assertTrue("air lifted", responseDb(14_000.0) > 2.5)
        assertTrue("low mids cut", responseDb(280.0) < -1.2)
        assertTrue("rumble removed", responseDb(10.0) < -10.0)
    }

    /**
     * Clarity, headroom included, plays about as loud as off: the change in
     * K-weighted level (the weighting loudness meters use) of pink noise
     * and of darker, music-like noise stays within half a dB.
     */
    @Test
    fun keepsTheLoudness() {
        val k = listOf(Biquad.highShelf(fs, 1_681.0, 4.0), Biquad.highPass(fs, 38.0, 0.5))
        val headroomDb = 20 * kotlin.math.log10(DspParams(clarity = true).preampGain.toDouble())
        for (slope in listOf(1.0, 1.5)) {
            var off = 0.0
            var on = 0.0
            val n = 2_000
            for (i in 0 until n) {
                val f = 20.0 * Math.pow(1_000.0, i / (n - 1.0))
                val df = f * Math.log(1_000.0) / (n - 1)
                val weight = df / Math.pow(f, slope) * Math.pow(10.0, k.sumOf { it.magnitudeDb(f, fs) } / 10)
                off += weight
                on += weight * Math.pow(10.0, (responseDb(f) + headroomDb) / 10)
            }
            val changeDb = 10 * kotlin.math.log10(on / off)
            assertEquals("loudness change for 1/f^$slope noise", 0.0, changeDb, 0.5)
        }
    }

    @Test
    fun runsTheLimiterAndLeavesHeadroom() {
        val p = DspParams(clarity = true)
        assertTrue(p.canBoost)
        assertTrue(!p.isNeutral)
        assertEquals(dbToGain(-DspParams.CLARITY_HEADROOM_DB), p.preampGain, 1e-4f)
    }

    @Test
    fun highPassIsFlatInTheBand() {
        val hp = Biquad.highPass(fs, 24.0)
        assertEquals(0.0, hp.magnitudeDb(1_000.0, fs), 0.05)
        assertEquals(-3.0, hp.magnitudeDb(24.0, fs), 0.2)
    }
}

class OutputGainTest {
    @Test
    fun fullVolumeStaysBitExact() {
        assertTrue(DspParams(outputGainDb = 0f).isNeutral)
    }

    @Test
    fun lowerVolumeIsAPlainCut() {
        val p = DspParams(outputGainDb = -12f)
        assertTrue(!p.isNeutral)
        assertTrue(!p.canBoost)
        assertEquals(dbToGain(-12f), p.preampGain, 1e-5f)
    }

    @Test
    fun zeroVolumeIsSilent() {
        assertEquals(0f, DspParams(outputGainDb = com.opentune.playback.BitPerfectUsb.SILENT_DB).preampGain, 0f)
    }
}

class FifteenBandTest {
    @Test
    fun sevenBandCurvesCarryOver() {
        val old = listOf(6f, 0f, 0f, 0f, 0f, 0f, 0f) // +6 dB at 60 Hz only
        val new = com.opentune.data.settings.resampleBands(old)
        assertEquals(15, new.size)
        assertEquals(6f, new[0], 0.01f) // 25 Hz, below the old range: flat at its first value
        assertTrue(new[3] in 0.1f..5.9f) // 100 Hz, between 60 and 150
        assertEquals(0f, new[14], 0.01f)
    }

    @Test
    fun everyPresetHasFifteenBands() {
        com.opentune.data.settings.EqPreset.entries.forEach { assertEquals(it.label, 15, it.bands.size) }
    }
}

class OrbitRoomExclusionTest {
    private fun state(sound: SoundSettings, roomEnabled: Boolean) = SettingsState(
        sound = sound,
        playback = PlaybackSettings(room = RoomSettings(enabled = roomEnabled)),
    )

    @Test
    fun enablingTheOrbitTurnsTheRoomOff() {
        val before = state(SoundSettings(), roomEnabled = true)
        val eightD = reconcileOrbitAndRoom(before, state(SoundSettings(eightD = EightD.MEDIUM), true))
        assertEquals(EightD.MEDIUM, eightD.sound.eightD)
        assertFalse(eightD.playback.room.enabled)
        val space = reconcileOrbitAndRoom(before, state(SoundSettings(space = Space3DSpeed.FAST), true))
        assertEquals(Space3DSpeed.FAST, space.sound.space)
        assertFalse(space.playback.room.enabled)
    }

    @Test
    fun enablingTheRoomTurnsBothOrbitsOff() {
        val before = state(SoundSettings(eightD = EightD.SLOW, space = Space3DSpeed.SLOW), false)
        val after = reconcileOrbitAndRoom(before, state(before.sound, roomEnabled = true))
        assertTrue(after.playback.room.enabled)
        assertEquals(EightD.OFF, after.sound.eightD)
        assertEquals(Space3DSpeed.OFF, after.sound.space)
    }

    @Test
    fun presetsObeyWithoutTouchingTheRoomOtherwise() {
        val roomOn = state(SoundSettings(), roomEnabled = true)
        // The orbit presets are the one way a preset reaches the room.
        for (preset in listOf(RemixPreset.EIGHT_D, RemixPreset.SPACE_3D)) {
            val after = reconcileOrbitAndRoom(roomOn, state(preset.sound, roomEnabled = true))
            assertFalse("${preset.label} turns the room off", after.playback.room.enabled)
            assertEquals(preset.sound, after.sound)
        }
        // Every other preset leaves the room exactly as it was — and
        // reverb beside the room is no conflict at all.
        for (preset in RemixPreset.entries - RemixPreset.EIGHT_D - RemixPreset.SPACE_3D) {
            val after = reconcileOrbitAndRoom(roomOn, state(preset.sound, roomEnabled = true))
            assertTrue("${preset.label} leaves the room on", after.playback.room.enabled)
            assertEquals(preset.sound, after.sound)
        }
    }

    @Test
    fun bothArrivingTogetherLeavesTheRoomStanding() {
        // A stored or imported state carrying the pair, settled
        // against a state with neither: the room's placing is work
        // done by hand, the orbit one tap to bring back.
        val both = state(SoundSettings(eightD = EightD.MEDIUM), roomEnabled = true)
        val after = reconcileOrbitAndRoom(SettingsState(), both)
        assertTrue(after.playback.room.enabled)
        assertEquals(EightD.OFF, after.sound.eightD)
    }

    @Test
    fun aStateAlreadyHoldingBothSettlesOnTheNextChange() {
        val both = state(SoundSettings(space = Space3DSpeed.MEDIUM), roomEnabled = true)
        // An unrelated change: the room stands.
        val unrelated = reconcileOrbitAndRoom(both, both.copy(sound = both.sound.copy(speed = 1.1f)))
        assertTrue(unrelated.playback.room.enabled)
        assertEquals(Space3DSpeed.OFF, unrelated.sound.space)
        // Touching the orbit instead: the orbit stands, the room goes.
        val orbitTouched = reconcileOrbitAndRoom(
            both, both.copy(sound = both.sound.copy(space = Space3DSpeed.FAST)),
        )
        assertEquals(Space3DSpeed.FAST, orbitTouched.sound.space)
        assertFalse(orbitTouched.playback.room.enabled)
    }

    @Test
    fun nothingIsSwitchedBackOn() {
        // The room won and the orbit went off; turning the room off
        // afterwards does not resurrect the orbit.
        val settled = state(SoundSettings(), roomEnabled = true)
        val after = reconcileOrbitAndRoom(settled, state(settled.sound, roomEnabled = false))
        assertFalse(after.playback.room.enabled)
        assertEquals(EightD.OFF, after.sound.eightD)
        assertEquals(Space3DSpeed.OFF, after.sound.space)
        // And with no conflict, a change passes through untouched.
        val plain = state(SoundSettings(reverb = ReverbLevel.PLATE), roomEnabled = true)
        assertEquals(plain, reconcileOrbitAndRoom(SettingsState(), plain))
    }
}

class EnginesWiringTest {
    private fun pcm16Stereo(frames: Int, gen: (Int) -> Float): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        repeat(frames) { i ->
            val s = (gen(i) * 32767).toInt().toShort()
            b.putShort(s)
            b.putShort((s / 2).toShort())
        }
        b.flip()
        return b
    }

    private fun run(params: DspParams, frames: Int = 4_800): ByteBuffer {
        val p = DspAudioProcessor().apply {
            this.params = params
            configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
            flush()
        }
        p.queueInput(pcm16Stereo(frames) { sin(it / 8.0).toFloat() * 0.5f })
        return p.output
    }

    private fun peak(out: ByteBuffer): Int {
        var peak = 0
        while (out.remaining() >= 2) {
            val v = abs(out.getShort().toInt())
            if (v > peak) peak = v
        }
        return peak
    }

    @Test
    fun enginesOffStayNeutralAndCannotBoost() {
        val params = DspParams()
        assertTrue(params.isNeutral)
        assertFalse(params.canBoost)
        // A rack with every unit off, and a mixer at unity with no
        // sends, are still the untouched chain.
        assertTrue(DspParams(studioRack = StudioRackParams()).isNeutral)
        assertTrue(DspParams(mixer = MixerParams(dry = 1f, rackSend = 0f, roomSend = 0f)).isNeutral)
    }

    @Test
    fun crossfeedAloneIsNotNeutralButCannotBoost() {
        val params = DspParams(
            crossfeed = CrossfeedParams(mode = CrossfeedMode.CROSSFEED, amount = 1f),
        )
        assertFalse(params.isNeutral)
        assertFalse(params.canBoost)
        assertTrue(peak(run(params)) > 0)
    }

    @Test
    fun virtualSpeakersAloneCannotBoost() {
        // The far-ear path is evened by the combined direct and
        // around-the-head gain, so centred sound keeps its level and
        // no sample can pass the loudest that entered. The limiter
        // stays out, with its delay, for this feeding alone.
        val params = DspParams(
            crossfeed = CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS, amount = 1f),
        )
        assertFalse(params.isNeutral)
        assertFalse(params.canBoost)
        assertTrue(peak(run(params)) > 0)
    }

    @Test
    fun rackMixerStemAndLoudnessCanBoost() {
        val rack = StudioRackParams(saturation = SaturationParams(enabled = true, drive = 4f))
        assertTrue(DspParams(studioRack = rack).canBoost)
        assertTrue(DspParams(mixer = MixerParams(rackSend = 0.5f)).canBoost)
        assertTrue(DspParams(stemRoom = StemRoomParams()).canBoost)
        assertTrue(DspParams(loudnessDb = 3f).canBoost)
        assertFalse(DspParams(loudnessDb = -3f).canBoost)
        assertFalse(DspParams(loudnessDb = -3f).isNeutral)
    }

    @Test
    fun mixerGraphRunsTheRackAsASend() {
        val rack = StudioRackParams(delay = DelayParams(enabled = true, mix = 0.5f))
        val out = run(
            DspParams(
                studioRack = rack,
                mixer = MixerParams(dry = 1f, rackSend = 0.5f, roomSend = 0f),
                tier = DeviceTier.FLAGSHIP,
            ),
        )
        assertTrue(peak(out) > 0)
    }

    @Test
    fun mixerRoomSendReturnsWetOnlyBesideTheDrySound() {
        // Dry at unity with the room send at its default half: the
        // return is echoes and tail only, so the whole stands near
        // the dry level instead of at one and a half times it.
        fun rmsOf(params: DspParams): Double {
            val out = run(params, frames = 48_000)
            var sum = 0.0
            var count = 0
            while (out.remaining() >= 2) {
                val v = out.getShort() / 32768.0
                sum += v * v
                count++
            }
            return kotlin.math.sqrt(sum / count)
        }
        val dryOnly = rmsOf(
            DspParams(
                mixer = MixerParams(dry = 1f, rackSend = 0f, roomSend = 0f),
                tier = DeviceTier.FLAGSHIP,
            ),
        )
        val withRoomSend = rmsOf(
            DspParams(
                // Unplaced reverb: the direct sound is untouched by the
                // room, so the send adds only its echoes and tail.
                room = RoomParams(placed = false),
                mixer = MixerParams(dry = 1f, rackSend = 0f, roomSend = 0.5f),
                tier = DeviceTier.FLAGSHIP,
            ),
        )
        assertTrue("dry $dryOnly with send $withRoomSend", withRoomSend > dryOnly * 0.9)
        assertTrue("dry $dryOnly with send $withRoomSend", withRoomSend < dryOnly * 1.3)
    }

    @Test
    fun placedRoomStillPlacesTheDryLaneWhenTheMixerOwnsIt() {
        fun level(params: DspParams, channel: Int): Double {
            val out = run(params, frames = 48_000)
            var sum = 0.0
            for (i in 24_000 until 48_000) sum += abs(out.getShort((i * 2 + channel) * 2).toInt())
            return sum / 24_000
        }
        val params = DspParams(
            room = RoomParams(azimuth = 1f, front = 0.2f, distance = 1f, wet = 0f),
            mixer = MixerParams(dry = 1f, rackSend = 0f, roomSend = 0.5f),
            tier = DeviceTier.FLAGSHIP,
        )
        val left = level(params, 0)
        val right = level(params, 1)
        assertTrue("mixer dry lane is placed right: left $left right $right", right > 3 * left)
    }

    @Test
    fun mixerAndRoomFitTheLowTierShare() {
        // Every rack unit on, plus the room as a send, counted
        // honestly: base 48 + mixer 24 + rack 210 (time units capped
        // on this tier) + room 120 stands inside one processor's
        // 600 share of the low tier, so the mixer keeps its sends.
        val rack = StudioRackParams(
            gate = GateParams(enabled = true),
            compressor = CompressorParams(enabled = true),
            transient = TransientParams(enabled = true),
            saturation = SaturationParams(enabled = true),
            filter = TptFilterParams(enabled = true),
            chorus = ChorusParams(enabled = true),
            delay = DelayParams(enabled = true),
            stereo = StereoParams(enabled = true),
            utility = UtilityParams(enabled = true),
        )
        val params = DspParams(
            room = RoomParams(),
            studioRack = rack,
            mixer = MixerParams(dry = 1f, rackSend = 0.5f, roomSend = 0.5f),
            tier = DeviceTier.LOW,
        )
        val plan = planEngines(params)
        assertTrue(plan.mixer != null)
        assertEquals(600, plan.budgetMacPerSample)
        assertEquals(402, plan.totalMacPerSample)
        assertTrue(plan.withinBudget)
        // The low tier caps the rack's time units before anything else.
        assertFalse(plan.rack!!.delay.enabled)
        assertFalse(plan.rack!!.chorus.enabled)
        assertTrue(peak(run(params)) > 0)
    }

    @Test
    fun mixerFallbackSeriesWorkIsBudgeted() {
        // A heavy headphone correction pushes the low tier past its
        // share even with the room send dropped, so the mixer falls
        // back to series — and the series rack and room it falls
        // back to are counted, degraded further until the whole
        // chain fits. Nothing re-enters unbudgeted.
        val rack = StudioRackParams(
            gate = GateParams(enabled = true),
            compressor = CompressorParams(enabled = true),
            transient = TransientParams(enabled = true),
            saturation = SaturationParams(enabled = true),
            filter = TptFilterParams(enabled = true),
            chorus = ChorusParams(enabled = true),
            delay = DelayParams(enabled = true),
            stereo = StereoParams(enabled = true),
            utility = UtilityParams(enabled = true),
        )
        val params = DspParams(
            equalizer = EqualizerSettings(
                headphone = HeadphoneEq(
                    name = "test",
                    source = "test",
                    preampDb = 0f,
                    filters = List(40) {
                        ParametricFilter(FilterType.PEAK, 1_000f, 1f, 1f)
                    },
                ),
            ),
            room = RoomParams(),
            studioRack = rack,
            mixer = MixerParams(dry = 1f, rackSend = 0.5f, roomSend = 0.5f),
            tier = DeviceTier.LOW,
        )
        val plan = planEngines(params)
        assertEquals(null, plan.mixer)
        assertTrue("degraded ${plan.degraded}", "mixer" in plan.degraded)
        // The room the mixer owned stands in series, counted.
        assertTrue(plan.room != null)
        assertTrue(plan.withinBudget)
        assertTrue(plan.totalMacPerSample <= plan.budgetMacPerSample)
        assertTrue(peak(run(params)) > 0)
    }

    @Test
    fun refusedMixerGraphDoesNotRunAnUnsentRack() {
        // A non-finite mixer fader makes the graph builder refuse the
        // routing. With the rack's send down the rack was not counted,
        // so the refused graph must not sneak it into the series path.
        fun rendered(rack: StudioRackParams): ByteArray {
            val out = run(
                DspParams(
                    studioRack = rack,
                    mixer = MixerParams(dry = Float.NaN, rackSend = 0f, roomSend = 0f),
                    tier = DeviceTier.FLAGSHIP,
                ),
            )
            return ByteArray(out.remaining()).also { out.get(it) }
        }
        val rackOff = rendered(StudioRackParams())
        val rackOnUnsent = rendered(
            StudioRackParams(saturation = SaturationParams(enabled = true, drive = 9f)),
        )
        assertTrue("unsent rack fed the refused mixer's fallback", rackOff.contentEquals(rackOnUnsent))
    }

    @Test
    fun refusedMixerGraphFallsBackToTheSeriesRoomOnlyWhenSent() {
        fun level(params: DspParams, channel: Int): Double {
            val out = run(params, frames = 48_000)
            var sum = 0.0
            for (i in 24_000 until 48_000) sum += abs(out.getShort((i * 2 + channel) * 2).toInt())
            return sum / 24_000
        }
        val room = RoomParams(azimuth = 1f, front = 0.2f, distance = 1f, wet = 0f)
        val sent = DspParams(
            room = room,
            mixer = MixerParams(dry = Float.NaN, rackSend = 0f, roomSend = 0.5f),
            tier = DeviceTier.FLAGSHIP,
        )
        val left = level(sent, 0)
        val right = level(sent, 1)
        assertTrue("series room fallback places right: left $left right $right", right > 3 * left)

        val processor = DspAudioProcessor().apply {
            reportsPlan = true
            params = sent
            configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
            flush()
        }
        processor.queueInput(pcm16Stereo(4_800) { sin(it / 8.0).toFloat() * 0.5f })
        val sentReport = NerdStats.engines.value
        assertTrue("room falls back to series and is reported", sentReport?.roomStanding == true)

        val unsent = DspParams(
            room = room,
            mixer = MixerParams(dry = Float.NaN, rackSend = 0f, roomSend = 0f),
            tier = DeviceTier.FLAGSHIP,
        )
        val uLeft = level(unsent, 0)
        val uRight = level(unsent, 1)
        assertTrue(
            "room send down keeps dry unplaced: left $uLeft right $uRight",
            abs(uLeft / uRight - 2.0) < 0.05,
        )

        val second = DspAudioProcessor().apply {
            reportsPlan = true
            params = unsent
            configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
            flush()
        }
        second.queueInput(pcm16Stereo(4_800) { sin(it / 8.0).toFloat() * 0.5f })
        val downReport = NerdStats.engines.value
        assertTrue(
            "room send down is reported stood down",
            downReport != null && downReport.roomRequested && !downReport.roomStanding,
        )
    }

    @Test
    fun lowTierKeepsEqualizerRoomAndRackEssentialsAudible() {
        // The weak-device floor is still a listening chain: the
        // full equalizer, the room and the rack's level-keeping
        // units as sends all stand on the low tier.
        val params = DspParams(
            equalizer = EqualizerSettings(enabled = true, bands = List(15) { 2f }),
            room = RoomParams(),
            studioRack = StudioRackParams(
                gate = GateParams(enabled = true),
                compressor = CompressorParams(enabled = true),
                stereo = StereoParams(enabled = true),
                utility = UtilityParams(enabled = true),
            ),
            mixer = MixerParams(dry = 1f, rackSend = 0.5f, roomSend = 0.5f),
            tier = DeviceTier.LOW,
        )
        val plan = planEngines(params)
        assertTrue(plan.withinBudget)
        assertEquals(EqLevel.FULL, plan.eqLevel)
        assertTrue(plan.room != null)
        assertTrue(plan.mixer != null)
        assertTrue(plan.rack?.anyEnabled == true)
    }

    @Test
    fun stemStandingDownLetsTheRoomBackInBudgeted() {
        // The stem room suppresses the room while it stands. On the
        // low tier it cannot afford to stand, and the room it lets
        // back in is counted in the plan that stands it down.
        val params = DspParams(
            room = RoomParams(),
            stemRoom = StemRoomParams(),
            stemTier = StemTier.LOW,
            tier = DeviceTier.LOW,
        )
        val plan = planEngines(params)
        assertEquals(null, plan.stemRoom)
        assertTrue(plan.room != null)
        assertTrue("degraded ${plan.degraded}", "stem room" in plan.degraded)
        assertEquals(168, plan.totalMacPerSample)
        assertTrue(plan.withinBudget)
    }

    @Test
    fun crossfeedIsBudgetedWhenTheStemRoomStandsDown() {
        // Crossfeed stands down for the stem room; when the stem
        // room itself stands down for cost, crossfeed runs — and
        // its cost is in the total that let it back in.
        val params = DspParams(
            crossfeed = CrossfeedParams(mode = CrossfeedMode.VIRTUAL_SPEAKERS),
            stemRoom = StemRoomParams(),
            stemTier = StemTier.LOW,
            tier = DeviceTier.LOW,
        )
        val plan = planEngines(params)
        assertEquals(null, plan.stemRoom)
        assertEquals(CrossfeedMode.VIRTUAL_SPEAKERS, plan.crossfeed.mode)
        // Crossfeed alone cannot boost, so the limiter's share is not counted.
        assertEquals(56, plan.totalMacPerSample)
        assertFalse(plan.canBoost)
        assertFalse(plan.neutral)
        assertTrue(plan.withinBudget)
    }

    @Test
    fun droppedMixerIsNeutralAndCannotBoost() {
        val params = DspParams(
            mixer = MixerParams(dry = 1f, rackSend = 0.5f, roomSend = 0.5f),
        )
        val plan = planEngines(params)
        assertEquals(null, plan.mixer)
        assertTrue(plan.neutral)
        assertFalse(plan.canBoost)
        assertFalse(plan.canBoostOn(1))
        val processor = DspAudioProcessor().apply {
            this.params = params
            configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
            flush()
        }
        assertFalse(processor.effectiveNeutral)
        val input = pcm16Stereo(1_000) { sin(it / 10.0).toFloat() * 0.5f }
        val copy = ByteBuffer.allocate(input.remaining()).put(input.duplicate()).apply { flip() }
        processor.queueInput(input)
        val out = processor.output
        assertTrue(processor.effectiveNeutral)
        assertEquals(copy.remaining(), out.remaining())
        while (copy.hasRemaining()) assertEquals(copy.get(), out.get())
    }

    /** Shedding under load must never turn the music up. */
    @Test
    fun shedPlanKeepsTheListenersCuts() {
        val params = DspParams(EqualizerSettings(enabled = true, preampDb = -6f), loudnessDb = -8f)
        for (level in 0..4) {
            val plan = planEngines(params, shedLevel = level)
            assertEquals(-8f, plan.loudnessDb)
            assertEquals(params.preampGain, params.preampGain(plan.eqLevel), 1e-6f)
        }
    }

    @Test
    fun shedPlanStopsPayingForBoostThatNoLongerRuns() {
        val params = DspParams(bassBoost = 500, clarity = true, tier = DeviceTier.FLAGSHIP)
        val whole = planEngines(params)
        assertTrue(whole.canBoost)
        assertFalse(whole.neutral)
        val shed = planEngines(params, shedLevel = 3)
        assertEquals(EqLevel.SIMPLE, shed.eqLevel)
        assertFalse(shed.canBoost)
        assertTrue(shed.neutral)
        assertTrue(shed.totalMacPerSample < whole.totalMacPerSample)
        // A listener EQ boost still running at SIMPLE keeps its limiter.
        val band = DspParams(
            EqualizerSettings(enabled = true, bands = List(15) { if (it == 0) 3f else 0f }),
        )
        val simple = planEngines(band, shedLevel = 3)
        assertEquals(EqLevel.SIMPLE, simple.eqLevel)
        assertTrue(simple.canBoost)
        assertTrue(simple.baseCanBoost)
        // EqLevel.OFF leaves stereo balance active but cannot boost; mono
        // does not run the stereo-only balance, so it passes untouched.
        val balanced = DspParams(EqualizerSettings(enabled = true, balance = 0.5f))
        val off = planEngines(balanced, shedLevel = 4)
        assertEquals(EqLevel.OFF, off.eqLevel)
        assertFalse(off.canBoost)
        assertFalse(off.neutral)
        assertFalse(off.baseActive)
        assertTrue(off.neutralOn(1))
        assertFalse(off.neutralOn(2))
    }

    @Test
    fun monoIgnoresStereoOnlyBoostsAndSkipsTheLimiter() {
        val params = DspParams(spatial = true, tier = DeviceTier.FLAGSHIP)
        val plan = planEngines(params)
        assertTrue(plan.spatialWiden)
        assertTrue(plan.canBoost)
        assertFalse(plan.canBoostOn(1))
        val processor = DspAudioProcessor().apply {
            this.params = params
            configure(AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
            flush()
        }
        val input = ByteBuffer.allocateDirect(500 * 2).order(ByteOrder.nativeOrder())
        repeat(500) { input.putShort((sin(it / 8.0) * 12_000).toInt().toShort()) }
        input.flip()
        val copy = ByteBuffer.allocate(input.remaining()).put(input.duplicate()).apply { flip() }
        processor.queueInput(input)
        val out = processor.output
        assertEquals(copy.remaining(), out.remaining())
        while (copy.hasRemaining()) assertEquals(copy.get(), out.get())
        // The same layout still runs the limiter for an EQ boost that can run.
        val boosted = planEngines(
            DspParams(EqualizerSettings(enabled = true, bands = List(15) { if (it == 0) 3f else 0f })),
        )
        assertTrue(boosted.canBoostOn(1))
    }

    @Test
    fun sheddingTheBoostStopsTheLimiterAndReturnsToTheFastPath() {
        val active = DspParams(bassBoost = 500, clarity = true, tier = DeviceTier.LOW)
        val processor = DspAudioProcessor().apply {
            params = active
            configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
            flush()
        }
        processor.queueInput(pcm16Stereo(256) { sin(it / 8.0).toFloat() * 0.4f })
        assertFalse(processor.effectiveNeutral)
        assertFalse(processor.passThroughReady)
        // A heavy correction pushes the low tier's plan to SIMPLE, which
        // stands the boost stages down: the raw params still ask for them,
        // but the plan no longer runs any of them.
        val shed = active.copy(
            equalizer = EqualizerSettings(
                headphone = HeadphoneEq(
                    name = "test",
                    source = "test",
                    preampDb = 0f,
                    filters = List(100) { ParametricFilter(FilterType.PEAK, 1_000f, 1f, 1f) },
                ),
            ),
        )
        val plan = planEngines(shed)
        assertEquals(EqLevel.SIMPLE, plan.eqLevel)
        assertTrue(plan.neutral)
        assertFalse(plan.canBoost)
        processor.params = shed
        val first = pcm16Stereo(256) { sin(it / 7.0).toFloat() * 0.4f }
        val copy = ByteBuffer.allocate(first.remaining()).put(first.duplicate()).apply { flip() }
        processor.queueInput(first)
        assertTrue(processor.effectiveNeutral)
        assertFalse(processor.passThroughReady)
        val out = processor.output
        var changed = false
        while (copy.hasRemaining()) {
            if (copy.get() != out.get()) {
                changed = true
                break
            }
        }
        assertTrue("the leaving limiter still shapes the first buffer", changed)
        // Enough buffers for the 30 ms cascade fade, the limiter's 4 ms
        // crossfade and the 20 ms preamp glide to settle; then the chain
        // copies untouched again.
        repeat(40) { i ->
            processor.queueInput(pcm16Stereo(256) { sin((it + i) / 9.0).toFloat() * 0.4f })
            processor.output
        }
        assertTrue(processor.passThroughReady)
        val last = pcm16Stereo(256) { sin(it / 11.0).toFloat() * 0.4f }
        val lastCopy = ByteBuffer.allocate(last.remaining()).put(last.duplicate()).apply { flip() }
        processor.queueInput(last)
        val tail = processor.output
        assertEquals(lastCopy.remaining(), tail.remaining())
        while (lastCopy.hasRemaining()) assertEquals(lastCopy.get(), tail.get())
    }

    @Test
    fun equalizerShedsItsCurveBeforeItsBands() {
        // A correction profile too heavy for the tier sheds to the
        // listener's own bands rather than vanishing whole.
        val params = DspParams(
            equalizer = EqualizerSettings(
                enabled = true,
                bands = List(15) { 2f },
                headphone = HeadphoneEq(
                    name = "test",
                    source = "test",
                    preampDb = 0f,
                    filters = List(100) {
                        ParametricFilter(FilterType.PEAK, 1_000f, 1f, 1f)
                    },
                ),
            ),
            tier = DeviceTier.LOW,
        )
        val plan = planEngines(params)
        assertEquals(EqLevel.SIMPLE, plan.eqLevel)
        assertTrue(plan.withinBudget)
    }

    @Test
    fun planStateIsSurfacedOnTheProcessor() {
        val processor = DspAudioProcessor().apply {
            params = DspParams(
                room = RoomParams(),
                stemRoom = StemRoomParams(),
                stemTier = StemTier.LOW,
                tier = DeviceTier.LOW,
            )
            configure(AudioFormat(48_000, 2, C.ENCODING_PCM_16BIT))
            flush()
        }
        processor.queueInput(pcm16Stereo(4_800) { sin(it / 8.0).toFloat() * 0.5f })
        assertTrue(processor.planWithinBudget)
        assertEquals(600, processor.planBudgetMacPerSample)
        assertTrue(processor.planTotalMacPerSample <= processor.planBudgetMacPerSample)
        assertTrue("degraded ${processor.planDegraded}", "stem room" in processor.planDegraded)
    }

    @Test
    fun watchdogShedStandsTheNewerEnginesDownFirst() {
        val params = DspParams(
            equalizer = EqualizerSettings(enabled = true, bands = List(15) { 2f }),
            spatial = true,
            eightDPeriod = 4f,
            room = RoomParams(),
            crossfeed = CrossfeedParams(mode = CrossfeedMode.CROSSFEED),
            stemRoom = StemRoomParams(),
            studioRack = StudioRackParams(saturation = SaturationParams(enabled = true)),
            mixer = MixerParams(),
            loudnessDb = 6f,
        )
        val plan = planEngines(params, shedLevel = 1)
        assertEquals(CrossfeedMode.OFF, plan.crossfeed.mode)
        assertEquals(null, plan.stemRoom)
        assertEquals(null, plan.rack)
        assertEquals(null, plan.mixer)
        assertEquals(0f, plan.loudnessDb)
        // The older chain still stands at the first shed stage.
        assertTrue(plan.room != null)
        assertTrue(plan.orbit)
        assertTrue(plan.spatialWiden)
        assertEquals(EqLevel.FULL, plan.eqLevel)
    }

    @Test
    fun shedStagesStandTheChainDownInOrder() {
        // Every stage of the watchdog's shed, as a plan: newer
        // engines first, then room, orbit and widening, then the
        // equalizer's curve, then the equalizer itself. Probation
        // re-admits these stages one at a time, in reverse.
        val params = DspParams(
            equalizer = EqualizerSettings(
                enabled = true,
                bands = List(15) { 2f },
                headphone = HeadphoneEq(
                    name = "test",
                    source = "test",
                    preampDb = 0f,
                    filters = listOf(ParametricFilter(FilterType.PEAK, 1_000f, 1f, 1f)),
                ),
            ),
            spatial = true,
            eightDPeriod = 4f,
            room = RoomParams(),
            crossfeed = CrossfeedParams(mode = CrossfeedMode.CROSSFEED),
            stemRoom = StemRoomParams(),
            stemTier = StemTier.HIGH,
            studioRack = StudioRackParams(saturation = SaturationParams(enabled = true)),
            mixer = MixerParams(),
            loudnessDb = 6f,
            tier = DeviceTier.FLAGSHIP,
        )
        val whole = planEngines(params, shedLevel = 0)
        assertTrue(whole.stemRoom != null)
        assertTrue(whole.room != null)
        assertEquals(EqLevel.FULL, whole.eqLevel)

        val first = planEngines(params, shedLevel = 1)
        assertEquals(null, first.stemRoom)
        assertEquals(null, first.rack)
        assertEquals(null, first.mixer)
        assertEquals(CrossfeedMode.OFF, first.crossfeed.mode)
        assertEquals(0f, first.loudnessDb)
        assertTrue(first.room != null)
        assertTrue(first.orbit)
        assertTrue(first.spatialWiden)
        assertEquals(EqLevel.FULL, first.eqLevel)

        val second = planEngines(params, shedLevel = 2)
        assertEquals(null, second.room)
        assertFalse(second.orbit)
        assertFalse(second.spatialWiden)
        assertEquals(EqLevel.FULL, second.eqLevel)

        val third = planEngines(params, shedLevel = 3)
        assertEquals(EqLevel.SIMPLE, third.eqLevel)

        val fourth = planEngines(params, shedLevel = 4)
        assertEquals(EqLevel.OFF, fourth.eqLevel)
        assertTrue(fourth.withinBudget)
        // Each stage counts strictly less work than the one before.
        assertTrue(first.totalMacPerSample < whole.totalMacPerSample)
        assertTrue(second.totalMacPerSample < first.totalMacPerSample)
        assertTrue(third.totalMacPerSample < second.totalMacPerSample)
        assertTrue(fourth.totalMacPerSample < third.totalMacPerSample)
    }

    @Test
    fun loudnessGainIsHeardAndLimited() {
        val quiet = peak(run(DspParams(loudnessDb = -12f)))
        val loud = peak(run(DspParams(loudnessDb = 12f)))
        assertTrue(loud > quiet * 2)
        assertTrue(loud <= 32767)
    }

    @Test
    fun aPoisonedBiquadClearsAloneAndRecovers() {
        val filter = Biquad.peaking(48_000.0, 1_000.0, 1.0, 6.0)
        repeat(100) { filter.process(0.5) }
        assertEquals(0.0, filter.process(Double.NaN), 0.0)
        // The next samples are finite and the section answers again,
        // instead of carrying NaN state for the rest of the song.
        var last = 0.0
        repeat(4_800) { last = filter.process(0.5) }
        assertTrue(last.isFinite())
        assertTrue(kotlin.math.abs(last) > 0.1)
    }

    @Test
    fun stemRoomStandsInsteadOfTheRoom() {
        val out = run(
            DspParams(
                room = RoomParams(),
                stemRoom = StemRoomParams(),
                stemTier = StemTier.LOW,
                tier = DeviceTier.FLAGSHIP,
            ),
            frames = 9_600,
        )
        assertTrue(peak(out) > 0)
    }

    @Test
    fun aSendTurnedAllTheWayDownSilencesWhatItFeeds() {
        val rack = StudioRackParams(delay = DelayParams(enabled = true, mix = 0.5f))
        val plan = planEngines(
            DspParams(studioRack = rack, room = RoomParams(), mixer = MixerParams(dry = 1f, rackSend = 0f, roomSend = 0f), tier = DeviceTier.FLAGSHIP),
        )
        assertEquals(null, plan.rack)
        assertEquals(null, plan.room)
    }

    @Test
    fun aMixerSetBelowFullStaysAsACutWhenThePhoneIsBusy() {
        val plan = planEngines(DspParams(mixer = MixerParams(dry = 0.5f, rackSend = 0f, roomSend = 0f), tier = DeviceTier.FLAGSHIP), shedLevel = 1)
        assertEquals(null, plan.mixer)
        assertEquals(-6f, plan.loudnessDb, 0.1f)
    }

    @Test
    fun loudnessReachesAMonoFileToo() {
        val p = DspAudioProcessor().apply {
            params = DspParams(loudnessDb = -6f)
            configure(AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
            flush()
        }
        val input = ByteBuffer.allocateDirect(9_600 * 2).order(ByteOrder.nativeOrder())
        repeat(9_600) { input.putShort(10_000) }
        input.flip()
        p.queueInput(input)
        assertEquals(10_000 * 0.501, p.output.getShort(9_000 * 2).toDouble(), 100.0)
    }

    @Test
    fun theRoomStaysFiniteAtLowSampleRates() {
        for (rate in listOf(8_000, 11_025, 16_000)) {
            val p = DspAudioProcessor().apply {
                params = DspParams(room = RoomParams(), spacePeriod = 8f, tier = DeviceTier.FLAGSHIP)
                configure(AudioFormat(rate, 2, C.ENCODING_PCM_FLOAT))
                flush()
            }
            val input = ByteBuffer.allocateDirect(rate * 8).order(ByteOrder.nativeOrder())
            repeat(rate) { i -> val s = (0.3 * sin(2 * PI * 440 * i / rate)).toFloat(); input.putFloat(s); input.putFloat(s) }
            input.flip()
            p.queueInput(input)
            val out = p.output
            while (out.hasRemaining()) { val v = out.getFloat(); assertTrue("$rate Hz gave $v", v.isFinite() && abs(v) <= 1.01f) }
        }
    }
}
