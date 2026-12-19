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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
 * Every piece of audio is placed by where in its song it falls: the player names each new
 * stream's offset as its audio starts reaching the sink ([streamOffset]), in step with the
 * audio itself, so a gapless run's next song, taken ahead, is never counted as the song before.
 * A play is kept only from enough of its song: all of it, to within [GAP_US] at the start, the
 * end and anywhere between, for loudness and true peak; half of it for loudness alone (peaks in
 * the part not heard may be higher, so a lift keeps the cautious cap); less, nothing.
 *
 * The metering runs on a thread of its own, not the playback thread, which only copies the
 * samples over.
 */
object StreamLoudness {

    /** [method] defaults to 0, not [METHOD]: a default isn't saved, and read back would pass for any later method. */
    @Serializable
    data class Measured(val lufs: Double, val truePeakDb: Double? = null, val seconds: Double, val method: Int = 0)

    /** The stretches of a song heard, in microseconds from its start, merged and in order. */
    internal class Coverage {
        private val spans = ArrayList<LongArray>()

        /** Notes [startUs] to [endUs] as heard and returns the parts of it that weren't before. */
        fun add(startUs: Long, endUs: Long): List<LongArray> {
            if (endUs <= startUs) return emptyList()
            val fresh = ArrayList<LongArray>()
            var at = startUs
            for (s in spans) {
                if (s[1] <= at) continue
                if (s[0] >= endUs) break
                if (s[0] > at) fresh += longArrayOf(at, s[0])
                at = maxOf(at, s[1])
                if (at >= endUs) break
            }
            if (at < endUs) fresh += longArrayOf(at, endUs)
            spans += longArrayOf(startUs, endUs)
            spans.sortBy { it[0] }
            // Decoder stamps round to the microsecond: a hair's gap between two buffers is no gap.
            val merged = ArrayList<LongArray>()
            for (s in spans) {
                val last = merged.lastOrNull()
                if (last != null && s[0] <= last[1] + JOIN_US) last[1] = maxOf(last[1], s[1]) else merged += longArrayOf(s[0], s[1])
            }
            spans.clear(); spans += merged
            return fresh
        }

        /** How much of a song [durationUs] long was heard. */
        fun heardUs(durationUs: Long): Long = spans.sumOf { (minOf(it[1], durationUs) - maxOf(it[0], 0L)).coerceAtLeast(0L) }

        /** The longest stretch of a song [durationUs] long not heard: at its start, its end, or between. */
        fun longestGapUs(durationUs: Long): Long {
            var gap = 0L
            var at = 0L
            for (s in spans) {
                if (s[1] <= at) continue
                if (s[0] >= durationUs) break
                gap = maxOf(gap, s[0] - at)
                at = s[1]
            }
            return maxOf(gap, durationUs - at)
        }
    }

