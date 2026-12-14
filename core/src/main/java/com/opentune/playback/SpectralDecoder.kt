package com.opentune.playback

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.nio.ByteOrder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Feeds the analyzers real audio: decodes a stretch from the middle of a
 * downloaded file to PCM, off the main thread. The middle, because intros
 * and outros are quiet and would read as a false cliff or a false hush.
 */
object SpectralDecoder {

    private class Pcm(val samples: FloatArray, val channels: Int, val sampleRate: Int)

    suspend fun check(file: File): SpectralCheck.Report? = withContext(Dispatchers.Default) {
        runCatching {
            decodePcm(file, stereo = false, seconds = 20)?.let {
                SpectralCheck.analyze(it.samples, it.sampleRate)
            }
        }.getOrNull()
    }

    /**
     * The track's own loudness gain, measured on the downloaded file: the
     * figure YouTube's number cannot give for an external master. Sixty
     * seconds from the middle, stereo as recorded.
     */
    suspend fun loudness(file: File): LoudnessCheck.Report? = withContext(Dispatchers.Default) {
        runCatching {
            decodePcm(file, stereo = true, seconds = 60)?.let {
                LoudnessCheck.analyze(it.samples, it.channels, it.sampleRate)
            }
        }.getOrNull()
    }

    /**
     * Two files of one song, decoded from their middles and measured
     * against each other, with each side's spectral top for the verdict.
     */
    suspend fun compare(a: File, b: File): Pair<AudioCompare.Report, String>? =
        withContext(Dispatchers.Default) {
            runCatching {
                val pcmA = decodePcm(a, stereo = false, seconds = 30) ?: return@runCatching null
                val pcmB = decodePcm(b, stereo = false, seconds = 30) ?: return@runCatching null
                val samplesB = if (pcmB.sampleRate == pcmA.sampleRate) pcmB.samples
                else resample(pcmB.samples, pcmB.sampleRate, pcmA.sampleRate)
                val report = AudioCompare.compare(pcmA.samples, samplesB, pcmA.sampleRate * 2)
                    ?: return@runCatching null
                val cutoffA = SpectralCheck.analyze(pcmA.samples, pcmA.sampleRate).cutoffHz
                val cutoffB = SpectralCheck.analyze(pcmB.samples, pcmB.sampleRate).cutoffHz
                report to CompareVerdict.describe(report, cutoffA, cutoffB)
            }.getOrNull()
        }

    private fun resample(samples: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        val out = FloatArray((samples.size.toLong() * toRate / fromRate).toInt())
        for (i in out.indices) {
            val at = i.toDouble() * fromRate / toRate
            val index = at.toInt().coerceAtMost(samples.size - 2)
            val fraction = (at - index).toFloat()
            out[i] = samples[index] * (1 - fraction) + samples[index + 1] * fraction
        }
        return out
    }

    private fun decodePcm(file: File, stereo: Boolean, seconds: Int): Pcm? {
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
        var outChannels = 1
        var inputDone = false
        var outputDone = false
        fun cap() = seconds * sampleRate * outChannels
        try {
            while (!outputDone && (sampleRate == 0 || samples.size < cap())) {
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
                        outChannels = if (stereo) channels else 1
                        val buffer = codec.getOutputBuffer(outIndex)!!
                        buffer.order(ByteOrder.LITTLE_ENDIAN)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        val encoding = if (outFormat.containsKey(MediaFormat.KEY_PCM_ENCODING))
                            outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) else android.media.AudioFormat.ENCODING_PCM_16BIT
                        val read: (Int) -> Float = if (encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
                            val floats = buffer.asFloatBuffer()
                            ({ index -> floats.get(index) })
                        } else {
                            val shorts = buffer.asShortBuffer()
                            ({ index -> shorts.get(index) / 32768f })
                        }
                        val total = info.size / if (encoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                        var i = 0
                        while (i + channels <= total && samples.size < cap()) {
                            if (stereo) {
                                for (ch in 0 until channels) samples += read(i + ch)
                            } else {
                                var sum = 0f
                                for (ch in 0 until channels) sum += read(i + ch)
                                samples += sum / channels
                            }
                            i += channels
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
        val out = FloatArray(samples.size)
        samples.forEachIndexed { index, value -> out[index] = value }
        return Pcm(out, outChannels, sampleRate)
    }
}
