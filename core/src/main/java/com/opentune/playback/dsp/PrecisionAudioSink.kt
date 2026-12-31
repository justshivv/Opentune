package com.opentune.playback.dsp

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The decoder's PCM, at whatever depth it comes (8, 16, 24 or 32-bit, or
 * float), becomes one block of 32-bit float samples; [dsp] works on that,
 * and the result is made into what the output takes once, at the end: float
 * where the device opens float directly and [floatWanted] says so, else
 * 16-bit with triangular dither and noise shaping ([Dither16]).
 *
 * Without it, Media3 cut a 24-bit file to 16 bits before any effect ran
 * (and a float output skipped the effects altogether), so the equalizer
 * worked on a truncated signal and its result was rounded a second time.
 *
 * With the effects off and the output in the decoder's own format, the
 * samples go through untouched, so a bit-perfect USB route stays bit-exact.
 * Anything that isn't plain linear PCM (a passthrough bitstream) goes
 * straight to [delegate], which must not run [dsp] itself.
 */
@OptIn(UnstableApi::class)
class PrecisionAudioSink(
    private val delegate: AudioSink,
    private val dsp: DspAudioProcessor,
    /** Whether to put out float for a song whose decoder gives this [C] encoding. */
    private val floatWanted: (sourceEncoding: Int) -> Boolean,
    /** The main player's sink only: it alone feeds the on-screen levels. */
    private val meterLevels: Boolean = false,
) : ForwardingAudioSink(delegate) {

    private var precise = false
    private var inputEncoding = C.ENCODING_INVALID
    private var outputEncoding = C.ENCODING_INVALID
    private var channels = 0
    private var sampleRate = 0
    private var dither = Dither16(0)
    private var floats: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    private var out: ByteBuffer = ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    /** Output [delegate] hasn't taken yet, and the time it starts at. */
    private var pending: ByteBuffer? = null
    private var pendingTimeUs = 0L
    // The levels' clock: the decoder's stamps run on a base of their own (some
    // streams start it at a round million seconds). The service notes where
    // the player jumped to, from the player's own thread; the note pairs with
    // the head of the next stretch — the first buffers after a flush — and
    // the base falls out of the pair. The pairing runs on every buffer, heard
    // or not, so it is already true whenever the lights come on.
    private var levelsBaseUs = 0L
    private var awaitingAnchor = true
    private var skippedUs = 0L
    private data class SinkFormatKey(
        val sampleRate: Int,
        val channelCount: Int,
        val encoding: Int,
        val mime: String?,
        val codecs: String?,
    )
    /** The format [dsp] was last set up for; null when it has to be set up again. */
    private var dspFormat: AudioProcessor.AudioFormat? = null
    /** The format last handed to the sink; cleared whenever the output is released. */
    private var configuredSink: SinkFormatKey? = null

    /** Whether this format comes through here: linear PCM in an encoding [decode] reads. */
    private fun readable(format: Format) =
        MimeTypes.AUDIO_RAW == format.sampleMimeType && format.pcmEncoding in READABLE

    /**
     * Any depth of integer PCM is taken as it is, so a 24-bit file reaches the
     * effects at 24 bits. Float is taken only when the output is float: a
     * "yes" makes the platform's decoders put out float for every song, and a
     * 16-bit file would then be dithered on the way out instead of passing
     * through bit for bit.
     */
    override fun getFormatSupport(format: Format): Int =
        if (readable(format) && (format.pcmEncoding != C.ENCODING_PCM_FLOAT || floatWanted(C.ENCODING_PCM_FLOAT))) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
        else super.getFormatSupport(format)

    override fun supportsFormat(format: Format): Boolean = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED

    /**
     * The DSP runs before Media3 builds the new AudioOutput, so on a new format tell the
     * main sink's owner which chain it will need before the first buffer is processed.
     * When the format matches the output already open Media3 reuses it, so the last state
     * getAudioOutput set is kept instead.
     */
    private fun configureMainDsp(key: SinkFormatKey) {
        if (!meterLevels) return
        if (key != configuredSink) {
            com.opentune.playback.nativeout.NativeOutputProvider.onBitPerfectDsp?.invoke(
                com.opentune.playback.nativeout.NativeOutputProvider.mode != com.opentune.data.settings.BitPerfectOutput.OFF,
            )
        }
        configuredSink = key
    }

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val format = audioSinkConfig.format
        // Configured again at each new stream, for its period: whose audio comes next. Audio this
        // sink doesn't read (passed through to a receiver) is measured as no one's.
        if (meterLevels) loudness().streamPeriod(audioSinkConfig.mediaPeriodId.takeIf { readable(format) })
        // Consume any offered stream-info depth for this configure even when this output is
        // not a float carrier, so it cannot leak into a later track from another renderer.
        val streamBits = if (meterLevels) com.opentune.playback.BitPerfectUsb.takeFloatSourceBits() else 32
        // A buffer still being written is never left behind here: handleBuffer doesn't let the
        // decoder's buffer go (so no new format can come) until all of it is written.
        pending = null
        forwarded = null
        precise = readable(format)
        if (!precise) {
            dspFormat = null
            configureMainDsp(SinkFormatKey(format.sampleRate, format.channelCount, format.pcmEncoding, format.sampleMimeType, format.codecs))
            super.configure(audioSinkConfig)
            return
        }
        inputEncoding = format.pcmEncoding
        if (meterLevels) {
            // Read as the output opens, so an exclusive USB DAC is set to a format that holds it whole.
            com.opentune.playback.BitPerfectUsb.sourceEncoding = inputEncoding
            if (inputEncoding == C.ENCODING_PCM_FLOAT) {
                com.opentune.playback.BitPerfectUsb.sourceBits = streamBits
            } else {
                val bits = com.opentune.playback.BitPerfectUsb.bitsOf(inputEncoding)
                if (bits > 0) com.opentune.playback.BitPerfectUsb.sourceBits = bits.coerceIn(16, 32)
            }
        }
        channels = format.channelCount
        sampleRate = format.sampleRate
        val floatFormat = format.buildUpon().setPcmEncoding(C.ENCODING_PCM_FLOAT).build()
        outputEncoding = if (floatWanted(inputEncoding) && delegate.getFormatSupport(floatFormat) == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY) {
            C.ENCODING_PCM_FLOAT
        } else {
            C.ENCODING_PCM_16BIT
        }
        configureMainDsp(SinkFormatKey(sampleRate, channels, outputEncoding, null, null))
        dither = Dither16(channels)
        // Songs that follow each other in one format keep the chain as it runs: built anew at each,
        // it dropped the last few milliseconds of one song and began the next with as much silence.
        val wanted = AudioProcessor.AudioFormat(sampleRate, channels, C.ENCODING_PCM_FLOAT)
        if (wanted == dspFormat) dsp.nextSong() else {
            dsp.configure(wanted)
            dsp.flush()
            dspFormat = wanted
        }
        super.configure(withFormat(audioSinkConfig, format.buildUpon().setPcmEncoding(outputEncoding).build()))
    }

    /** [config] as it was, for [format]. */
    private fun withFormat(config: AudioSink.AudioSinkConfig, format: Format): AudioSink.AudioSinkConfig {
        val b = AudioSink.AudioSinkConfig.Builder(format).setPreferredBufferSizeOverride(config.preferredBufferSizeOverride)
        @Suppress("SENSELESS_COMPARISON")
        if (config.outputChannelMapping != null) b.setOutputChannelMapping(config.outputChannelMapping)
        @Suppress("SENSELESS_COMPARISON")
        if (config.timeline != null) b.setTimeline(config.timeline)
        config.mediaPeriodId?.let(b::setMediaPeriodId)
        return b.build()
    }

    /**
     * The real sink holds a buffer it took only part of until it's handed that same buffer again
     * (it checks, and throws otherwise). So a buffer is finished the way it was started: the
     * decoder's own buffer, passed on untouched, is passed on again untouched; one made here
     * waits in [pending], and the decoder's buffer it came from isn't let go of until it's all
     * written, so nothing (a new format, the next buffer) comes in while the real sink holds it.
     * Whether the effects are needed (a bass swap starting or ending, an equalizer turned on) is
     * only looked at between buffers: a mix's bass swap turned them on halfway through one,
     * the real sink was handed a different buffer, and the player stopped with an error.
     */
    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!precise) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        // What was made last time goes first; new input waits until it has.
        pending?.let { p ->
            if (!super.handleBuffer(p, pendingTimeUs, 1)) return false
            pending = null
        }
        // The decoder's buffer, part written untouched: the rest of it goes the same way.
        if (forwarded != null) {
            if (buffer === forwarded) {
                if (!super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)) return false
                forwarded = null
                return true
            }
            // A different buffer means the real sink was flushed of the last one.
            forwarded = null
        }
        if (!buffer.hasRemaining()) return true
        // Each buffer is read once, as it first comes: handed back while the output is full,
        // it was counted again each time, and a moment's quiet read as three times as long.
        // The levels are tracked here, on the decoder's own samples, before
        // the effects or the untouched pass alike, and stamped with where in
        // the song they'll be heard.
        // Where in the song this buffer starts, or null while the
        // anchor is still being paired; the orbit's picture anchors
        // on it, so it is handed to the DSP with the buffer.
        val songStartUs = if (meterLevels) trackLevels(buffer, presentationTimeUs) else null
        // A stream with no figure of its own is measured as it plays, on these same untouched samples.
        if (meterLevels) com.opentune.playback.StreamLoudness.feed(buffer, inputEncoding, channels, sampleRate, presentationTimeUs)
        // The silence meter reads every buffer, the untouched ones too: it used to sit inside
        // the effects, which an untouched buffer skips, so with no effects on (the default) it
        // never counted, and a mix never heard a song's ending go silent.
        // With the buffer's place in the song and the output's (what's heard now), so the
        // silence is known as it's heard, not only as it's decoded.
        if (dsp.meter) dsp.measure(buffer, inputEncoding, channels, presentationTimeUs, runCatching { super.getCurrentPositionUs(false) }.getOrDefault(C.TIME_UNSET))
        if (untouched()) {
            dsp.passedUntouched()
            if (super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)) return true
            forwarded = buffer
            return false
        }
        dsp.bufferSongUs = songStartUs ?: -1L
        val made = process(buffer)
        pending = made
        pendingTimeUs = presentationTimeUs
        if (!super.handleBuffer(made, presentationTimeUs, 1)) return false
        pending = null
        return true
    }

    /** The decoder's buffer, passed on untouched, that the real sink has taken only part of. */
    private var forwarded: ByteBuffer? = null

    /** The effects are off and the output is the decoder's own format: nothing to do to the samples. */
    private fun untouched(): Boolean =
    // A bass swap under way needs the effects, whatever else is on: skipped with them, no
        // mix traded the bass over unless an equalizer happened to be on.
        inputEncoding == outputEncoding && dsp.passThroughReady && dsp.bassIdle &&
                DspAudioProcessor.masterGain >= 0.999f && !DspAudioProcessor.silenced

    /** [input], all of it, through the effects and into [out], in the output's encoding. */
    private fun process(input: ByteBuffer): ByteBuffer {
        val inFrame = bytesPerSample(inputEncoding) * channels
        val frames = input.remaining() / inFrame
        floats = room(floats, frames * channels * 4)
        decode(input, frames * channels, floats)
        // A trailing partial frame, if a decoder ever left one, is dropped rather than misread.
        input.position(input.limit())
        floats.flip()
        dsp.queueInput(floats)
        val processed = dsp.output.order(ByteOrder.nativeOrder())
        val samples = processed.remaining() / 4
        out = room(out, samples * if (outputEncoding == C.ENCODING_PCM_FLOAT) 4 else 2)
        if (outputEncoding == C.ENCODING_PCM_FLOAT) {
            out.put(processed)
        } else {
            var ch = 0
            while (processed.remaining() >= 4) {
                if (ch == 0) dither.nextFrame()
                out.putShort(dither.encode(processed.getFloat(), ch))
                ch = if (ch + 1 >= channels) 0 else ch + 1
            }
        }
        out.flip()
        return out
    }

    private fun decode(input: ByteBuffer, samples: Int, into: ByteBuffer) {
        val src = input.order(ByteOrder.LITTLE_ENDIAN)
        when (inputEncoding) {
            C.ENCODING_PCM_8BIT -> repeat(samples) { into.putFloat(((src.get().toInt() and 0xFF) - 128) / 128f) }
            C.ENCODING_PCM_16BIT -> repeat(samples) { into.putFloat(src.getShort() / 32768f) }
            C.ENCODING_PCM_24BIT -> repeat(samples) {
                val v = (src.get().toInt() and 0xFF) or ((src.get().toInt() and 0xFF) shl 8) or (src.get().toInt() shl 16)
                into.putFloat(v / 8388608f)
            }
            C.ENCODING_PCM_32BIT -> repeat(samples) { into.putFloat((src.getInt() / 2147483648.0).toFloat()) }
            C.ENCODING_PCM_FLOAT -> repeat(samples) { into.putFloat(src.getFloat()) }
        }
    }

    /**
     * The decoder's samples as levels for the on-screen lights, read
     * without moving [buffer] — and where in the song the buffer
     * starts, in microseconds, on the same anchor. Null while the
     * anchor is still being paired: those buffers have no honest
     * song position yet.
     */
    private fun trackLevels(buffer: ByteBuffer, presentationTimeUs: Long): Long? {
        // A buffer with no time of its own can't be stamped; it isn't measured.
        if (presentationTimeUs == androidx.media3.common.C.TIME_UNSET || presentationTimeUs < 0L) return null
        val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val base = view.position()
        val width = bytesPerSample(inputEncoding)
        if (channels == 0 || width == 0) return null
        val frames = view.remaining() / (channels * width)
        if (awaitingAnchor) {
            val jumpedTo = com.opentune.playback.AudioLevels.takePendingPosition()
            when {
                jumpedTo != null -> {
                    levelsBaseUs = presentationTimeUs - jumpedTo - skippedUs
                    awaitingAnchor = false
                }
                skippedUs > 300_000L -> {
                    // No jump was noted for this stretch: it began at the song's head.
                    levelsBaseUs = presentationTimeUs - skippedUs
                    awaitingAnchor = false
                }
                else -> {
                    // The jump's note is still on its way from the player's
                    // thread; these buffers wait rather than be mis-placed.
                    skippedUs += frames * 1_000_000L / sampleRate
                    return null
                }
            }
        }
        val songUs = presentationTimeUs - levelsBaseUs
        if (!com.opentune.playback.AudioLevels.measuring) return songUs
        com.opentune.playback.AudioLevels.measure(songUs, frames, channels, sampleRate) { i ->
            when (inputEncoding) {
                C.ENCODING_PCM_16BIT -> view.getShort(base + i * 2) / 32768f
                C.ENCODING_PCM_FLOAT -> view.getFloat(base + i * 4)
                C.ENCODING_PCM_32BIT -> (view.getInt(base + i * 4) / 2147483648.0).toFloat()
                C.ENCODING_PCM_24BIT -> (view.getShort(base + i * 3 + 1) / 32768f)
                else -> 0f
            }
        }
        return songUs
    }

    /**
     * The audio from here on is of a new stream (the next song in a gapless run, or one sought
     * to), whose place in its song is its stamp less [outputStreamOffsetUs]. Called in step with
     * the audio: after the last buffer of the one before. The platform decoders' renderer then
     * configures the sink for the new stream's period; FFmpeg's may not (see StreamLoudness.streamOffset).
     */
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        if (meterLevels) loudness().streamOffset(outputStreamOffsetUs)
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    private var metering = false
    /** The stream meter, told once that this sink is a new one: a player closed before it may have left off mid-change. */
    private fun loudness() = com.opentune.playback.StreamLoudness.also {
        if (!metering) { metering = true; it.resetSink() }
    }

    override fun playToEndOfStream() {
        pending?.let { p ->
            if (!super.handleBuffer(p, pendingTimeUs, 1)) return
            pending = null
        }
        super.playToEndOfStream()
    }

    override fun isEnded(): Boolean = pending == null && super.isEnded()

    override fun hasPendingData(): Boolean = pending != null || super.hasPendingData()

    override fun flush() {
        pending = null
        forwarded = null
        awaitingAnchor = true
        skippedUs = 0L
        if (meterLevels) {
            configuredSink = null
            com.opentune.playback.AudioLevels.flush()
            com.opentune.playback.StreamLoudness.flushed()
        }
        if (precise) dsp.flush()
        super.flush()
    }

    override fun reset() {
        pending = null
        forwarded = null
        precise = false
        awaitingAnchor = true
        skippedUs = 0L
        if (meterLevels) {
            configuredSink = null
            com.opentune.playback.AudioLevels.flush()
            com.opentune.playback.StreamLoudness.flushed()
        }
        dsp.reset()
        dspFormat = null
        super.reset()
    }

    private fun room(buffer: ByteBuffer, bytes: Int): ByteBuffer =
        if (buffer.capacity() >= bytes) buffer.apply { clear() } else ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())

    companion object {
        private val READABLE = setOf(C.ENCODING_PCM_8BIT, C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT)

        internal fun bytesPerSample(encoding: Int) = when (encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> 0
        }
    }
}