    /** The main player's audio from one stream: one play of one song, placed by [offsetUs]. */
    private class Segment(val offsetUs: Long) {
        /** Taken as a play's own stream; [key] null for a play not measured, which still owns its stream. */
        var claimed = false
        var key: String? = null
        var durationMs = 0L
        /** When it was given its song ([System.nanoTime]), to tell a skip's flush from a seek within it. */
        var boundNs = 0L
        /** Given its song from audio that came before the song was named: taken ahead, or the song skipped from. */
        var claimedAhead = false
        var meter: LoudnessMeter? = null
        var format: Pair<Int, Int>? = null
        val coverage = Coverage()
        /** Audio of another shape came in (another rendition swapped in): what was heard before stands. */
        var frozen = false
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), Measured.serializer())
    private val kept = ConcurrentHashMap<String, Measured>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Meters, finishes and saves in order, off the playback thread. */
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "StreamLoudness").apply { isDaemon = true } }
    @Volatile private var file: File? = null
    private var pending: Job? = null

    /** Goes up each time a figure is kept or the kept figures are read in: the song playing may have one now. */
    val revision: StateFlow<Long> get() = _revision.asStateFlow()
    private val _revision = MutableStateFlow(0L)

    // The main thread's: what it last said was playing.
    private var playingKey: String? = null
    private var playingId = Long.MIN_VALUE
    private var playingDurationMs = 0L
    /** Whether a stream is to be measured now: the playback thread copies audio over only then (and see [leadInUs]). */
    @Volatile private var wanted = false
    /** Whether levelling is on at all: with it off, not even a stream's first moments are copied ahead. */
    @Volatile private var ahead = false

    // The playback thread's.
    private var offsetUs = 0L
    /** Audio copied over since the last stream change or flush while nothing was [wanted]. */
    private var leadInUs = 0L

    // The metering thread's.
    private val segments = LinkedHashMap<Long, Segment>()
    /** The play being measured, once its audio has come. */
    private var bound: Segment? = null
    /** A play named before any of its audio came: it takes the next stream's audio that does. */
    private var awaiting: Segment? = null
    /** Streams whose play is finished: what's left of them in the sink isn't a new play. */
    private val closed = HashSet<Long>()

    fun init(context: Context) {
        val f = File(context.filesDir, "stream_loudness.json")
        file = f
        worker.execute {
            runCatching { json.decodeFromString(serializer, f.readText()) }.getOrNull()?.forEach { (k, v) -> kept.putIfAbsent(k, v) }
            _revision.value++
        }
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

    /** Whether a play of a song [durationMs] long, from [fromMs] in, could leave a figure at all. */
    fun canKeep(durationMs: Long, fromMs: Long = 0L): Boolean =
        durationMs >= MIN_SECONDS * 1000 && durationMs - fromMs.coerceAtLeast(0L) >= maxOf(PARTIAL * durationMs, MIN_SECONDS * 1000)

    /**
     * The song playing is [key] (null: nothing to measure), the [playId]th song the player has
     * moved to: a new one each time it moves, even to the same song again (repeat one). The play
     * measured before is finished, and kept if enough of it was heard. [levelling] says whether
     * the next song's start is worth copying ahead (see [LEAD_IN_US]); null leaves that as it was.
     * Called on the main thread.
     */
    fun play(key: String?, playId: Long, durationMs: Long, levelling: Boolean? = null) {
        levelling?.let { ahead = it }
        if (key == playingKey && playId == playingId) {
            if (durationMs > 0 && durationMs != playingDurationMs) {
                playingDurationMs = durationMs
                worker.execute { (bound ?: awaiting)?.takeIf { it.key == key }?.durationMs = durationMs }
            }
            return
        }
        val moved = playId != playingId
        playingKey = key; playingId = playId; playingDurationMs = durationMs
        wanted = key != null
        val at = System.nanoTime()
        worker.execute { name(key, durationMs, moved, at) }
    }

    /** Stops measuring, keeps what was heard, and writes the figures now: the service is going. */
    fun stop() {
        playingKey = null; playingId = Long.MIN_VALUE; playingDurationMs = 0L
        wanted = false
        ahead = false
        worker.execute {
            bound?.let(::finish)
            bound = null; awaiting = null
            segments.clear(); closed.clear()
            pending?.cancel()
            write()
        }
    }

    /** The audio the sink takes from now on is of the stream at [offsetUs] (Media3's offset for it). Playback thread. */
    fun streamOffset(offsetUs: Long) {
        this.offsetUs = offsetUs
        leadInUs = 0L
        // Marked even when nothing is copied over, so each play knows which stream is its own.
        val at = System.nanoTime()
        worker.execute { started(offsetUs, at) }
    }

    /** The sink was flushed: a seek, a skip, a crossfade handing over. Playback thread. */
    fun flushed() {
        leadInUs = 0L
        val at = System.nanoTime()
        worker.execute { flush(at) }
    }

    /**
     * Decoded audio from the main player's sink, before the effects, that will be heard at
     * [presentationTimeUs] on the player's clock. Called on the playback thread, which only
     * copies it out. While nothing is being measured, the first moments of each new stream are
     * still copied, for the song they turn out to be (see [LEAD_IN_US]).
     */
    fun feed(buffer: ByteBuffer, encoding: Int, channels: Int, sampleRate: Int, presentationTimeUs: Long) {
        if (channels <= 0 || sampleRate <= 0 || presentationTimeUs == androidx.media3.common.C.TIME_UNSET) return
        if (!wanted && (!ahead || leadInUs >= LEAD_IN_US)) return
        val width = when (encoding) {
            androidx.media3.common.C.ENCODING_PCM_8BIT -> 1
            androidx.media3.common.C.ENCODING_PCM_16BIT -> 2
            androidx.media3.common.C.ENCODING_PCM_24BIT -> 3
            androidx.media3.common.C.ENCODING_PCM_32BIT, androidx.media3.common.C.ENCODING_PCM_FLOAT -> 4
            else -> return
        }
        val view = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        val count = view.remaining() / width / channels * channels
        if (count == 0) return
        if (!wanted) leadInUs += count / channels * 1_000_000L / sampleRate
        val samples = FloatArray(count)
        val at = view.position()
        when (encoding) {
            androidx.media3.common.C.ENCODING_PCM_8BIT -> for (i in 0 until count) samples[i] = ((view.get(at + i).toInt() and 0xff) - 128) / 128f
            androidx.media3.common.C.ENCODING_PCM_16BIT -> for (i in 0 until count) samples[i] = view.getShort(at + i * 2) / 32768f
            androidx.media3.common.C.ENCODING_PCM_24BIT -> for (i in 0 until count) {
                val p = at + i * 3
                val v = (view.get(p).toInt() and 0xff) or ((view.get(p + 1).toInt() and 0xff) shl 8) or (view.get(p + 2).toInt() shl 16)
                samples[i] = v / 8388608f
            }
            androidx.media3.common.C.ENCODING_PCM_32BIT -> for (i in 0 until count) samples[i] = (view.getInt(at + i * 4) / 2147483648.0).toFloat()
            else -> for (i in 0 until count) samples[i] = view.getFloat(at + i * 4)
        }
        val stream = offsetUs
        val fedNs = System.nanoTime()
        worker.execute { meter(stream, samples, channels, sampleRate, presentationTimeUs - stream, fedNs) }
    }

    /** On the metering thread: the main thread named the song playing (see [play]). */
    private fun name(key: String?, durationMs: Long, moved: Boolean, at: Long) {
        val old = bound
        if (!moved && old != null) {
            // The same play, newly measured or no longer (levelling turned on, its rendition named
            // late, a figure landed): on its own stream, from now on. Never the next song's,
            // which may have come in already.
            finish(old)
            val s = Segment(old.offsetUs).also { claim(it, key, durationMs, old.boundNs, old.claimedAhead) }
            segments[old.offsetUs] = s
            bound = s
            return
        }
        val waiting = awaiting
        if (!moved && waiting != null) {
            waiting.key = key
            waiting.durationMs = durationMs
            return
        }
        old?.let { s ->
            finish(s)
            segments.remove(s.offsetUs)
            closed += s.offsetUs
        }
        bound = null
        awaiting = null
        // Unclaimed streams: the newest is this song's, if it came first (a gapless run's next song,
        // taken ahead); anything older belonged to a song moved past before it was named.
        val newest = segments.values.lastOrNull { !it.claimed }
        segments.values.removeIf { !it.claimed && it !== newest }
        val s = newest ?: Segment(Long.MIN_VALUE)
        claim(s, key, durationMs, at, ahead = newest != null)
        if (newest != null) bound = s else awaiting = s
    }

    /** [s] is a play's own stream: [key]'s, or a play not measured (null). */
    private fun claim(s: Segment, key: String?, durationMs: Long, boundNs: Long, ahead: Boolean) {
        s.claimed = true
        s.key = key
        s.durationMs = durationMs
        s.boundNs = boundNs
        s.claimedAhead = ahead
        // A play not measured keeps nothing of what was copied ahead for it.
        if (key == null) { s.meter = null; s.format = null }
    }

    /** On the metering thread: the sink was flushed at [at]. */
    private fun flush(at: Long) {
        // What was taken ahead and never heard goes; so does a finished play's tail.
        segments.values.removeIf { !it.claimed }
        closed.clear()
        // Named just before the flush, from a stream that had already come: a skip, and that stream
        // was the song skipped from, or the next one taken ahead and skipped past. The play's
        // stream is the next to come. (A song whose stream came after it was named is its own.)
        val s = bound ?: return
        if (!s.claimedAhead || at - s.boundNs > FRESH_NS) return
        segments.remove(s.offsetUs)
        bound = null
        awaiting = Segment(Long.MIN_VALUE).also { claim(it, s.key, s.durationMs, s.boundNs, ahead = false) }
    }

    /** On the metering thread: the stream at [stream] began reaching the sink at [at]. */
    private fun started(stream: Long, at: Long) {
        if (stream in closed || segments.containsKey(stream)) return
        val s = Segment(stream)
        segments[stream] = s
        // A new stream just after a song was given one that had come before it was named: that was
        // the song before's (still on its way when the player moved on), and this is the song's own.
        val misclaimed = bound?.takeIf { it.claimedAhead && at - it.boundNs <= FRESH_NS }
        if (misclaimed != null) {
            segments.remove(misclaimed.offsetUs)
            bound = null
            awaiting = misclaimed
        }
        val waiting = awaiting
        if (waiting != null) {
            claim(s, waiting.key, waiting.durationMs, waiting.boundNs, ahead = false)
            awaiting = null
            bound = s
        }
        // Unclaimed streams from more than a couple back won't be claimed now.
        while (segments.values.count { !it.claimed } > MAX_UNCLAIMED) {
            segments.values.firstOrNull { !it.claimed }?.let { segments.remove(it.offsetUs) }
        }
    }

    /** On the metering thread: [samples] of the stream at [stream], heard from [songUs] into its song. */
    private fun meter(stream: Long, samples: FloatArray, channels: Int, sampleRate: Int, songUs: Long, fedNs: Long) {
        if (stream in closed) return
        // A stream whose start wasn't marked (Media3 names each one; this is only a fallback).
        if (!segments.containsKey(stream)) started(stream, fedNs)
        val s = segments[stream] ?: return
        if (s.claimed && s.key == null) return
        if (s.frozen) return
        // Another shape within one stream: another rendition swapped in under it.
        if (s.format != null && s.format != sampleRate to channels) { s.frozen = true; return }
        if (s.format == null) { s.format = sampleRate to channels; s.meter = LoudnessMeter(channels, sampleRate) }
        val meter = s.meter ?: return
        val frames = samples.size / channels
        val endUs = songUs + frames * 1_000_000L / sampleRate
        // Each moment of the song is counted once: after a seek back, only what's new is metered.
        for (part in s.coverage.add(songUs, endUs)) {
            val from = ((part[0] - songUs) * sampleRate / 1_000_000L).toInt().coerceIn(0, frames)
            val to = ((part[1] - songUs) * sampleRate / 1_000_000L).toInt().coerceIn(from, frames)
            if (to > from) meter.feed(samples, from * channels, to - from)
        }
    }

    /** On the metering thread: keeps what [s] heard, if enough. */
    private fun finish(s: Segment) {
        val key = s.key ?: return
        val result = s.meter?.result() ?: return
        val durationUs = s.durationMs * 1000
        val decided = keep(result, s.coverage.heardUs(durationUs) / 1000, s.coverage.longestGapUs(durationUs) <= GAP_US, s.durationMs, kept[key]) ?: return
        kept[key] = decided
        // Past the cap, others go (in no particular order, as in LoudnessStore), never the one just kept.
        if (kept.size > MAX_ENTRIES) kept.keys.filter { it != key }.take(kept.size - MAX_ENTRIES).forEach(kept::remove)
        _revision.value++
        save()
    }

    /**
     * What to keep from a play metered as [result], with [heardMs] of a song [durationMs] long
     * heard and, if [whole], none of it missed for longer than [GAP_US], given the figure [before]
     * it: null to keep what there was. A fuller hearing replaces a thinner one, never the other
     * way round.
     */
    internal fun keep(result: LoudnessMeter.Result, heardMs: Long, whole: Boolean, durationMs: Long, before: Measured?): Measured? {
        if (result.seconds < MIN_SECONDS || durationMs <= 0 || !result.integratedLufs.isFinite()) return null
        val heard = heardMs.toDouble() / durationMs
        val peak = result.truePeakDb.takeIf { it.isFinite() }
        val measured = when {
            heard >= COMPLETE && whole && peak != null -> Measured(result.integratedLufs, peak, result.seconds, METHOD)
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
    /** The most of a song that may go unheard, anywhere in it, for its peak to stand. */
    private const val GAP_US = 1_000_000L
    /** Two stretches this close are one: decoder stamps round to the microsecond. */
    private const val JOIN_US = 1_000L
    /** A flush this soon after a song is named is the skip that named it (see [flush]). */
    private const val FRESH_NS = 3_000_000_000L
    /**
     * Copied over at each new stream even with nothing being measured: in a gapless run the next
     * song reaches the sink about half a second before it's heard and named, and a stream that
     * turns out to want measuring then has its start.
     */
    private const val LEAD_IN_US = 3_000_000L
    private const val MAX_UNCLAIMED = 2
    /**
     * 2: K-weighted and gated as [LoudnessMeter] does, on the decoded stream, with mono as dual
     * mono and the true peak checked at the samples too. 1 read mono 3 dB quiet and could miss a peak.
     */
    internal const val METHOD = 2
    private const val MAX_ENTRIES = 5_000
}
