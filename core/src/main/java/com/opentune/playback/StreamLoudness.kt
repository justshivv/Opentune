package com.opentune.playback

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Add-on and JioSaavn streams measured as they play (see [LoudnessMeter]): no file to measure
 * ahead and no figure from YouTube, so the main player's own decoded audio is metered while
 * the song plays, before any effect touches it, and the figure is kept for the next time that
 * same stream plays. The first play goes unlevelled; later ones don't.
 *
 * A figure is kept only from enough of the song: with [COMPLETE] of it heard and nothing
 * skipped over, loudness and true peak; with [PARTIAL], loudness alone (peaks in the part not
 * heard may be higher, so a lift keeps the cautious cap); with less, nothing.
 *
 * The metering itself runs on a thread of its own, not the playback thread, which only copies
 * the samples over.
 */
object StreamLoudness {

    /** [method] defaults to 0, not [METHOD]: a default isn't saved, and read back would pass for any later method. */
    @Serializable
    data class Measured(val lufs: Double, val truePeakDb: Double? = null, val seconds: Double, val method: Int = 0)

    /** One play of one stream being metered: [key] its identity, [durationMs] the song's length when known. */
    private class Session(val key: String, @Volatile var durationMs: Long) {
        /** When it began ([System.nanoTime]), to tell a flush at its start from a seek within it. */
        val startedNs = System.nanoTime()
        // Only the metering thread touches these.
        var meter: LoudnessMeter? = null
        var format: Pair<Int, Int>? = null
        /** The furthest point in the song metered, so audio heard again after a seek back isn't counted twice. */
        var furthestUs = Long.MIN_VALUE
        /** Audio of another shape came in: what was heard before it stands, and nothing more is added. */
        var frozen = false
        /** A stretch was skipped over (a seek forward): the peak heard isn't the whole song's. */
        var gapped = false
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), Measured.serializer())
    private val kept = ConcurrentHashMap<String, Measured>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Meters, finishes and saves in order, off the playback thread. */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "StreamLoudness").apply { isDaemon = true } }
    @Volatile private var file: File? = null
    private var pending: Job? = null
    @Volatile private var session: Session? = null

    fun init(context: Context) {
        val f = File(context.filesDir, "stream_loudness.json")
        file = f
        worker.execute { runCatching { kept.putAll(json.decodeFromString(serializer, f.readText())) } }
    }

    /**
     * The stable identity of a stream, for its figure to be found again: an add-on's rendition
     * key (the same add-on, track and tier always give the same one), or JioSaavn's matched track
     * for the song, by its address's path (a different match is a different recording). Null for
     * a stream with no lasting identity. Never holds a URL: the path goes in as a hash.
     */
    fun identity(videoId: String, provider: String?, addonId: String?, trackId: String?, renditionKey: String, url: String): String? = when {
        !addonId.isNullOrEmpty() && !trackId.isNullOrEmpty() -> "addon:$renditionKey"
        provider == com.opentune.data.lossless.JioSaavnStreamSource.provider ->
            runCatching { java.net.URI(url) }.getOrNull()?.takeIf { !it.host.isNullOrEmpty() && !it.path.isNullOrEmpty() }
                ?.let { "saavn:$videoId:" + hash(it.host + it.path) }
        else -> null
    }

    private fun hash(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).take(8).joinToString("") { "%02x".format(it) }

    /** [key]'s figure in dB over the -14 LUFS reference and its true peak (null when not all of it was heard). */
    fun figureFor(key: String): Pair<Double, Double?>? =
        kept[key]?.takeIf { it.method == METHOD }?.let { it.lufs - LoudnessCheck.REFERENCE_LUFS to it.truePeakDb }

    /** Whether a play of a song [durationMs] long could leave a figure at all. */
    fun canKeep(durationMs: Long): Boolean = durationMs >= MIN_SECONDS * 1000

    /**
     * Meters the main player's audio as [key] from now on, finishing the play metered before
     * (kept if enough of it was heard); null stops metering. Called on the main thread.
     */
    fun play(key: String?, durationMs: Long) {
        val now = session
        if (now != null && now.key == key) {
            if (durationMs > 0) now.durationMs = durationMs
            return
        }
        session = key?.let { Session(it, durationMs) }
        // After every piece of its audio already handed over.
        now?.let { s -> worker.execute { finish(s) } }
    }

    /** Stops metering, keeps what was heard, and writes the figures now: the service is going. */
    fun stop() {
        val now = session
        session = null
        worker.execute {
            now?.let(::finish)
            pending?.cancel()
            write()
        }
    }

    /**
     * The sink was flushed: a seek, a skip, a crossfade handing over. A play that began just
     * before it may have been handed the last of the song before (the main thread names the new
     * song as the seek starts, the sink is flushed a moment later), so what it took in goes. A
     * play under way longer is a seek within the song: the coverage count deals with that.
     */
    fun flushed() {
        val s = session ?: return
        if (System.nanoTime() - s.startedNs > FRESH_NS) return
        worker.execute {
            s.meter = null
            s.format = null
            s.furthestUs = Long.MIN_VALUE
            s.frozen = false
            s.gapped = false
        }
    }

    /**
     * Decoded audio from the main player's sink, before the effects, that will be heard at
     * [presentationTimeUs]. Called on the playback thread, which only copies it out. The sink
     * takes audio about half a second before it's heard, so in a gapless run a song's figure
     * takes in a moment of the next one; over a whole song, under the gating, that's nothing. If
     * the next one has another sample rate or channel count, the song's figure stops there instead.
     */
    fun feed(buffer: ByteBuffer, encoding: Int, channels: Int, sampleRate: Int, presentationTimeUs: Long) {
        val s = session ?: return
        if (channels <= 0 || sampleRate <= 0) return
        val width = when (encoding) {
            androidx.media3.common.C.ENCODING_PCM_16BIT -> 2
            androidx.media3.common.C.ENCODING_PCM_24BIT -> 3
            androidx.media3.common.C.ENCODING_PCM_32BIT, androidx.media3.common.C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val count = view.remaining() / width / channels * channels
        if (count == 0) return
        val samples = FloatArray(count)
        val at = view.position()
        when (encoding) {
            androidx.media3.common.C.ENCODING_PCM_16BIT -> for (i in 0 until count) samples[i] = view.getShort(at + i * 2) / 32768f
            androidx.media3.common.C.ENCODING_PCM_24BIT -> for (i in 0 until count) {
                val p = at + i * 3
                val v = (view.get(p).toInt() and 0xff) or ((view.get(p + 1).toInt() and 0xff) shl 8) or (view.get(p + 2).toInt() shl 16)
                samples[i] = v / 8388608f
            }
            androidx.media3.common.C.ENCODING_PCM_32BIT -> for (i in 0 until count) samples[i] = (view.getInt(at + i * 4) / 2147483648.0).toFloat()
            else -> for (i in 0 until count) samples[i] = view.getFloat(at + i * 4)
        }
        worker.execute { meter(s, samples, channels, sampleRate, presentationTimeUs) }
    }

    /** On the metering thread: [samples] of [s]'s song, heard from [startUs]. */
    private fun meter(s: Session, samples: FloatArray, channels: Int, sampleRate: Int, startUs: Long) {
        if (s.frozen) return
        // Another shape: the next song, taken ahead in a gapless run, or another rendition swapped in.
        if (s.format != null && s.format != sampleRate to channels) { s.frozen = true; return }
        if (s.format == null) { s.format = sampleRate to channels; s.meter = LoudnessMeter(channels, sampleRate) }
        val meter = s.meter ?: return
        // Each moment of the song is counted once: after a seek back, only what's new is metered.
        val frames = samples.size / channels
        val endUs = startUs + frames * 1_000_000L / sampleRate
        if (endUs <= s.furthestUs) return
        if (s.furthestUs != Long.MIN_VALUE && startUs > s.furthestUs + GAP_US) s.gapped = true
        val skip = if (startUs >= s.furthestUs) 0
            else ((s.furthestUs - startUs) * sampleRate / 1_000_000L).toInt().coerceIn(0, frames)
        s.furthestUs = endUs
        if (frames - skip > 0) meter.feed(samples, skip * channels, frames - skip)
    }

    /** On the metering thread: keeps what [s] heard, if enough. */
    private fun finish(s: Session) {
        val result = s.meter?.result() ?: return
        val decided = keep(result, s.durationMs, kept[s.key], s.gapped) ?: return
        kept[s.key] = decided
        // Past the cap, others go (in no particular order, as in LoudnessStore), never the one just kept.
        if (kept.size > MAX_ENTRIES) kept.keys.filter { it != s.key }.take(kept.size - MAX_ENTRIES).forEach(kept::remove)
        save()
    }

    /**
     * What to keep from a play metered as [result] of a song [durationMs] long, given the figure
     * [before] it: null to keep what there was. A fuller hearing replaces a thinner one, never
     * the other way round. A play with a stretch skipped over ([gapped]) keeps no peak.
     */
    internal fun keep(result: LoudnessMeter.Result, durationMs: Long, before: Measured?, gapped: Boolean = false): Measured? {
        if (result.seconds < MIN_SECONDS || durationMs <= 0) return null
        val heard = result.seconds * 1000 / durationMs
        val measured = when {
            heard >= COMPLETE && !gapped -> Measured(result.integratedLufs, result.truePeakDb, result.seconds, METHOD)
            heard >= PARTIAL -> Measured(result.integratedLufs, null, result.seconds, METHOD)
            else -> return null
        }
        if (before == null || before.method != METHOD) return measured
        if (before.truePeakDb != null && measured.truePeakDb == null) return null
        return measured.takeIf { it.truePeakDb != null || it.seconds > before.seconds }
    }

    /** For tests: returns once everything handed to the metering thread so far is done. */
    internal fun awaitIdle() {
        worker.submit { }.get(10, TimeUnit.SECONDS)
    }

    private fun save() {
        pending?.cancel()
        pending = scope.launch {
            delay(3_000)
            worker.execute(::write)
        }
    }

    private fun write() {
        val f = file ?: return
        runCatching {
            val tmp = File(f.parentFile, "stream_loudness.json.tmp")
            tmp.writeText(json.encodeToString(serializer, HashMap(kept)))
            tmp.renameTo(f)
        }
    }

    /** Shares of the song heard for a figure with its true peak, and for loudness alone. */
    const val COMPLETE = 0.98
    const val PARTIAL = 0.5
    private const val MIN_SECONDS = 30.0
    /** A jump forward this far past what was heard is a stretch skipped over. */
    private const val GAP_US = 1_000_000L
    /** A flush this soon after a play begins belongs to how it began (see [flushed]). */
    private const val FRESH_NS = 3_000_000_000L
    /**
     * 2: K-weighted and gated as [LoudnessMeter] does, on the decoded stream, with mono as dual
     * mono and the true peak checked at the samples too. 1 read mono 3 dB quiet and could miss a peak.
     */
    internal const val METHOD = 2
    private const val MAX_ENTRIES = 5_000
}