/**
 * Float samples (−1..1) to 16-bit, dithered and noise-shaped. Triangular
 * dither breaks up the correlation that makes plain truncation sound grainy
 * on quiet tails, and feeding the rounding error back shifts that noise up
 * out of the ear's most sensitive range. A truly silent sample stays silent,
 * and one dither value is shared across a frame's channels, so mono content
 * quantises the same on both.
 */
class Dither16(channels: Int) {
    private val error = FloatArray(channels)
    private var state = -0x61c8864680b583ebL
    private var current = 0f

    /** A new dither value, for the frame about to be encoded. */
    fun nextFrame() {
        var s = state
        s = s xor (s shl 13); s = s xor (s ushr 7); s = s xor (s shl 17)
        state = s
        val u1 = ((s ushr 40).toInt() and 0xFFFF) / 65536f
        val u2 = ((s ushr 8).toInt() and 0xFFFF) / 65536f
        current = (u1 - 0.5f) + (u2 - 0.5f)
    }

    fun encode(sample: Float, channel: Int): Short {
        if (sample == 0f || !sample.isFinite()) { error[channel] = 0f; return 0 }
        val desired = sample * 32767f + error[channel]
        val rounded = Math.round(desired + current)
        val q = rounded.coerceIn(-32768, 32767)
        // The carried error is a rounding remainder, never more than
        // one step: an over-range sample clamps the output, and
        // carrying the clamped-off part forward would pin every
        // following sample at full scale while the integrator
        // unwound. A clamped frame therefore resets the error, and
        // an ordinary one is clamped to one step either way.
        error[channel] = if (q != rounded) 0f else (desired - q).coerceIn(-1f, 1f)
        return q.toShort()
    }
}
