package com.opentune.playback

import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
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
 * A figure is kept only from enough of the song: with [COMPLETE] of it heard, loudness and
 * true peak; with [PARTIAL], loudness alone (peaks in the part not heard may be higher, so a
 * lift keeps the cautious cap); with less, nothing.
 */
object StreamLoudness {

    /** [method] defaults to 0, not [METHOD]: a default isn't saved, and read back would pass for any later method. */
    @Serializable
    data class Measured(val lufs: Double, val truePeakDb: Double? = null, val seconds: Double, val method: Int = 0)

    /** One play of one stream being metered: [key] its identity, [durationMs] the song's length when known. */
    private class Session(val key: String, @Volatile var durationMs: Long) {
        var meter: LoudnessMeter? = null
        var format: Pair<Int, Int>? = null
        var chunk = FloatArray(0)
        /** The furthest point in the song metered, so audio heard again after a seek back isn't counted twice. */
        var furthestUs = Long.MIN_VALUE
        /** Audio of another shape came in: what was heard before it stands, and nothing more is added. */
        var frozen = false
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), Measured.serializer())
    private val kept = ConcurrentHashMap<String, Measured>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var file: File? = null
    private var pending: Job? = null
    @Volatile private var session: Session? = null

    fun init(context: Context) {
        val f = File(context.filesDir, "stream_loudness.json")
        file = f
        runCatching { kept.putAll(json.decodeFromString(serializer, f.readText())) }
    }

    /**
     * The stable identity of a stream, for its figure to be found again: an add-on's rendition
     * key (the same add-on, track and tier always give the same one), or JioSaavn's match for
     * the song. Null for a stream with no lasting identity. Never holds a URL.
     */
    fun identity(videoId: String, provider: String?, addonId: String?, trackId: String?, renditionKey: String): String? = when {
        !addonId.isNullOrEmpty() && !trackId.isNullOrEmpty() -> "addon:$renditionKey"
        provider == com.opentune.data.lossless.JioSaavnStreamSource.provider -> "saavn:$videoId"
        else -> null
    }

    /** [key]'s figure in dB over the -14 LUFS reference and its true peak (null when not all of it was heard). */
    fun figureFor(key: String): Pair<Double, Double?>? =
        kept[key]?.takeIf { it.method == METHOD }?.let { it.lufs - LoudnessCheck.REFERENCE_LUFS to it.truePeakDb }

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
        now?.let(::finish)
    }

    /**
     * Decoded audio from the main player's sink, before the effects, that will be heard at
     * [presentationTimeUs]. Called on the playback thread. The sink takes audio about half a
     * second before it's heard, so in a gapless run a song's figure takes in a moment of the next
     * one; over a whole song, under the gating, that's nothing. If the next one has another
     * sample rate or channel count, the song's figure stops there instead.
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
        synchronized(s) {
            if (s.frozen) return
            // Another shape: the next song, taken ahead in a gapless run, or another rendition swapped in.
            if (s.format != null && s.format != sampleRate to channels) { s.frozen = true; return }
            if (s.format == null) { s.format = sampleRate to channels; s.meter = LoudnessMeter(channels, sampleRate) }
            val meter = s.meter ?: return
            // Each moment of the song is counted once: after a seek back, only what's new is metered.
            val frames = count / channels
            val endUs = presentationTimeUs + frames * 1_000_000L / sampleRate
            if (endUs <= s.furthestUs) return
            val skip = if (presentationTimeUs >= s.furthestUs) 0
                else ((s.furthestUs - presentationTimeUs) * sampleRate / 1_000_000L).toInt().coerceIn(0, frames)
            s.furthestUs = endUs
            val used = (frames - skip) * channels
            if (used == 0) return
            if (s.chunk.size < used) s.chunk = FloatArray(used)
            val at = view.position() + skip * channels * width
            for (i in 0 until used) {
                s.chunk[i] = when (encoding) {
                    androidx.media3.common.C.ENCODING_PCM_16BIT -> view.getShort(at + i * 2) / 32768f
                    androidx.media3.common.C.ENCODING_PCM_24BIT -> {
                        val p = at + i * 3
                        val v = (view.get(p).toInt() and 0xff) or ((view.get(p + 1).toInt() and 0xff) shl 8) or (view.get(p + 2).toInt() shl 16)
                        v / 8388608f
                    }
                    androidx.media3.common.C.ENCODING_PCM_32BIT -> (view.getInt(at + i * 4) / 2147483648.0).toFloat()
                    else -> view.getFloat(at + i * 4)
                }
            }
            meter.feed(s.chunk, 0, used / channels)
        }
    }

    private fun finish(s: Session) {
        val result = synchronized(s) { s.meter?.result() } ?: return
        val decided = keep(result, s.durationMs, kept[s.key]) ?: return
        kept[s.key] = decided
        // Past the cap, others go (in no particular order, as in LoudnessStore), never the one just kept.
        if (kept.size > MAX_ENTRIES) kept.keys.filter { it != s.key }.take(kept.size - MAX_ENTRIES).forEach(kept::remove)
        save()
    }

    /**
     * What to keep from a play metered as [result] of a song [durationMs] long, given the figure
     * [before] it: null to keep what there was. A fuller hearing replaces a thinner one, never
     * the other way round.
     */
    internal fun keep(result: LoudnessMeter.Result, durationMs: Long, before: Measured?): Measured? {
        if (result.seconds < MIN_SECONDS || durationMs <= 0) return null
        val heard = result.seconds * 1000 / durationMs
        val measured = when {
            heard >= COMPLETE -> Measured(result.integratedLufs, result.truePeakDb, result.seconds, METHOD)
            heard >= PARTIAL -> Measured(result.integratedLufs, null, result.seconds, METHOD)
            else -> return null
        }
        if (before == null || before.method != METHOD) return measured
        if (before.truePeakDb != null && measured.truePeakDb == null) return null
        return measured.takeIf { it.truePeakDb != null || it.seconds > before.seconds }
    }

    private fun save() {
        pending?.cancel()
        pending = scope.launch {
            delay(3_000)
            val f = file ?: return@launch
            runCatching {
                val tmp = File(f.parentFile, "stream_loudness.json.tmp")
                tmp.writeText(json.encodeToString(serializer, HashMap(kept)))
                tmp.renameTo(f)
            }
        }
    }

    /** Shares of the song heard for a figure with its true peak, and for loudness alone. */
    const val COMPLETE = 0.9
    const val PARTIAL = 0.5
    private const val MIN_SECONDS = 30.0
    /**
     * 2: K-weighted and gated as [LoudnessMeter] does, on the decoded stream, with mono as dual
     * mono and the true peak checked at the samples too. 1 read mono 3 dB quiet and could miss a peak.
     */
    internal const val METHOD = 2
    private const val MAX_ENTRIES = 5_000
}
