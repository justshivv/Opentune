package com.opentune.playback.dsp

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import com.opentune.data.settings.BitPerfectOutput
import com.opentune.data.settings.EqualizerSettings
import com.opentune.playback.BitPerfectUsb
import com.opentune.playback.nativeout.NativeOutputProvider
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PrecisionAudioSinkTest {

    /** What the real sink would be handed, and a switch for whether it takes it. */
    private class Delegate(val takesFloat: Boolean) {
        var configured: Format? = null
        val received = mutableListOf<ByteArray>()
        val buffers = mutableListOf<ByteBuffer>()
        var accepting = true

        val sink: AudioSink = Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, m, args ->
            when (m.name) {
                "configure" -> { configured = (args[0] as AudioSink.AudioSinkConfig).format; null }
                "getFormatSupport" -> {
                    val f = args[0] as Format
                    if (f.pcmEncoding == C.ENCODING_PCM_FLOAT && !takesFloat) AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING else AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                }
                "handleBuffer" -> {
                    val b = args[0] as ByteBuffer
                    if (!accepting) false else {
                        buffers += b
                        received += ByteArray(b.remaining()).also { b.get(it) }
                        true
                    }
                }
                "isEnded", "hasPendingData", "supportsFormat" -> false
                else -> if (m.returnType == java.lang.Boolean.TYPE) false else if (m.returnType == java.lang.Long.TYPE) 0L else if (m.returnType == Integer.TYPE) 0 else null
            }
        } as AudioSink
    }

    private fun format(encoding: Int) = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(encoding).setChannelCount(2).setSampleRate(48_000).build()

    private fun config(encoding: Int) = AudioSink.AudioSinkConfig.Builder(format(encoding)).build()

    private fun pcm(bytes: Int, fill: ByteBuffer.() -> Unit) = ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN).apply { fill(); flip() }

    private fun shorts(bytes: ByteArray) = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { s -> ShortArray(s.remaining()).also { s.get(it) } }

    @Test fun aTwentyFourBitFileBecomesDithered16BitNotTruncated() {
        val d = Delegate(takesFloat = false)
        val sink = PrecisionAudioSink(d.sink, DspAudioProcessor(), floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_24BIT))
        assertEquals(C.ENCODING_PCM_16BIT, d.configured!!.pcmEncoding)
        // Half scale on both channels, for a while.
        val input = pcm(6 * 200) { repeat(400) { put(0x00); put(0x00); put(0x40) } }
        assertTrue(sink.handleBuffer(input, 0, 1))
        assertFalse(input.hasRemaining())
        val out = shorts(d.received.single())
        assertEquals(400, out.size)
        assertTrue(out.all { it in 16382..16385 })
    }

    @Test fun nothingToDoMeansTheSamplesGoThroughUntouched() {
        val d = Delegate(takesFloat = false)
        val sink = PrecisionAudioSink(d.sink, DspAudioProcessor(), floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_16BIT))
        val input = pcm(8) { putShort(1); putShort(-2); putShort(12345); putShort(-32768) }
        assertTrue(sink.handleBuffer(input, 0, 1))
        assertSame(input, d.buffers.single())
        assertEquals(listOf<Short>(1, -2, 12345, -32768), shorts(d.received.single()).toList())
    }

    @Test fun aDroppedMixerLeavesTheSignalUntouchedOncePlanned() {
        val d = Delegate(takesFloat = false)
        val dsp = DspAudioProcessor().apply {
            params = DspParams(mixer = MixerParams(dry = 1f, rackSend = 0.5f))
        }
        val sink = PrecisionAudioSink(d.sink, dsp, floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_16BIT))
        // First buffer makes the plan: the mixer has nowhere to send, so it
        // stands down and the chain is neutral.
        assertTrue(sink.handleBuffer(pcm(8) { repeat(4) { putShort(100) } }, 0, 1))
        assertTrue(dsp.passThroughReady)
        val second = pcm(8) { putShort(1); putShort(-2); putShort(12345); putShort(-32768) }
        assertTrue(sink.handleBuffer(second, 2_000, 1))
        assertSame(second, d.buffers.last())
        assertEquals(listOf<Short>(1, -2, 12345, -32768), shorts(d.received.last()).toList())
    }

    @Test fun aNeutralPlanLeavesWhenTheParamsStartAffecting() {
        val d = Delegate(takesFloat = false)
        val dsp = DspAudioProcessor().apply {
            params = DspParams(mixer = MixerParams(dry = 1f, rackSend = 0.5f))
        }
        val sink = PrecisionAudioSink(d.sink, dsp, floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_16BIT))
        assertTrue(sink.handleBuffer(pcm(8) { repeat(4) { putShort(100) } }, 0, 1))
        val untouched = pcm(8) { putShort(1); putShort(-2); putShort(12345); putShort(-32768) }
        assertTrue(sink.handleBuffer(untouched, 2_000, 1))
        assertSame(untouched, d.buffers.last())
        // The plan was neutral for the old params; a new EQ boost must go
        // through the chain, not inherit the old pass-through.
        dsp.params = DspParams(
            equalizer = EqualizerSettings(enabled = true, bands = List(15) { if (it == 0) 6f else 0f }),
        )
        val active = pcm(8) { repeat(4) { putShort(4_000) } }
        assertTrue(sink.handleBuffer(active, 4_000, 1))
        assertFalse(d.buffers.last() === active)
        assertFalse(dsp.effectiveNeutral)
    }

    @Test fun aNeutralPlanWaitsForTheLimiterToLeaveBeforeBypassing() {
        val d = Delegate(takesFloat = false)
        val dsp = DspAudioProcessor().apply { params = DspParams(loudnessDb = 6f) }
        val sink = PrecisionAudioSink(d.sink, dsp, floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_16BIT))
        // Enough frames for the lookahead limiter to be fully engaged.
        assertTrue(sink.handleBuffer(pcm(256 * 4) { repeat(512) { putShort(1_200) } }, 0, 1))
        assertFalse(dsp.effectiveNeutral)
        assertFalse(dsp.passThroughReady)
        // New params whose plan is neutral; the limiter leaves over its 4 ms
        // lookahead, so the chain keeps running until the fade is done.
        dsp.params = DspParams(mixer = MixerParams(dry = 1f, rackSend = 0.5f))
        repeat(4) { k ->
            val b = pcm(64 * 4) { repeat(128) { putShort(1_200) } }
            assertTrue(sink.handleBuffer(b, 10_000L * (k + 1), 1))
            assertFalse("buffer $k bypassed during the limiter's exit", d.buffers.last() === b)
        }
        assertTrue(dsp.effectiveNeutral)
        // The boost glides away rather than dropping at once, so the chain stays a little longer than that.
        var more = 0
        while (!dsp.passThroughReady && more < 100) {
            assertTrue(sink.handleBuffer(pcm(480 * 4) { repeat(960) { putShort(1_200) } }, 100_000L + 10_000L * more++, 1))
        }
        assertTrue("still running after ${more * 10} ms", dsp.passThroughReady)
        val last = pcm(8) { putShort(1); putShort(-2); putShort(12345); putShort(-32768) }
        assertTrue(sink.handleBuffer(last, 1_200_000, 1))
        assertSame(last, d.buffers.last())
    }

    @Test fun decodersAreOnlyAskedForFloatWhenTheOutputIsFloat() {
        val d = Delegate(takesFloat = false)
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING, PrecisionAudioSink(d.sink, DspAudioProcessor(), floatWanted = { false }).getFormatSupport(format(C.ENCODING_PCM_FLOAT)))
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, PrecisionAudioSink(d.sink, DspAudioProcessor(), floatWanted = { false }).getFormatSupport(format(C.ENCODING_PCM_24BIT)))
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, PrecisionAudioSink(d.sink, DspAudioProcessor(), floatWanted = { true }).getFormatSupport(format(C.ENCODING_PCM_FLOAT)))
    }

    @Test fun floatWhereTheOutputTakesIt() {
        val d = Delegate(takesFloat = true)
        val sink = PrecisionAudioSink(d.sink, DspAudioProcessor(), floatWanted = { true })
        sink.configure(config(C.ENCODING_PCM_24BIT))
        assertEquals(C.ENCODING_PCM_FLOAT, d.configured!!.pcmEncoding)
        sink.handleBuffer(pcm(6) { repeat(2) { put(0x00); put(0x00); put(0xC0.toByte()) } }, 0, 1)
        val f = ByteBuffer.wrap(d.received.single()).order(ByteOrder.nativeOrder())
        assertEquals(-0.5f, f.getFloat(), 0f)
    }

    @Test fun reusingTheSameFormatKeepsTheChainTheOutputAlreadyChose() {
        val d = Delegate(takesFloat = false)
        val calls = mutableListOf<Boolean>()
        val oldHook = NativeOutputProvider.onBitPerfectDsp
        val oldMode = NativeOutputProvider.mode
        try {
            NativeOutputProvider.mode = BitPerfectOutput.USB_DIRECT
            NativeOutputProvider.onBitPerfectDsp = { calls += it }
            val sink = PrecisionAudioSink(d.sink, DspAudioProcessor(), floatWanted = { false }, meterLevels = true)
            sink.configure(config(C.ENCODING_PCM_24BIT))
            assertEquals(listOf(true), calls)
            // The output opened on Android's fallback instead.
            calls.clear()
            NativeOutputProvider.onBitPerfectDsp?.invoke(false)
            calls.clear()
            // Next track has the same format, so Media3 reuses the open output: keep false.
            sink.configure(config(C.ENCODING_PCM_24BIT))
            assertTrue(calls.isEmpty())
            // A flush releases the output, so a new format predicts the mode again.
            sink.flush()
            sink.configure(config(C.ENCODING_PCM_24BIT))
            assertEquals(listOf(true), calls)
        } finally {
            NativeOutputProvider.onBitPerfectDsp = oldHook
            NativeOutputProvider.mode = oldMode
        }
    }

    @Test fun mainSinkTracksTheDecodersIntegerDepth() {
        val oldEncoding = BitPerfectUsb.sourceEncoding
        val oldBits = BitPerfectUsb.sourceBits
        try {
            val sink = PrecisionAudioSink(Delegate(takesFloat = false).sink, DspAudioProcessor(), floatWanted = { false }, meterLevels = true)
            sink.configure(config(C.ENCODING_PCM_24BIT))
            assertEquals(24, BitPerfectUsb.sourceBits)
            sink.configure(config(C.ENCODING_PCM_16BIT))
            assertEquals(16, BitPerfectUsb.sourceBits)
            assertEquals(C.ENCODING_PCM_16BIT, BitPerfectUsb.sourceEncoding)
        } finally {
            BitPerfectUsb.sourceEncoding = oldEncoding
            BitPerfectUsb.sourceBits = oldBits
        }
    }

    @Test fun floatCarrierUsesTheOfferedDepthAndDoesNotLeakItToTheNextTrack() {
        val oldEncoding = BitPerfectUsb.sourceEncoding
        val oldBits = BitPerfectUsb.sourceBits
        try {
            BitPerfectUsb.clearFloatSourceBits()
            val sink = PrecisionAudioSink(Delegate(takesFloat = true).sink, DspAudioProcessor(), floatWanted = { true }, meterLevels = true)
            BitPerfectUsb.offerFloatSourceBits(24)
            sink.configure(config(C.ENCODING_PCM_FLOAT))
            assertEquals(24, BitPerfectUsb.sourceBits)
            // A renderer that offers no stream info (FFmpeg for Dolby) must not inherit 24.
            sink.configure(config(C.ENCODING_PCM_FLOAT))
            assertEquals(32, BitPerfectUsb.sourceBits)
            // An integer carrier takes its depth from the encoding and consumes the offer.
            BitPerfectUsb.offerFloatSourceBits(16)
            sink.configure(config(C.ENCODING_PCM_24BIT))
            assertEquals(24, BitPerfectUsb.sourceBits)
            sink.configure(config(C.ENCODING_PCM_FLOAT))
            assertEquals(32, BitPerfectUsb.sourceBits)
        } finally {
            BitPerfectUsb.clearFloatSourceBits()
            BitPerfectUsb.sourceEncoding = oldEncoding
            BitPerfectUsb.sourceBits = oldBits
        }
    }

    @Test fun effectsRunOnTheFloatSignal() {
        val d = Delegate(takesFloat = false)
        val dsp = DspAudioProcessor().apply { params = DspParams(outputGainDb = -6.0206f) }
        val sink = PrecisionAudioSink(d.sink, dsp, floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_16BIT))
        sink.handleBuffer(pcm(400) { repeat(200) { putShort(16384) } }, 0, 1)
        assertTrue(shorts(d.received.single()).all { it in 8190..8194 })
    }

    @Test fun outputTheDeviceIsntReadyForWaitsAndNewInputWaitsBehindIt() {
        val d = Delegate(takesFloat = false)
        val dsp = DspAudioProcessor().apply { params = DspParams(outputGainDb = -6.0206f) }
        val sink = PrecisionAudioSink(d.sink, dsp, floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_16BIT))
        d.accepting = false
        val first = pcm(8) { repeat(4) { putShort(1000) } }
        // Made, but not written: the decoder's buffer isn't let go of until it is.
        assertFalse(sink.handleBuffer(first, 0, 1))
        assertTrue(sink.hasPendingData())
        assertFalse(sink.handleBuffer(first, 0, 1))
        d.accepting = true
        assertTrue(sink.handleBuffer(first, 0, 1))
        val second = pcm(8) { repeat(4) { putShort(2000) } }
        assertTrue(sink.handleBuffer(second, 100, 1))
        assertEquals(2, d.received.size)
        assertTrue(shorts(d.received[0]).all { it in 498..502 })
        assertTrue(shorts(d.received[1]).all { it in 998..1002 })
    }

    /**
     * Like the real sink (DefaultAudioSink): it writes only so much at a time, and while it holds
     * part of a buffer it must be handed that same buffer again, or it throws.
     */
    private class Strict(val room: () -> Int) {
        var held: ByteBuffer? = null
        val written = java.io.ByteArrayOutputStream()
        val handed = mutableListOf<ByteBuffer>()

        val sink: AudioSink = Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, m, args ->
            when (m.name) {
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                "handleBuffer" -> {
                    val b = args[0] as ByteBuffer
                    require(held == null || b === held) { "handed a different buffer while one is held" }
                    handed += b
                    val n = minOf(room(), b.remaining())
                    written.write(ByteArray(n).also { b.get(it) })
                    if (b.hasRemaining()) { held = b; false } else { held = null; true }
                }
                "flush", "reset" -> { held = null; null }
                "isEnded", "hasPendingData", "supportsFormat" -> false
                else -> if (m.returnType == java.lang.Boolean.TYPE) false else if (m.returnType == java.lang.Long.TYPE) 0L else if (m.returnType == Integer.TYPE) 0 else null
            }
        } as AudioSink
    }

    /** Hands [buffer] over again and again, as the renderer does, until it's taken; how many tries it took. */
    private fun feed(sink: PrecisionAudioSink, buffer: ByteBuffer, timeUs: Long, between: () -> Unit = {}): Int {
        var tries = 1
        while (!sink.handleBuffer(buffer, timeUs, 1)) { tries++; between(); check(tries < 10_000) }
        return tries
    }

    private fun floats(bytes: Int) = pcm(bytes) { while (hasRemaining()) putFloat(0.25f) }

    @Test fun aBassSwapStartingHalfWayThroughABufferWaitsForTheNextOne() {
        // Float in, float out, nothing on: the decoder's buffers go through untouched.
        val strict = Strict { 64 }
        val dsp = DspAudioProcessor()
        val sink = PrecisionAudioSink(strict.sink, dsp, floatWanted = { true })
        sink.configure(config(C.ENCODING_PCM_FLOAT))
        val first = floats(1_024)
        // Part of it written, then a mix's bass swap turns the effects on: the rest still goes as it began.
        assertFalse(sink.handleBuffer(first, 0, 1))
        dsp.bassGain = 0.5f
        feed(sink, first, 0)
        assertTrue(strict.handed.all { it === first })
        // The next buffer goes through the effects, and is written whole before another comes.
        val second = floats(1_024)
        assertTrue(feed(sink, second, 5_333) > 1)
        assertTrue(strict.handed.last() !== second)
        assertEquals(2_048, strict.written.size())
    }

    @Test fun aBassSwapEndingHalfWayThroughABufferFinishesWhatWasMadeFirst() {
        val strict = Strict { 64 }
        val dsp = DspAudioProcessor().apply { bassGain = 0.5f }
        val sink = PrecisionAudioSink(strict.sink, dsp, floatWanted = { true })
        sink.configure(config(C.ENCODING_PCM_FLOAT))
        val first = floats(1_024)
        assertFalse(sink.handleBuffer(first, 0, 1))
        // The swap is over before what was made of it is written.
        dsp.bassGain = 1f
        feed(sink, first, 0)
        val made = strict.handed.first()
        assertTrue(made !== first)
        assertTrue(strict.handed.all { it === made })
        // Untouched again once the swap has glided away and a new buffer comes.
        repeat(40) { feed(sink, floats(1_024), 0) }
        val last = floats(1_024)
        feed(sink, last, 0)
        assertSame(last, strict.handed.last())
    }

    @Test fun effectsSwitchedOnAndOffAtRandomNeverHandTheSinkAnotherBuffer() {
        val rnd = java.util.Random(7)
        val strict = Strict { 16 * (1 + rnd.nextInt(40)) }
        val dsp = DspAudioProcessor()
        val sink = PrecisionAudioSink(strict.sink, dsp, floatWanted = { true })
        sink.configure(config(C.ENCODING_PCM_FLOAT))
        var bytes = 0
        repeat(300) { k ->
            val b = floats(8 * (16 + rnd.nextInt(200)))
            bytes += b.remaining()
            feed(sink, b, k * 1_000L) { if (rnd.nextInt(3) == 0) dsp.bassGain = if (rnd.nextBoolean()) 1f else 0.3f }
        }
        assertEquals(bytes, strict.written.size())
    }

    @Test fun aBufferHandedBackWhileTheOutputIsFullIsMeteredOnce() {
        val strict = Strict { 64 }
        val dsp = DspAudioProcessor().apply { meter = true }
        val sink = PrecisionAudioSink(strict.sink, dsp, floatWanted = { true })
        sink.configure(config(C.ENCODING_PCM_FLOAT))
        // 100 ms of silence at 48 kHz, stereo, in one buffer, written 8 frames at a time.
        val silence = pcm(4_800 * 2 * 4) { while (hasRemaining()) putFloat(0f) }
        assertTrue(feed(sink, silence, 0) > 100)
        assertEquals(4_800L, dsp.silentFrames)
    }

    @Test fun ditherErrorNeverWindsUpPastFullScale() {
        // An over-range sample clamps the output; the clamped-off
        // part must not be carried as noise-shaping error, or every
        // following sample stays pinned at full scale while the
        // integrator unwinds.
        val dither = Dither16(1)
        dither.nextFrame()
        assertEquals(32767, dither.encode(2f, 0).toInt())
        dither.nextFrame()
        val quiet = dither.encode(0.25f, 0).toInt()
        assertTrue("quiet $quiet", quiet in 7_000..9_500)
        // The same on the negative rail, and non-finite is silence
        // that leaves no error behind.
        dither.nextFrame()
        assertEquals(-32768, dither.encode(-2f, 0).toInt())
        dither.nextFrame()
        val quietNegative = dither.encode(-0.25f, 0).toInt()
        assertTrue("quiet $quietNegative", quietNegative in -9_500..-7_000)
        dither.nextFrame()
        assertEquals(0, dither.encode(Float.NaN, 0).toInt())
        dither.nextFrame()
        val afterNan = dither.encode(0.25f, 0).toInt()
        assertTrue("after NaN $afterNan", afterNan in 7_000..9_500)
    }

    @Test fun silenceCountsAsHeardOnlyOnceTheOutputReachesIt() {
        val dsp = DspAudioProcessor().apply { meter = true }
        dsp.configure(androidx.media3.common.audio.AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        fun buffer(v: Float) = pcm(480 * 2 * 4) { while (hasRemaining()) putFloat(v) }
        // Music decoded to 10 s, heard to 9.6 s; then 10 ms buffers of silence, decoded ahead of the output.
        dsp.measure(buffer(0.3f), C.ENCODING_PCM_FLOAT, 2, 9_990_000, 9_590_000)
        assertEquals(0L, dsp.heardSilentMs)
        for (k in 0 until 50) dsp.measure(buffer(0f), C.ENCODING_PCM_FLOAT, 2, 10_000_000L + k * 10_000, 9_600_000L + k * 10_000)
        // Half a second decoded; only a tenth of it heard yet.
        assertEquals(24_000L, dsp.silentFrames)
        assertEquals(90L, dsp.heardSilentMs)
        // Sound again: nothing silent, heard or not.
        dsp.measure(buffer(0.3f), C.ENCODING_PCM_FLOAT, 2, 10_500_000, 10_100_000)
        assertEquals(0L, dsp.heardSilentMs)
    }

    @Test fun aSongFollowingInTheSameFormatJoinsWithoutAHole() {
        val d = Delegate(takesFloat = false)
        // A boost keeps the limiter's lookahead in the chain.
        val dsp = DspAudioProcessor().apply { params = DspParams(loudnessDb = 3f) }
        val sink = PrecisionAudioSink(d.sink, dsp, floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_16BIT))
        assertTrue(sink.handleBuffer(pcm(4_800 * 4) { repeat(9_600) { putShort(8_000) } }, 0, 1))
        sink.configure(config(C.ENCODING_PCM_16BIT))
        assertTrue(sink.handleBuffer(pcm(4_800 * 4) { repeat(9_600) { putShort(8_000) } }, 100_000, 1))
        val next = shorts(d.received.last())
        assertTrue("the next song began at ${next.take(400).min()}", next.take(400).all { it > 11_000 })
    }

    @Test fun anEffectTurnedOnMidSongComesInWithoutSilence() {
        val d = Delegate(takesFloat = false)
        val dsp = DspAudioProcessor()
        val sink = PrecisionAudioSink(d.sink, dsp, floatWanted = { false })
        sink.configure(config(C.ENCODING_PCM_16BIT))
        assertTrue(sink.handleBuffer(pcm(4_800 * 4) { repeat(9_600) { putShort(8_000) } }, 0, 1))
        dsp.params = DspParams(loudnessDb = 3f)
        assertTrue(sink.handleBuffer(pcm(4_800 * 4) { repeat(9_600) { putShort(8_000) } }, 100_000, 1))
        val out = shorts(d.received.last())
        assertTrue("dropped to ${out.min()}", out.all { it > 7_900 })
        // From where it was, not a jump to the new level.
        assertTrue("began at ${out.first()}", out.first() < 8_200)
        assertTrue(sink.handleBuffer(pcm(4_800 * 4) { repeat(9_600) { putShort(8_000) } }, 200_000, 1))
        val after = shorts(d.received.last())
        assertTrue("ended at ${after.last()}", after.last() > 11_000)
    }

    @Test fun aGlideArrivesAtEverySampleRate() {
        for (rate in listOf(8_000, 44_100, 48_000, 96_000, 192_000, 384_000)) for ((from, to) in listOf(2f to 1f, 1f to 2f, 0.5f to 1f, 1f to 0.3f)) {
            val glide = GainGlide(from, rate).apply { aim(to) }
            repeat(rate) { glide.next() }
            assertTrue("$from to $to at $rate stands at ${glide.value}", glide.settled)
            val loudness = LoudnessGain(rate)
            val frame = FloatArray(2)
            fun db(gain: Float) = 20 * kotlin.math.log10(gain)
            loudness.setTarget(0f, db(from)); loudness.snap()
            loudness.setTarget(0f, db(to))
            repeat(rate) { loudness.processFrame(frame, 2) }
            assertTrue("loudness $from to $to at $rate", loudness.settled)
        }
    }
}
