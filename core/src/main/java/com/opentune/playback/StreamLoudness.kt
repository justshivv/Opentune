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
 * ahead, and YouTube's figure only stands in for its own (see [pickLoudness]), so the main
 * player's own decoded audio is metered while the song plays, before any effect touches it, and
 * the figure is kept for the next time that same stream plays. The first play goes by YouTube's figure, or unlevelled without one.
 *
 * Every piece of audio is known by the play it belongs to: Media3 tells the sink which period
 * (one play of one queue item: a repeat, a reload or a return to it is another) each stream is
 * ([streamPeriod]) and where its song starts ([streamOffset]), in step with the audio, and the
 * main thread names the period playing and its stream's identity ([play]). So a gapless run's
 * next song, taken ahead, is never counted as the song before, nor the rest of a song skipped
 * from as the song skipped to, whichever of the two the metering thread hears of first.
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
    data class Measured(val lufs: Double, val truePeakDb: Double? = null, val seconds: Double, val method: Int = 0, /** The share of the song it's from. */ val heard: Double = 0.0)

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

    /** The main player's audio from one play of one song (one Media3 period). */
    private class Segment(val period: Any) {
        /** The stream identity it's measured as; null while unclaimed (copied ahead, not yet named). */
        var key: String? = null
        var durationMs = 0L
        var meter: LoudnessMeter? = null
        var format: Pair<Int, Int>? = null
        val coverage = Coverage()
        /** How far into the song the last audio metered went; -1 for none yet. */
        var fedToUs = -1L
        /** Where the last buffer ended, metered or not; -1 if the next can't follow on from it. */
        var endUs = -1L
        /** The next audio metered doesn't follow on from the last (a seek, a flush, a frame dropped). */
        var seam = false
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
    private var playingPeriod: Any? = null
    private var playingDurationMs = 0L
    /** Whether a stream is to be measured now: the playback thread copies audio over only then (and see [leadInUs]). */
    @Volatile private var wanted = false
    /** Whether levelling is on at all: with it off, not even a stream's first moments are copied ahead. */
    @Volatile private var ahead = false

    // The playback thread's.
    private var offsetUs = 0L
    @Volatile private var period: Any? = null
    /** The play before [period]: in a gapless run still being heard while the next is taken ahead. */
    @Volatile private var periodBefore: Any? = null
    /** A new stream began and the configuration that names its play hasn't come yet. */
    private var periodDue = false
    /** A configuration for another play came partway through a stream: the next stream's, it may be. */
    private var periodAhead: Any? = null
    /** The play a configuration last named, and where its stream started. */
    private var namedLast: Pair<Any, Long>? = null
    /** Audio copied over since the last new play or flush while nothing was [wanted]. */
    private var leadInUs = 0L

    // The metering thread's.
    /** By period: the play being measured ([bound]) and audio copied ahead for plays not yet named. */
    private val segments = LinkedHashMap<Any, Segment>()
    private var bound: Segment? = null
    /** Plays just finished: what's left of their audio in the sink (a skip's, before the flush) isn't heard. */
    private val closed = LinkedHashSet<Any>()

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
    fun canKeep(durationMs: Long, fromMs: Long = 0L, heardMs: Long = 0L): Boolean =
        durationMs >= MIN_SECONDS * 1000 && heardMs + durationMs - fromMs.coerceAtLeast(0L) >= maxOf(PARTIAL * durationMs, MIN_SECONDS * 1000)

    /** Whether the play under way, at [positionMs], can still leave a figure, with what was heard of it so far. */
    fun mayKeep(durationMs: Long, positionMs: Long): Boolean = canKeep(durationMs, positionMs, boundHeardMs)
    @Volatile private var boundHeardMs = 0L

    /** Whether [key]'s figure is from enough of its song to go before YouTube's, which is for all of it: a quiet first half's isn't. */
    fun fromMost(key: String): Boolean = kept[key]?.let { it.truePeakDb != null || it.heard >= MOST } == true

    /**
     * Whether [key]'s figure is from less than a play of a song [durationMs] long could give when
     * [blendMs] of its start and end play elsewhere (the crossfade's players).
     */
    fun thin(key: String, durationMs: Long, blendMs: Long): Boolean =
        kept[key]?.let { it.method != METHOD || durationMs <= 0 || it.seconds * 1000 < BLENDED * (durationMs - 2 * blendMs) } ?: true || !fromMost(key)

    /**
     * The play under way is [period] (Media3's period for it: a new one for each play, even of
     * the same song again), and its stream is [key] (null: nothing to measure). A play measured
     * before is finished, and kept if enough of it was heard; a new key for the same play starts
     * measuring it afresh from there. [levelling] says whether the next song's start is worth
     * copying ahead (see [LEAD_IN_US]); null leaves that as it was. Called on the main thread.
     */
    fun play(key: String?, period: Any?, durationMs: Long, levelling: Boolean? = null) {
        levelling?.let { ahead = it }
        if (key == playingKey && period == playingPeriod) {
            if (durationMs > 0 && durationMs != playingDurationMs) {
                playingDurationMs = durationMs
                worker.execute { bound?.takeIf { it.key == key && it.period == period }?.durationMs = durationMs }
            }
            return
        }
        playingKey = key; playingPeriod = period; playingDurationMs = durationMs
        wanted = key != null
        // Not known for the moment, the play measured goes on (see [name]), with what it has heard.
        if (period != null) boundHeardMs = 0L
        worker.execute { name(key, period, durationMs) }
    }

    /**
     * Stops measuring, keeps what was heard, and writes the figures now: the service is going, and
     * the process may with it, so it waits a moment for that.
     */
    fun stop() {
        playingKey = null; playingPeriod = null; playingDurationMs = 0L
        wanted = false
        ahead = false
        worker.execute {
            bound?.let(::finish)
            bound = null
            segments.clear(); closed.clear()
            pending?.cancel()
            write()
        }
        settle()
    }

    /** Writes at once a figure still waiting for its save. */
    fun flush() {
        worker.execute { if (unsaved) write() }
        settle()
    }

    private fun settle() {
        runCatching { worker.submit { }.get(STOP_WAIT_MS, TimeUnit.MILLISECONDS) }
    }

    /** The audio the sink takes from now on starts its song at [offsetUs] (Media3's offset for it). Playback thread. */
    fun streamOffset(offsetUs: Long) {
        this.offsetUs = offsetUs
        leadInUs = 0L
        period?.let { periodBefore = it }
        val early = periodAhead
        periodAhead = null
        // Whose it is comes with the sink's configuration for it: next, or (see [streamPeriod])
        // already. A renderer that doesn't configure again for a new stream (FFmpeg's, in a
        // gapless run) leaves it unknown, and its audio unmeasured, rather than counted as the
        // song before.
        setPeriod(early)
        // One that comes before any audio still has the last word: the early one may be of a stream
        // that never began (skipped from just then).
        periodDue = true
    }

    private fun setPeriod(period: Any?) {
        this.period = period
        _heard.value = period
    }

    /** The audio the sink takes from now on is of the play [period] (from the sink's configuration). Playback thread. */
    fun streamPeriod(period: Any?) {
        if (periodDue) {
            // The configuration that follows a new stream names its play.
            periodDue = false
            // Named before, for a stream that began elsewhere on the clock: that was the last of the
            // song before, labelled with the one read next. It's no part of this song.
            if (period != null && namedLast?.first == period && namedLast?.second != offsetUs) worker.execute { startOver(period) }
            named(period)
            return
        }
        if (period == this.period) return
        // Partway through a stream, for another play. Media3 labels a configuration with the
        // stream it's reading, which by a song's last moments may be the next one; and it may
        // configure for the next stream just before saying the next stream has begun. Either
        // way the rest of this stream is no one's (left out, not counted as another song), and
        // the play named is the next stream's, if it's still the one when that begins. Audio
        // this sink stops reading (passed through to a receiver) is no one's at once.
        periodAhead = period
        // Still being heard, though the rest of it isn't measured.
        if (period != null) this.period?.let { periodBefore = it }
        setPeriod(null)
    }

    private fun named(period: Any?) {
        if (period != null) namedLast = period to offsetUs
        setPeriod(period)
    }

    /** Whether the main player's sink takes the audio of the play [period]: now, or until a moment ago. */
    fun hearing(period: Any?): Boolean = period != null && (this.period == period || periodBefore == period)

    /** The play whose audio the sink last began to take: a stream's measuring may be under way now. */
    val heard: StateFlow<Any?> get() = _heard.asStateFlow()
    private val _heard = MutableStateFlow<Any?>(null)

    /** The sink was flushed: a seek, a skip, a crossfade handing over. Playback thread. */
    fun flushed() {
        leadInUs = 0L
        // Nothing of the play before is still to be heard.
        periodBefore = null
        // A stream announced and not begun won't: another was gone to.
        periodAhead = null
        // Named again elsewhere on the clock now, a play is the same one going on (prepared again
        // after an error), not the end of another.
        namedLast = null
        worker.execute(::dropUnheard)
    }

    /** The main player's sink is a new one, with no stream begun: nothing the last one said holds. Playback thread. */
    internal fun resetSink() {
        offsetUs = 0L
        leadInUs = 0L
        period = null
        periodBefore = null
        periodAhead = null
        periodDue = false
        namedLast = null
        _heard.value = null
    }

    /**
     * Decoded audio from the main player's sink, before the effects, that will be heard at
     * [presentationTimeUs] on the player's clock. Called on the playback thread, which only
     * copies it out. While nothing is being measured, the first moments of each new play are
     * still copied, for the song they turn out to be (see [LEAD_IN_US]).
     */
    fun feed(buffer: ByteBuffer, encoding: Int, channels: Int, sampleRate: Int, presentationTimeUs: Long) {
        // A new stream's audio before any configuration named its play: none will (FFmpeg's renderer,
        // in a gapless run), and one later in the stream would be labelled with the next song's.
        val play = period ?: run {
            if (periodDue) periodBefore = null
            periodDue = false
            return
        }
        periodDue = false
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
        val songUs = presentationTimeUs - offsetUs
        worker.execute { meter(play, samples, channels, sampleRate, songUs) }
    }

    /** On the metering thread: the main thread named the play under way (see [play]). */
    private fun name(key: String?, period: Any?, durationMs: Long) {
        // Not known for the moment (the main thread waits for Media3 to say which play is under
        // way): a play being measured goes on as it was.
        if (period == null) return
        val old = bound
        if (old != null && old.period == period && old.key == key) {
            if (durationMs > 0) old.durationMs = durationMs
            boundHeardMs = old.coverage.heardUs(old.durationMs * 1000) / 1000
            return
        }
        if (old != null) {
            finish(old)
            segments.remove(old.period)
            bound = null
            // Moved on: the rest of that play's audio, still in the sink until a flush, isn't heard.
            if (old.period != period) {
                closed += old.period
                // Only the last few can still have audio on its way.
                while (closed.size > MAX_CLOSED) closed.remove(closed.first())
            }
        }
        if (key == null) return
        closed -= period
        // Its audio may have come already (a gapless run's next song, taken ahead, or its start
        // copied before its stream was named); a play measured afresh under a new key starts anew.
        val s = segments[period]?.takeIf { it.key == null } ?: Segment(period).also { segments[period] = it }
        s.key = key
        s.durationMs = durationMs
        bound = s
        boundHeardMs = s.coverage.heardUs(durationMs * 1000) / 1000
    }

    /** On the metering thread: what's been taken for [period] so far was another play's. */
    private fun startOver(period: Any) {
        val old = segments.remove(period) ?: return
        val fresh = Segment(period).also { it.key = old.key; it.durationMs = old.durationMs }
        segments[period] = fresh
        if (bound === old) { bound = fresh; boundHeardMs = 0L }
    }

    /** On the metering thread: the sink was flushed. */
    private fun dropUnheard() {
        // Audio copied ahead and not yet named was never heard; it comes again if it's played.
        segments.values.removeIf { it.key == null }
        segments.values.forEach { it.endUs = -1L }
        closed.clear()
    }

    /** On the metering thread: [samples] of the play [period], heard from [songUs] into its song. */
    private fun meter(period: Any, samples: FloatArray, channels: Int, sampleRate: Int, songUs: Long) {
        if (period in closed) return
        val s = segments[period] ?: Segment(period).also {
            segments[period] = it
            // Copied ahead for more than a couple of plays not yet named: the oldest won't be now.
            while (segments.values.count { u -> u.key == null } > MAX_UNCLAIMED) {
                segments.values.firstOrNull { u -> u.key == null }?.let { u -> segments.remove(u.period) }
            }
        }
        if (s.frozen) return
        // Another shape within one play: another rendition swapped in under it.
        if (s.format != null && s.format != sampleRate to channels) { s.frozen = true; return }
        if (s.format == null) { s.format = sampleRate to channels; s.meter = LoudnessMeter(channels, sampleRate) }
        val meter = s.meter ?: return
        val frames = samples.size / channels
        val lengthUs = frames * 1_000_000L / sampleRate
        val endUs = songUs + lengthUs
        // Stamped a little off where the last one ended, it follows on from it all the same: neither
        // a gap nor a few frames heard twice. Only its start is taken from there, so none of that adds up.
        val follows = s.endUs >= 0 && kotlin.math.abs(songUs - s.endUs) <= minOf(WANDER_US, lengthUs / 2)
        val startUs = if (follows) s.endUs else songUs
        if (!follows) s.seam = true
        s.endUs = endUs
        // Each moment of the song is counted once: after a seek back, only what's new is metered.
        for (part in s.coverage.add(startUs, endUs)) {
            // To the nearest frame, and to the first and last: rounded down, most buffers lost one, a small jump each time.
            fun frame(us: Long) = Math.round((us - songUs) * sampleRate / 1_000_000.0).toInt()
            val from = (if (part[0] == startUs) 0 else frame(part[0])).coerceIn(0, frames)
            val to = (if (part[1] == endUs) frames else frame(part[1])).coerceIn(from, frames)
            if (to > from) {
                if (if (s.fedToUs < 0) part[0] > 0 else s.seam || part[0] != s.fedToUs) meter.breakHere()
                meter.feed(samples, from * channels, to - from)
                s.seam = false
                s.fedToUs = part[1]
            }
        }
        if (s === bound) boundHeardMs = s.coverage.heardUs(s.durationMs * 1000) / 1000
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
            heard >= COMPLETE && whole && peak != null -> Measured(result.integratedLufs, peak, result.seconds, METHOD, heard)
            heard >= PARTIAL -> Measured(result.integratedLufs, null, result.seconds, METHOD, heard)
            else -> return null
        }
        if (before == null || before.method != METHOD) return measured
        // One kept before the share heard was noted never counts as from most of the song: one that does takes its place.
        if (before.truePeakDb == null && before.heard == 0.0 && measured.heard >= MOST) return measured
        if (before.truePeakDb != null && measured.truePeakDb == null) return null
        return measured.takeIf { it.truePeakDb != null || it.seconds > before.seconds }
    }

    /** For tests: returns once everything handed to the metering thread so far is done. */
    internal fun awaitIdle() {
        worker.submit { }.get(10, TimeUnit.SECONDS)
    }

    /** Whether a figure kept hasn't been written yet. */
    @Volatile private var unsaved = false

    private fun save() {
        unsaved = true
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
            if (tmp.renameTo(f)) unsaved = false
        }
    }

    /** Shares of the song heard for a figure with its true peak, and for loudness alone. */
    const val COMPLETE = 0.98
    const val PARTIAL = 0.5
    /** The share a figure needs to go before YouTube's. */
    private const val MOST = 0.75
    private const val MIN_SECONDS = 30.0
    /** How much of what a crossfaded play can hear a figure needs, not to be measured again. */
    private const val BLENDED = 0.9
    /** The longest the service waits, closing, for the last figure to be written. */
    private const val STOP_WAIT_MS = 500L
    /** The most of a song that may go unheard, anywhere in it, for its peak to stand. */
    private const val GAP_US = 1_000_000L
    /** Two stretches this close are one: decoder stamps round to the microsecond. */
    private const val JOIN_US = 1_000L
    /** How far a buffer's stamp may be from the last one's end and still follow it (never over half its length, so a frame dropped is a gap). */
    private const val WANDER_US = 10_000L
    /**
     * Copied over at each new play even with nothing being measured: in a gapless run the next
     * song reaches the sink about half a second before it's heard and named, and a stream that
     * turns out to want measuring then has its start. So does a play first named with no stream
     * to measure (its rendition not chosen yet) and named again with one a moment later.
     */
    private const val LEAD_IN_US = 3_000_000L
    private const val MAX_UNCLAIMED = 2
    private const val MAX_CLOSED = 4
    /**
     * 2: K-weighted and gated as [LoudnessMeter] does, on the decoded stream, with mono as dual
     * mono and the true peak checked at the samples too. 1 read mono 3 dB quiet and could miss a peak.
     */
    internal const val METHOD = 2
    private const val MAX_ENTRIES = 5_000
}
