package com.opentune.playback.mix

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.opentune.data.DebugLog as Log
import java.nio.ByteOrder
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

/**
 * Reads the end of a song and the start of the next, decodes them, and
 * works out [Ending] and [Opening] for a transition. The audio comes from the
 * song cache when it's there, else from the network when [reader] offers a
 * source for it: the playing song's end (which the player fetches soon anyway)
 * and the next song's first seconds. Readings that worked are kept for the
 * last few songs; one that didn't is tried again when asked again.
 */
@OptIn(UnstableApi::class)
internal class MixAnalyzer(
    /** How hard to work: how many songs are read at once, and how much of each. */
    private val performance: () -> com.opentune.data.settings.AutomixPerformance = { com.opentune.data.settings.AutomixPerformance.BALANCED },
    /** What each stretch read says about how the song sounds (see [traitsOf]), for the queue's choices. */
    private val heard: (uri: Uri, traits: com.opentune.data.reco.SongTraits) -> Unit = { _, _ -> },
    /**
     * Sources to try for a song's audio, in order: the cache first, then (with network) the
     * network, into the same cache: what's read is what the player is about to fetch anyway.
     */
    private val reader: (uri: Uri, network: Boolean) -> List<DataSource.Factory>,
) {
    private val workers = HashMap<Int, kotlinx.coroutines.CoroutineDispatcher>()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun worker(): kotlinx.coroutines.CoroutineDispatcher = synchronized(workers) {
        val n = performance().threads
        workers.getOrPut(n) { Dispatchers.Default.limitedParallelism(n) }
    }

    private val reads get() = performance() == com.opentune.data.settings.AutomixPerformance.PERFORMANCE

    // Only readings that worked are kept. A reading that failed (the end not in the cache yet,
    // a network blip) used to be kept as "nothing to read" for good, so that transition was
    // planned blind, and blended into the song's silent ending or the next one's silent start.
    private val endings = object : LinkedHashMap<String, Ending>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Ending>?) = size > KEEP
    }
    private val openings = object : LinkedHashMap<String, Opening>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Opening>?) = size > KEEP
    }

    /**
     * The end of [uri]. From the song cache; with [network] also from the network, for the part
     * of the song not fetched yet (the player fetches only so far ahead, a FLAC under Data saver
     * only a minute or two). A reading that broke off before the end is no reading: its last sound
     * would be taken for the song's end, half a minute early. Null for now, to be asked again.
     */
    suspend fun ending(uri: Uri, durationMs: Long, network: Boolean = true): Ending? {
        val key = "$uri@$durationMs"
        synchronized(endings) { endings[key]?.let { return it } }
        val from = max(0L, durationMs - if (reads) LONG_ENDING_SPAN_MS else ENDING_SPAN_MS)
        val since = SystemClock.elapsedRealtime()
        val d = features(uri, from, durationMs, network) { readingCovers(ending = true, from, durationMs, it.lastMs, it.readFailed) }.first
        val result = d?.let { analyzeEnding(it.features, durationMs, it.chroma) }
        // Its body only: the outro's fade would read as a quieter song than it is.
        d?.let { r -> result?.let { e -> report(uri, r, untilMs = e.outroMs, key = e.key) } }
        val took = "in ${SystemClock.elapsedRealtime() - since} ms${if (network) "" else ", cache only"}"
        Log.d(TAG, "Ending of $uri: $result${d?.let { " (read ${it.features.startMs}..${it.lastMs} ms${if (it.readFailed) ", broke off" else ""} $took)" } ?: " (not read $took: tried again later)"}")
        if (result != null) synchronized(endings) { endings[key] = result }
        return result
    }

    /**
     * The start of [uri]: its first half minute, from the cache and then the network (into the
     * cache, for the player to play from). Only when that fails, as much of it as is there: under
     * Data saver only the first 10 s of the next song is fetched ahead, and that is read rather
     * than nothing.
     */
    suspend fun opening(uri: Uri): Opening? {
        val key = uri.toString()
        synchronized(openings) { openings[key]?.let { return it } }
        val span = if (reads) LONG_OPENING_SPAN_MS else OPENING_SPAN_MS
        val since = SystemClock.elapsedRealtime()
        val (whole, partial) = features(uri, 0L, span, network = true) { !it.readFailed || it.lastMs >= span - 2_000 }
        val d = whole ?: partial?.takeIf { readingCovers(ending = false, 0L, span, it.lastMs, it.readFailed) }
        val result = d?.let { analyzeOpening(it.features, it.chroma) }
        d?.let { r -> result?.let { o -> report(uri, r, fromMs = o.bodyAtMs ?: o.startMs, key = o.key) } }
        val took = "in ${SystemClock.elapsedRealtime() - since} ms"
        Log.d(TAG, "Opening of $uri: $result${d?.let { " (read to ${it.lastMs} ms${if (it.readFailed) ", broke off" else ""} $took)" } ?: " (not read $took: tried again later)"}")
        if (result != null) synchronized(openings) { openings[key] = result }
        return result
    }

    /**
     * Whether [uri] is silent from [fromMs] to its end at [durationMs], read from the file
     * itself: true when nothing in the rest rises above a whisper, false when there's sound
     * still to come (a pause, then a last chord), null when it couldn't be read.
     */
    suspend fun restIsSilent(uri: Uri, fromMs: Long, durationMs: Long): Boolean? {
        if (durationMs - fromMs < 300) return true
        val d = features(uri, fromMs, durationMs, network = true) { readingCovers(ending = true, fromMs, durationMs, it.lastMs, it.readFailed) }.first
            ?: return null
        val loudest = d.features.powerDb.maxOrNull() ?: return null
        return loudest < SILENT_BELOW_DBFS
    }

    /**
     * How [uri] sounds (see [traitsOf]), from half a minute of its middle, read from the song
     * cache only: for a song that has been played, so nothing is fetched for it. Null when that
     * part isn't in the cache.
     */
    suspend fun traits(uri: Uri, durationMs: Long): com.opentune.data.reco.SongTraits? {
        if (durationMs < 20_000) return null
        val from = durationMs * 3 / 10
        val to = minOf(durationMs, from + TRAITS_SPAN_MS)
        val d = features(uri, from, to, network = false) { !it.readFailed && it.lastMs >= to - 2_000 }.first ?: return null
        return traitsOf(d.features, estimateKey(d.chroma))
    }

    private fun report(uri: Uri, d: Decoded, fromMs: Long? = null, untilMs: Long? = null, key: Key?) {
        val f = d.features
        val a = fromMs?.let(f::indexOf) ?: 0
        val b = untilMs?.let(f::indexOf) ?: f.size
        if (b - a < 2) return
        val part = Features(f.timeOf(a.toDouble()), f.hopMs, f.powerDb.copyOfRange(a, b), f.onset.copyOfRange(a, b),
            f.bass.copyOfRange(a, b), f.midDb?.copyOfRange(a, b))
        traitsOf(part, key)?.let { runCatching { heard(uri, it) } }
    }

    /** A stretch of a song read: its loudness and onsets, how much of each note it holds (for its key), and how far it got. */
    private class Decoded(val features: Features, val chroma: FloatArray?, val readFailed: Boolean = false, val lastMs: Long = features.endMs)

    /**
     * The first reading from [reader]'s sources that is [good] enough; a source whose reading broke
     * off is passed over for the next (the network after the cache). Second, the longest reading
     * that wasn't good enough, when none was.
     */
    private suspend fun features(uri: Uri, fromMs: Long, toMs: Long, network: Boolean, good: (Decoded) -> Boolean): Pair<Decoded?, Decoded?> = withContext(worker()) {
        var partial: Decoded? = null
        for (factory in reader(uri, network)) {
            val f = runCatching { decode(factory, uri, fromMs, toMs) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull() ?: continue
            if (good(f)) return@withContext f to null
            if (partial == null || f.lastMs > partial.lastMs) partial = f
        }
        null to partial
    }

    /** Decodes [fromMs]..[toMs] of [uri] to one loudness and bass loudness per ~10 ms. */
    private suspend fun decode(factory: DataSource.Factory, uri: Uri, fromMs: Long, toMs: Long): Decoded? {
        val media = DataSourceMedia(factory, uri)
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(media)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return null
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            extractor.selectTrack(track)
            if (fromMs > 0) extractor.seekTo(fromMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            var rate = format.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: 44_100
            var channels = format.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: 2
            var isFloat = false
            val fromUs = fromMs * 1000
            val toUs = toMs * 1000
            // Made at the first sample, once the decoder has said its rate.
            var meter: FeatureMeter? = null
            var firstUs = -1L
            var lastUs = -1L
            var gaveUp = false
            var inputDone = false
            val info = MediaCodec.BufferInfo()
            val started = SystemClock.elapsedRealtime()
            while (true) {
                coroutineContext.ensureActive()
                if (SystemClock.elapsedRealtime() - started > DECODE_LIMIT_MS) {
                    Log.w(TAG, "Gave up decoding $uri after ${DECODE_LIMIT_MS} ms")
                    gaveUp = true
                    break
                }
                if (!inputDone) {
                    val i = decoder.dequeueInputBuffer(WAIT_US)
                    if (i >= 0) {
                        val buf = decoder.getInputBuffer(i)!!
                        val n = extractor.readSampleData(buf, 0)
                        val t = extractor.sampleTime
                        if (n < 0 || t > toUs) {
                            decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            decoder.queueInputBuffer(i, 0, n, t, 0)
                            extractor.advance()
                        }
                    }
                }
                val o = decoder.dequeueOutputBuffer(info, WAIT_US)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val out = decoder.outputFormat
                    rate = out.getIntegerOrNull(MediaFormat.KEY_SAMPLE_RATE) ?: rate
                    channels = out.getIntegerOrNull(MediaFormat.KEY_CHANNEL_COUNT) ?: channels
                    isFloat = out.getIntegerOrNull(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    continue
                }
                if (o < 0) continue
                val buf = decoder.getOutputBuffer(o)
                if (buf != null && info.size > 0 && channels > 0) {
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val data = buf.slice().order(ByteOrder.nativeOrder())
                    val width = if (isFloat) 4 else 2
                    val frames = info.size / (width * channels)
                    for (k in 0 until frames) {
                        val t = info.presentationTimeUs + k * 1_000_000L / rate
                        if (t < fromUs) continue
                        if (t > toUs) break
                        if (firstUs < 0) firstUs = t
                        lastUs = t
                        var x = 0f
                        for (c in 0 until channels) {
                            val at = (k * channels + c) * width
                            x += if (isFloat) data.getFloat(at) else data.getShort(at) / 32768f
                        }
                        x /= channels
                        val m = meter ?: FeatureMeter(rate, t / 1000).also { meter = it }
                        m.add(x)
                    }
                }
                decoder.releaseOutputBuffer(o, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                if (info.presentationTimeUs > toUs) break
            }
            // A short stretch (the silent end of a song) has few hops; the reading of a whole span needs more.
            val m = meter
            if (m == null || m.size < minOf(MIN_HOPS.toLong(), (toMs - fromMs) / 20).toInt().coerceAtLeast(10) || firstUs < 0) return null
            return Decoded(m.features(), m.chroma(), readFailed = media.failed || gaveUp, lastMs = lastUs / 1000)
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
            runCatching { media.close() }
        }
    }

    private fun MediaFormat.getIntegerOrNull(key: String): Int? = if (containsKey(key)) getInteger(key) else null

    /** A Media3 [DataSource] as the platform's [MediaDataSource], reading on from where it left off. */
    private class DataSourceMedia(private val factory: DataSource.Factory, private val uri: Uri) : MediaDataSource() {
        private var source: DataSource? = null
        private var at = -1L
        private var length = -2L
        private var read = 0L
        /** A read failed (a cache miss with no network to fall back on, a dropped connection): what was decoded stops short. */
        @Volatile var failed = false
            private set

        @Synchronized
        override fun getSize(): Long {
            if (length == -2L) {
                val s = factory.createDataSource()
                length = try {
                    val n = s.open(DataSpec(uri))
                    if (n == C.LENGTH_UNSET.toLong()) -1L else n
                } finally {
                    runCatching { s.close() }
                }
            }
            return length
        }

        @Synchronized
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int =
            try {
                readOn(position, buffer, offset, size)
            } catch (e: java.io.IOException) {
                failed = true
                throw e
            } catch (e: RuntimeException) {
                failed = true
                throw e
            }

        private fun readOn(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (length >= 0 && position >= length) return -1
            if (read > MAX_BYTES) throw java.io.IOException("Read too much for an analysis")
            if (source == null || position != at) {
                runCatching { source?.close() }
                val s = factory.createDataSource()
                s.open(DataSpec.Builder().setUri(uri).setPosition(position).build())
                source = s
                at = position
            }
            val n = source!!.read(buffer, offset, size)
            if (n == C.RESULT_END_OF_INPUT) return -1
            at += n
            read += n
            return n
        }

        @Synchronized
        override fun close() {
            runCatching { source?.close() }
            source = null
        }
    }

    private companion object {
        const val TAG = "Automix"
        /** Below this, a stretch counts as silent (about the hiss of a quiet recording). */
        const val SILENT_BELOW_DBFS = -50f
        const val KEEP = 12
        const val WAIT_US = 5_000L
        const val MIN_HOPS = 300
        /** The last stretch of a song looked at: room for a long fade-out and the beat before it. */
        const val ENDING_SPAN_MS = 45_000L
        const val OPENING_SPAN_MS = 30_000L
        /** How much of a song's middle is read for how it sounds. */
        const val TRAITS_SPAN_MS = 30_000L
        /** On Performance, more of each: a longer fade or intro and more bars to find the beat in. */
        const val LONG_ENDING_SPAN_MS = 60_000L
        const val LONG_OPENING_SPAN_MS = 40_000L
        /** A reading that takes longer than this is given up (a slow network, a busy phone). */
        const val DECODE_LIMIT_MS = 25_000L
        const val MAX_BYTES = 40L * 1024 * 1024
    }
}
