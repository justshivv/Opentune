package com.opentune.playback

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Feeds [SpectralCheck] real audio: decodes up to twenty seconds from the
 * middle of a downloaded file to mono PCM, off the main thread. The middle,
 * because intros and outros are quiet and would read as a false cliff.
 */
object SpectralDecoder {

    suspend fun check(file: File): SpectralCheck.Report? = withContext(Dispatchers.Default) {
        runCatching { decode(file) }.getOrNull()
    }

    private fun decode(file: File): SpectralCheck.Report? {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.path)
        var track = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val candidate = extractor.getTrackFormat(i)
            if (candidate.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                track = i; format = candidate; break
            }
        }
        if (track < 0 || format == null) { extractor.release(); return null }
        extractor.selectTrack(track)
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        if (durationUs > 40_000_000) extractor.seekTo(durationUs / 2, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()
        val info = MediaCodec.BufferInfo()
        val samples = ArrayList<Float>(1 shl 20)
        var sampleRate = 0
        var inputDone = false
        var outputDone = false
        try {
            while (!outputDone && samples.size < 20 * 48_000) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!
                        val read = extractor.readSampleData(buffer, 0)
                        if (read < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, read, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex >= 0 -> {
                        val outFormat = codec.outputFormat
                        sampleRate = outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val channels = outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        val buffer = codec.getOutputBuffer(outIndex)!!
                        buffer.order(ByteOrder.LITTLE_ENDIAN)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val encoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                            outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else android.media.AudioFormat.ENCODING_PCM_16BIT
                        if (encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
                            val floats = buffer.asFloatBuffer()
                            var i = 0
                            while (i + channels <= floats.remaining() && samples.size < 20 * sampleRate) {
                                var sum = 0f
                                for (ch in 0 until channels) sum += floats.get(i + ch)
                                samples += sum / channels
                                i += channels
                            }
                        } else {
                            val shorts = buffer.asShortBuffer()
                            var i = 0
                            while (i + channels <= shorts.remaining() && samples.size < 20 * sampleRate) {
                                var sum = 0f
                                for (ch in 0 until channels) sum += shorts.get(i + ch) / 32768f
                                samples += sum / channels
                                i += channels
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        sampleRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
            extractor.release()
        }
        if (sampleRate <= 0 || samples.isEmpty()) return null
        return SpectralCheck.analyze(samples.toFloatArray(), sampleRate)
    }

    private fun ArrayList<Float>.toFloatArray(): FloatArray {
        val out = FloatArray(size)
        forEachIndexed { index, value -> out[index] = value }
        return out
    }
}
