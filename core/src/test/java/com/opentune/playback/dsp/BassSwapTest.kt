package com.opentune.playback.dsp

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bass swap's split, and the sink giving it (and the silence meter) every buffer. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class BassSwapTest {
    private val rate = 48_000

    private fun tone(hz: Double, seconds: Double, amp: Double = 0.5) = FloatArray((rate * seconds).toInt()) { (amp * sin(2 * PI * hz * it / rate)).toFloat() }

    /** [x] through [swap], one frame at a time, with [at] setting its levels before each sample. */
    private fun run(swap: BassSwap, x: FloatArray, at: (Int) -> Unit = {}): FloatArray {
        val frame = FloatArray(1)
        return FloatArray(x.size) { i -> at(i); frame[0] = x[i]; swap.process(frame); frame[0] }
    }

    private fun rmsDb(x: FloatArray, from: Int = x.size / 2, to: Int = x.size): Double {
        var s = 0.0
        for (i in from until to) s += x[i].toDouble() * x[i]
        return 10 * log10(s / (to - from) + 1e-20)
    }

    @Test fun wholeIsUntouched() {
        val x = tone(60.0, 0.2)
        val y = run(BassSwap(rate, 1), x)
        assertTrue(x.contentEquals(y))
        assertTrue(BassSwap(rate, 1).idle)
    }

    @Test fun theBassGoesAndTheRestStays() {
        val swap = BassSwap(rate, 1).apply { bass = 0f }
        // A kick drum's 60 Hz all but gone; a voice's 1 kHz as it was.
        assertTrue(rmsDb(tone(60.0, 1.0)) - rmsDb(run(swap, tone(60.0, 1.0))) > 30)
        val voice = tone(1_000.0, 1.0)
        assertEquals(rmsDb(voice), rmsDb(run(BassSwap(rate, 1).apply { bass = 0f }, voice)), 0.3)
        // And the other way round: only the bass.
        val bassOnly = BassSwap(rate, 1).apply { rest = 0f }
        assertTrue(rmsDb(voice) - rmsDb(run(bassOnly, voice)) > 30)
    }

    @Test fun theTwoHalvesAddBackEvenly() {
        // Split but both halves whole (a hair under 1 keeps the split in): every frequency at its level.
        for (hz in listOf(40.0, 100.0, 200.0, 400.0, 2_000.0)) {
            val x = tone(hz, 1.0)
            val y = run(BassSwap(rate, 1).apply { bass = 0.998f; rest = 0.998f }, x)
            assertEquals("at $hz Hz", rmsDb(x), rmsDb(y), 0.1)
        }
    }

    @Test fun noClicksAsItComesInMovesAndGoesOut() {
        // A bass note through the whole of a swap: in, bass down to nothing at once, back, and out.
        val x = tone(80.0, 2.0, amp = 0.8)
        val natural = (1 until x.size).maxOf { abs(x[it] - x[it - 1]) }
        val swap = BassSwap(rate, 1)
        val y = run(swap, x) { i ->
            swap.bass = when {
                i < rate / 4 -> 1f
                i < rate -> 0f
                else -> 1f
            }
        }
        val step = (1 until y.size).maxOf { abs(y[it] - y[it - 1]) }
        // A switch, or a filter brought in cold, would jump by a good part of the tone at once.
        assertTrue("step $step against the tone's own $natural", step <= natural * 1.25f)
        assertTrue("the split went out once whole again", swap.idle)
    }

    // ---- The sink -----------------------------------------------------------------------

    private class Delegate {
        /** What it was handed, as handed, and a copy of what was in each. */
        val handed = mutableListOf<ByteBuffer>()
        val buffers = mutableListOf<ByteBuffer>()
        val sink: AudioSink = Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, m, args ->
            when (m.name) {
                "configure" -> null
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                "handleBuffer" -> {
                    val b = args[0] as ByteBuffer
                    handed += b
                    buffers += ByteBuffer.allocate(b.remaining()).order(ByteOrder.LITTLE_ENDIAN).put(b.duplicate()).also { it.flip() }
                    true
                }
                "isEnded", "hasPendingData", "supportsFormat" -> false
                else -> if (m.returnType == java.lang.Boolean.TYPE) false else if (m.returnType == java.lang.Long.TYPE) 0L else if (m.returnType == Integer.TYPE) 0 else null
            }
        } as AudioSink
    }

    private fun sink(dsp: DspAudioProcessor, d: Delegate) = PrecisionAudioSink(d.sink, dsp, floatWanted = { false }).also {
        it.configure(AudioSink.AudioSinkConfig.Builder(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
            .setPcmEncoding(C.ENCODING_PCM_16BIT).setChannelCount(2).setSampleRate(rate).build()).build())
    }

    private fun stereo(x: FloatArray) = ByteBuffer.allocate(x.size * 4).order(ByteOrder.LITTLE_ENDIAN).apply {
        for (v in x) { val s = (v * 32767).toInt().toShort(); putShort(s); putShort(s) }
        flip()
    }

    @Test fun silenceIsCountedWithNoEffectsOn() {
        // No effects on: the samples go through untouched, and the silence meter still reads them.
        // It sat inside the effects, which untouched buffers skip, so it never counted at all.
        val dsp = DspAudioProcessor().apply { meter = true }
        val d = Delegate()
        val s = sink(dsp, d)
        val quiet = FloatArray(rate / 10) // 100 ms of silence
        val input = stereo(quiet)
        s.handleBuffer(input, 0, 1)
        assertSame("untouched", input, d.handed.single())
        assertEquals(rate / 10L, dsp.silentFrames)
        s.handleBuffer(stereo(tone(440.0, 0.01, 0.3)), 100_000, 1)
        assertEquals(0L, dsp.silentFrames)
        // Hiss at about −60 dBFS is silence; a quiet passage at −40 dBFS isn't.
        s.handleBuffer(stereo(FloatArray(rate / 10) { (if (it % 2 == 0) 0.001f else -0.001f) }), 110_000, 1)
        assertEquals(rate / 10L, dsp.silentFrames)
        s.handleBuffer(stereo(tone(440.0, 0.1, 0.014)), 210_000, 1)
        assertEquals(0L, dsp.silentFrames)
    }

    @Test fun aBassSwapIsAppliedWithNoEffectsOn() {
        // Untouched buffers skipped the effects, and the bass swap with them: with no equalizer on
        // (the default) no mix ever traded the bass over.
        val dsp = DspAudioProcessor()
        val d = Delegate()
        val s = sink(dsp, d)
        dsp.bassGain = 0f
        val kick = tone(60.0, 0.5, 0.5)
        val input = stereo(kick)
        s.handleBuffer(input, 0, 1)
        assertNotSame("through the effects", input, d.handed.single())
        val out = d.buffers.single()
        val left = FloatArray(out.remaining() / 4) { out.getShort(it * 4) / 32768f }
        assertTrue("60 Hz left at ${rmsDb(left)} dB against ${rmsDb(kick)}", rmsDb(kick) - rmsDb(left) > 25)
        // Whole again, it goes back to untouched once the split has eased out.
        dsp.bassGain = 1f
        s.handleBuffer(stereo(tone(60.0, 0.05)), 500_000, 1)
        val again = stereo(tone(60.0, 0.05))
        s.handleBuffer(again, 550_000, 1)
        assertSame(again, d.handed.last())
        assertTrue(dsp.bassIdle)
    }
}
