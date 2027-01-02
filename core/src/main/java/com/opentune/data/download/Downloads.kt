package com.opentune.data.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.opentune.data.DebugLog as Log
import com.opentune.data.Http
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.lyrics.LyricsRepository
import com.opentune.data.library.SongRef
import com.opentune.data.model.durationMillis
import com.opentune.data.model.PLAYER_ART_PX
import com.opentune.data.model.Song
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.ui.theme.AppIcons
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

@Serializable
enum class DownloadState { QUEUED, DOWNLOADING, DONE, FAILED }

/**
 * Whether the file is YouTube's own stream, whose figure is YouTube's. Older downloads didn't
 * record it; of those, only YouTube's stream was saved with neither a source nor a codec.
 */
internal val DownloadEntry.isYouTubeFile: Boolean get() = fromYouTube ?: (source == null && codec == null)

@Serializable
data class DownloadEntry(
    val song: SongRef,
    val state: DownloadState = DownloadState.QUEUED,
    val progress: Float = 0f,
    val path: String? = null,
    val artPath: String? = null,
    val bytes: Long = 0,
    val error: String? = null,
    /** YouTube's loudness figure, kept so normalization works offline. */
    val loudnessDb: Double? = null,
    val addedAt: Long = System.currentTimeMillis(),
    /** Identifies the worker allowed to publish updates, including after cancellation/retry. */
    val workId: String? = null,
    val source: String? = null,
    val bits: Int? = null,
    val sampleRate: Int? = null,
    /** The copy in the Music folder, when Export compatible downloads made one. */
    val exportUri: String? = null,
    /** Keep the requested quality across Wi-Fi waits and process restarts; never persist signed URLs. */
    val preferLossless: Boolean = false,
    val preferredRenditionKey: String? = null,
    /** Owned by the smart-download budget until explicitly saved by the listener. */
    val smartDownload: Boolean = false,
    /** The add-on file's codec ("flac", "alac"…); older and YouTube downloads go by the file's extension. */
    val codec: String? = null,
    /** The add-on rendition the file came from (see ExternalStreams.keyFor): its stream is this same recording. */
    val renditionKey: String? = null,
    /** The file's own loudness and true peak, measured on all of it; null until it's measured. */
    val measured: MeasuredLoudness? = null,
    /** Whether the file is YouTube's own stream; null for downloads saved before it was recorded (see [isYouTubeFile]). */
    val fromYouTube: Boolean? = null,
    /** A lossless copy being fetched to replace this one; this file stays and plays until it's in. */
    val upgrade: DownloadUpgrade? = null,
    /** Times the job waited for Wi-Fi: not failures, so they don't use up its retries. */
    val networkWaits: Int = 0,
    /** The last FLAC search for this song found none: no stream would beat the file while it holds. */
    val losslessMiss: LosslessMiss? = null,
    /** Missing catalogue duration. Null until probed, zero when the file gave no usable length. */
    val fileDurationMs: Long? = null,
)

/**
 * The downloaded file's own loudness, measured on all of it the BS.1770 way: integrated
 * loudness in LUFS and true peak in dBTP. It belongs to the file of [bytes] bytes that
 * [method] measured; a replaced file, or a better method, measures again. [method] defaults to
 * 0, not [METHOD]: a default isn't written to the saved file, and read back it would pass for
 * whatever method is current then, so a better method would never measure again.
 */
@Serializable
data class MeasuredLoudness(val lufs: Double, val truePeakDb: Double, val bytes: Long, val method: Int = 0) {
    companion object {
        /**
         * 2: whole file, K-weighted and gated, true peak oversampled to 176.4 kHz or more, mono
         * counted as dual mono (see LoudnessMeter). 1 measured mono as one channel, 3 dB quiet.
         */
        const val METHOD = 2
    }
}

/** A FLAC search that found no matching recording, [at] wall-clock time, with the add-ons then on. */
@Serializable
data class LosslessMiss(val at: Long, val addons: String)

/** "Download again in lossless" under way for a finished download. */
@Serializable
data class DownloadUpgrade(val workId: String, val progress: Float = 0f)

/**
 * Songs saved for offline listening. Files live in app storage
 * (files/downloads), so they're private to the app and go away with it.
 * Each download is a WorkManager job, so it continues after the app is
 * closed and waits for Wi-Fi when that setting is on. Playback picks the
 * file up by video id; see [com.opentune.playback.trackUri].
 */
object Downloads {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), DownloadEntry.serializer())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var dir: File? = null

    private val _entries = MutableStateFlow<Map<String, DownloadEntry>>(emptyMap())
    val entries: StateFlow<Map<String, DownloadEntry>> = _entries.asStateFlow()

    /**
     * One song's entry, changing only when that song's does. A song row
     * watches this rather than [entries], which changes every 256 KB of any
     * download in progress.
     */
    fun entry(videoId: String): Flow<DownloadEntry?> = _entries.map { it[videoId] }.distinctUntilChanged()

    /**
     * [entries] without the progress of downloads under way: it changes when a song is added, done,
     * failed or removed, not twice a second for each one coming in. For pages that sort and group
     * them all.
     */
    val settled: Flow<Map<String, DownloadEntry>> = _entries.map(::persisted).distinctUntilChanged().flowOn(Dispatchers.Default)

    /** What [entry] holds right now, to start from. */
    fun entryNow(videoId: String): DownloadEntry? = _entries.value[videoId]

    // Pending and finished rows share the same owner. Only rebuild when membership or
    // metadata changes. Progress and state are read from the current entries on each lookup.
    private val copies = MutableStateFlow(DownloadCopies())
    private val watchingCopies = java.util.concurrent.atomic.AtomicBoolean()
    private fun watchCopies() {
        if (!watchingCopies.compareAndSet(false, true)) return
        scope.launch {
            _entries.map { rows -> rows.values.map { it.song to it.fileDurationMs } }
                .distinctUntilChanged().collect { songs ->
                    copies.value = DownloadCopies().apply { songs.forEach { (song, ms) -> add(song, ms) } }
                }
        }
    }

    fun copyOf(song: Song): DownloadEntry? = find(SongRef.of(song), _entries.value, copies.value)

    /** By what the songs say of themselves, or else as a downloaded list noted it. */
    private fun find(song: SongRef, rows: Map<String, DownloadEntry>, index: DownloadCopies): DownloadEntry? =
        index.find(song, rows).let { found -> if (found?.state == DownloadState.DONE) found else noted(song.videoId, rows) ?: found }

    /** A finished download some list noted as [id]'s, under the recording's other ID. */
    private fun noted(id: String, rows: Map<String, DownloadEntry>): DownloadEntry? =
        DownloadedLists.lists.value.firstNotNullOfOrNull { list -> list.copies[id]?.let(rows::get)?.takeIf { it.state == DownloadState.DONE } }

    fun entry(song: Song): Flow<DownloadEntry?> {
        val ref = SongRef.of(song)
        return kotlinx.coroutines.flow.combine(_entries, copies, DownloadedLists.lists) { rows, index, _ -> find(ref, rows, index) }
            .distinctUntilChanged()
    }

    // The queue may be restored before the downloads have loaded, or before a file finishes.
    // Remember the request, not the current owner. Refresh on transition for long queues.
    private val requested = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, SongRef>(512, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SongRef>?) = size > 512
        }
    )
    internal fun rememberCopy(song: Song) {
        requested[song.videoId] = SongRef.of(song)
    }

    internal fun playbackEntry(id: String): DownloadEntry? {
        val rows = _entries.value
        val exact = rows[id]
        if (exact?.state == DownloadState.DONE) return exact
        return requested[id]?.let { copies.value.find(it, rows) }?.takeIf { it.state == DownloadState.DONE }
            ?: noted(id, rows) ?: exact
    }

    fun playlistCounts(playlists: List<com.opentune.data.library.LocalPlaylist>): Flow<Map<String, Int>> =
        kotlinx.coroutines.flow.combine(done, copies) { finished, index ->
            val rows = finished.associateBy { it.song.videoId }
            playlists.associate { list -> list.id to list.songs.count { index.find(it, rows) != null } }
        }.distinctUntilChanged().onEach { lastPlaylistCounts = it }.flowOn(Dispatchers.Default)

    /** The last of [playlistCounts], for a page opened again to start from. */
    @Volatile var lastPlaylistCounts: Map<String, Int> = emptyMap()
        private set

    /** Finished downloads; progress on others leaves it alone. */
    val done: Flow<List<DownloadEntry>> = _entries.map(::finished).distinctUntilChanged().flowOn(Dispatchers.Default)

    private val _ready = MutableStateFlow(false)
    /** Whether the downloads kept on the phone have been read yet: before that, none listed means not read, not none. */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    /** What [done] holds right now, to start from without a blank first frame. */
    fun doneNow(): List<DownloadEntry> = finished(_entries.value)

    private fun finished(m: Map<String, DownloadEntry>) = m.values.filter { it.state == DownloadState.DONE }

    @OptIn(FlowPreview::class)
    fun init(context: Context) {
        val d = File(context.filesDir, "downloads").apply { mkdirs() }
        dir = d
        val f = com.opentune.data.SavedFile(File(d, "index.json"), "Downloads").also { saved = it }
        // An index that won't read is kept aside: saved over empty, every download would be forgotten.
        val read = f.read(emptyMap()) { json.decodeFromString(serializer, it) }
            // A download interrupted by the process dying is picked up again by
            // WorkManager; until then it is simply queued.
            .mapValues { (_, e) -> if (e.state == DownloadState.DOWNLOADING) e.copy(state = DownloadState.QUEUED) else e }
        // Their covers first (checked: an old download's art can be a login page), so the first
        // rows drawn with the downloads find them.
        runCatching { setCovers(coversOf(read.values)) }
        copies.value = DownloadCopies(read.values)
        _entries.value = read
        watchCopies()
        _ready.value = true
        watchCovers()
        applyArtistLines(com.opentune.data.library.LibraryStore.artistLines())
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            _entries.drop(1)
                .map(::persisted)
                .distinctUntilChanged()
                .onEach { f.dirty = true }
                .debounce(500)
                .collect { map ->
                    runCatching { f.write(json.encodeToString(serializer, map)) }
                }
        }
        watchNetwork(context.applicationContext)
        val app = context.applicationContext
        // Only entries loaded from disk are WorkManager's leftovers to reconcile: a song queued
        // right after startup is already owned by [pumpQueue] and must not be disturbed.
        val resumeFrom = _entries.value
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { rescheduleOrphans(app, resumeFrom) } }
        scope.launch { fillMissingDurations(resumeFrom.values) }
        measureBacklog(app)
    }

    private var saved: com.opentune.data.SavedFile? = null

    internal fun fileDuration(song: SongRef, file: File): Long? {
        if (DownloadCopies.duration(song.durationText) != null) return null
        if (!file.isFile) return null
        return lengthOf(file) ?: 0L
    }

    /** Throws when [file], from another source than YouTube, holds only a preview of [song]. */
    internal fun checkWhole(song: SongRef, file: File) {
        val length = lengthOf(file) ?: return
        if (com.opentune.playback.CutShort.isPreview(song.durationText.durationMillis(), length)) {
            file.delete()
            throw IOException("only a preview, ${length / 1000} s long")
        }
    }

    private fun lengthOf(file: File): Long? =
        runCatching {
            val reader = android.media.MediaMetadataRetriever()
            try {
                reader.setDataSource(file.path)
                reader.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.takeIf { it > 0L }
            } finally {
                reader.release()
            }
        }.getOrNull()

    internal suspend fun fillMissingDurations(rows: Collection<DownloadEntry>) {
        // Probe outside the atomic update. A concurrent removal, retry or upgrade owns its own file.
        for (batch in rows.chunked(32)) {
            val learned = batch.mapNotNull { row ->
                if (row.state != DownloadState.DONE || row.fileDurationMs != null || row.path == null) return@mapNotNull null
                kotlinx.coroutines.yield()
                fileDuration(row.song, File(row.path))?.let { row to it }
            }
            if (learned.isEmpty()) continue
            _entries.update { current ->
                val next = current.toMutableMap()
                for ((old, ms) in learned) {
                    val id = old.song.videoId
                    val row = current[id] ?: continue
                    if (row.state == DownloadState.DONE && row.path == old.path && row.bytes == old.bytes &&
                        row.workId == old.workId && row.fileDurationMs == null) next[id] = row.copy(fileDurationMs = ms)
                }
                next
            }
        }
    }

    /**
     * Progress ticks aren't worth saving: it is only a display until the file is in, and writing
     * a 1,650-song index twice a second while a playlist downloads was heavy on the phone.
     */
    private fun persisted(m: Map<String, DownloadEntry>): Map<String, DownloadEntry> =
        m.mapValues { (_, e) ->
            val up = e.upgrade
            if (e.progress == 0f && (up == null || up.progress == 0f)) e
            else e.copy(progress = 0f, upgrade = up?.copy(progress = 0f))
        }

    /** Saves at once a change still waiting for its save. */
    fun flush() {
        saved?.flushIfDirty { json.encodeToString(serializer, persisted(_entries.value)) }
    }

    /** Widens stored credits from the library's fullest known lines, under the same rule as everywhere. */
    fun applyArtistLines(lines: Map<String, String>) {
        if (lines.isEmpty() || _entries.value.isEmpty()) return
        // Atomic, as every other writer: download workers write progress and state meanwhile,
        // and a plain read-then-write here put back a finished download as still downloading.
        _entries.update { entries ->
            var changed = false
            val next = entries.mapValues { (_, e) ->
                val wider = com.opentune.data.model.fullerArtist(e.song.artist, lines[e.song.videoId])
                if (wider != null && wider != e.song.artist) { changed = true; e.copy(song = e.song.copy(artist = wider)) } else e
            }
            if (changed) next else entries
        }
    }

    /** The finished file for [song], under its other ID too. */
    fun fileFor(song: Song): File? = fileFor(song.videoId) ?: copyOf(song)?.let { fileFor(it.song.videoId) }

    /** The finished file for [videoId], if it's been downloaded and is still there. */
    fun fileFor(videoId: String): File? {
        val e = playbackEntry(videoId) ?: return null
        if (e.state != DownloadState.DONE) return null
        return e.path?.let(::File)?.takeIf { it.isFile && it.length() > 0 }
    }

    /**
     * The file to play for [videoId] right now: always offline, online as "Stream downloaded
     * songs" says, and with "Prefer the download when it's as good" whenever no stream beats it.
     */
    fun playableFile(videoId: String): File? {
        val file = fileFor(videoId) ?: return null
        val entry = playbackEntry(videoId) ?: return null
        val settings = AppSettings.playback.value
        val online = AppSettings.isOnline()
        val streamBetter = online && settings.streamDownloadsOnlyIfBetter &&
                DownloadedCopy.streamBeatsFile(DownloadedCopy.fileKbps(entry, entry.fileDurationMs ?: DownloadedCopy.durationMs(entry.song.durationText)), bestStreamKbps(videoId))
        return file.takeIf {
            DownloadedCopy.playsFile(settings.downloadedPlayback, online, metered = online && AppSettings.onMeteredNetwork(),
                onlyIfBetter = settings.streamDownloadsOnlyIfBetter, streamBetter = streamBetter)
        }
    }

    /**
     * The best quality streaming could give [videoId] here and now: a FLAC already found
     * for it, a lossless add-on's or JioSaavn's when those are on for this network, or
     * YouTube's own up to the quality set for it.
     */
    private fun bestStreamKbps(videoId: String): Int {
        val youtube = minOf(AppSettings.effectiveAudioQuality.maxKbps, DownloadedCopy.YOUTUBE_KBPS)
        val known = com.opentune.data.lossless.ExternalStreams.cached(videoId)?.let {
            if (it.lossless) DownloadedCopy.losslessKbps(it.bits, it.sampleRate) else it.kbps ?: 320
        }
        // A FLAC search that recently found nothing, with the same add-ons on, isn't counted on.
        val noFlac = DownloadedCopy.missHolds(playbackEntry(videoId)?.losslessMiss, System.currentTimeMillis(), DownloadedCopy.addonSet())
        val possible = when {
            com.opentune.data.lossless.ExternalStreams.allowed(true, playing = false) && !noFlac -> DownloadedCopy.CD_KBPS
            com.opentune.data.lossless.ExternalStreams.allowed(false, playing = false) -> 320
            else -> youtube
        }
        return maxOf(known ?: 0, possible, youtube)
    }

    fun artFor(videoId: String): File? =
        playbackEntry(videoId)?.takeIf { it.state == DownloadState.DONE }?.artPath?.let(::File)?.takeIf { it.exists() }

    /**
     * A finished download's own cover for the artwork address [url], asked for at any size: a
     * list or page then shows offline the art the player does. Null when no download has it, or
     * its file has gone (the address then goes to the network as before). Asked for every picture
     * drawn, on the main thread: a lookup and a file check (see [watchCovers]).
     */
    fun artForArtwork(url: String): String? =
        url.artworkAt(PLAYER_ART_PX)?.let { covers[it] }?.takeIf { it.isFile }?.toURI()?.toString()

    /** Each finished download's cover address, at the size its art was saved, to that art's file. */
    @Volatile private var covers: Map<String, File> = emptyMap()
    /** How many times [covers] has been built, for tests to wait on. */
    private val coversBuilds = java.util.concurrent.atomic.AtomicLong()
    internal val coversBuilt: Long get() = coversBuilds.get()
    private val watchingCovers = java.util.concurrent.atomic.AtomicBoolean(false)

    /**
     * Keeps [covers] in step with the finished downloads, off the main thread, whenever they
     * change; a download's progress leaves it be. ([init] built the first one.)
     */
    private fun watchCovers() {
        if (!watchingCovers.compareAndSet(false, true)) return
        scope.launch {
            _entries.map { m -> m.values.filter { it.state == DownloadState.DONE && it.artPath != null } }
                .distinctUntilChanged { a, b ->
                    a.size == b.size && a.indices.all { i -> a[i].artPath == b[i].artPath && a[i].song.thumbnailUrl == b[i].song.thumbnailUrl }
                }
                .collect { finished ->
                    // A failed build keeps the last one rather than stopping, or taking the app down.
                    runCatching { coversOf(finished) }.onSuccess(::setCovers)
                        .onFailure { Log.w(TAG, "Couldn't index downloaded covers", it) }
                }
        }
    }

    private fun setCovers(index: Map<String, File>) {
        covers = index
        coversBuilds.incrementAndGet()
    }

    /**
     * Each finished download's cover address, at the size its art was saved, to that art's
     * file. Only a file that is a picture counts (an art fetch could have kept a login page),
     * and of the downloads sharing a cover (an album's songs), the first whose file is.
     */
    internal fun coversOf(entries: Collection<DownloadEntry>): Map<String, File> = buildMap {
        for (e in entries) {
            if (e.state != DownloadState.DONE) continue
            val art = e.artPath?.let(::File) ?: continue
            val key = e.song.thumbnailUrl.artworkAt(PLAYER_ART_PX) ?: continue
            if (key in this || !pictureChecked(art)) continue
            put(key, art)
        }
    }

    /**
     * Whether a file is a picture: it starts as an image does (JPEG, PNG, GIF, WebP, BMP, an
     * AVIF or HEIF container, or SVG). Anything else, a captive portal's login page above all,
     * isn't a cover. An unreadable file isn't either.
     */
    internal var isPicture: (File) -> Boolean = { f ->
        runCatching { f.inputStream().use { input -> ByteArray(256).let { it.copyOf(input.read(it).coerceAtLeast(0)) } } }
            .getOrNull()?.let(::looksLikeImage) == true
    }

    internal fun looksLikeImage(head: ByteArray): Boolean {
        fun at(i: Int, text: String) = head.size >= i + text.length && text.indices.all { head[i + it] == text[it].code.toByte() }
        fun bytes(vararg b: Int) = head.size >= b.size && b.indices.all { head[it] == b[it].toByte() }
        if (bytes(0xFF, 0xD8, 0xFF) || bytes(0x89, 'P'.code, 'N'.code, 'G'.code) || at(0, "GIF8") || at(0, "BM")) return true
        if (at(0, "RIFF") && at(8, "WEBP")) return true
        // An AVIF or HEIF container, not any ISO media file (an M4A is one too).
        if (at(4, "ftyp") && listOf("avif", "avis", "heic", "heix", "heim", "heis", "mif1", "msf1").any { at(8, it) }) return true
        // SVG: text, perhaps after a byte order mark, an XML declaration or a comment, with <svg
        // early on, and no sign of a web page around it.
        val text = String(head, Charsets.UTF_8).lowercase()
        return "<svg" in text && listOf("<!doctype html", "<html", "<head", "<body", "<meta").none { it in text }
    }

    /** Each file's [isPicture] verdict, for the version of it (its time and length) it was given for. */
    private val pictures = java.util.concurrent.ConcurrentHashMap<String, Triple<Long, Long, Boolean>>()

    private fun pictureChecked(f: File): Boolean {
        if (!f.isFile) return false
        val at = f.lastModified()
        val length = f.length()
        pictures[f.path]?.takeIf { it.first == at && it.second == length }?.let { return it.third }
        if (pictures.size > MAX_PICTURE_VERDICTS) pictures.clear()
        return runCatching { isPicture(f) }.getOrDefault(false).also { pictures[f.path] = Triple(at, length, it) }
    }

    private const val MAX_PICTURE_VERDICTS = 20_000

    /** What [videoId]'s finished download knows of its own loudness, for playback to match it to what plays. */
    internal fun downloadedLoudness(videoId: String): com.opentune.playback.DownloadedLoudness? =
        playbackEntry(videoId)?.takeIf { it.state == DownloadState.DONE }?.let {
            val measured = it.currentMeasurement()
            com.opentune.playback.DownloadedLoudness(
                path = it.path, db = it.loudnessDb,
                fromYouTube = it.isYouTubeFile,
                renditionKey = it.renditionKey, provider = it.source, codec = it.codec,
                measuredDb = measured?.let { m -> m.lufs - com.opentune.playback.LoudnessCheck.REFERENCE_LUFS },
                truePeakDb = measured?.truePeakDb,
            )
        }

    /** The measurement of the file [this] holds now: none for a file it wasn't taken on, or by an older method. */
    private fun DownloadEntry.currentMeasurement(): MeasuredLoudness? =
        measured?.takeIf { it.bytes == bytes && it.method == MeasuredLoudness.METHOD }

    /** The ReplayGain tags for [entry]'s file: its own measurement's, else the figure it was saved with. */
    internal fun trackGain(entry: DownloadEntry): TrackGain? = TrackGain.of(entry.currentMeasurement(), entry.loudnessDb)

    /**
     * Files that wouldn't decode for measuring, by path and size, and when: not tried again for
     * a while (a decoder short of resources fails in passing too), or until the file changes.
     */
    private val unmeasurable = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Measures [videoId]'s finished file if it has no current measurement, one file at a time,
     * and keeps the figure only if the entry still holds that same file when it's done: a
     * download replaced or removed meanwhile throws it away. True when the file has a current
     * figure once it's done: one kept now, or one already there, perhaps measured by another
     * caller (the song after, the background) while this one waited for the lock.
     */
    suspend fun measureLoudness(videoId: String, urgent: Boolean = true): Boolean = com.opentune.playback.SpectralDecoder.measuringTurn(urgent) turn@{
        val found = _entries.value[videoId]?.takeIf { it.state == DownloadState.DONE } ?: return@turn false
        if (found.currentMeasurement() != null) return@turn true
        // Hours of a book decoded for one figure; and with only its short chapters levelled, the volume would jump between them.
        if (spokenDownload(videoId)) return@turn false
        val entry = found
        val path = entry.path ?: return@turn false
        val file = File(path).takeIf { it.isFile && it.length() == entry.bytes } ?: return@turn false
        val attempt = "$path:${entry.bytes}"
        if (unmeasurable[attempt]?.let { android.os.SystemClock.elapsedRealtime() - it < UNMEASURABLE_RETRY_MS } == true) return@turn false
        val result = com.opentune.playback.SpectralDecoder.measure(file)
        if (result == null) {
            // Cancelled isn't unmeasurable: a skipped song's file is measured another time.
            if (kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]?.isActive != false) unmeasurable[attempt] = android.os.SystemClock.elapsedRealtime()
            return@turn false
        }
        var kept = false
        _entries.update { entries ->
            kept = false
            val now = entries[videoId]
            if (now == null || now.state != DownloadState.DONE || now.path != path || now.bytes != entry.bytes) entries
            else {
                kept = true
                val fromYouTube = now.isYouTubeFile
                entries + (videoId to now.copy(
                    measured = MeasuredLoudness(result.integratedLufs, result.truePeakDb, now.bytes, MeasuredLoudness.METHOD),
                    // A file not from YouTube goes by its own figure everywhere, its exported tag too.
                    loudnessDb = if (fromYouTube) now.loudnessDb else result.integratedLufs - com.opentune.playback.LoudnessCheck.REFERENCE_LUFS,
                ))
            }
        }
        kept
    }

    private val waiting = LinkedHashSet<String>()
    private var draining: kotlinx.coroutines.Job? = null

    /**
     * Measures [videoId]'s file in the background, when [backgroundMeasuring] allows. Waiting
     * files queue here and step aside for the song playing (see SpectralDecoder.measuringTurn),
     * so it waits for one file at most, never for a whole playlist's worth. The song playing and the one after it don't
     * wait for this: playback measures them itself.
     */
    fun measureSoon(videoId: String) {
        synchronized(waiting) {
            waiting += videoId
            if (draining?.isActive == true) return
            draining = scope.launch {
                while (true) {
                    while (!backgroundMeasuring()) kotlinx.coroutines.delay(BACKGROUND_WAIT_MS)
                    val next = synchronized(waiting) {
                        waiting.firstOrNull()?.also(waiting::remove) ?: run { draining = null; null }
                    } ?: break
                    measureLoudness(next, urgent = false)
                    kotlinx.coroutines.delay(BACKGROUND_GAP_MS)
                }
            }
        }
    }

    private var power: android.os.PowerManager? = null
    private var battery: android.os.BatteryManager? = null
    private var audio: android.media.AudioManager? = null
    private var measuringIn: Context? = null

    /**
     * Whether files may be measured in the background: only with levelling on, and only while
     * the phone charges outside battery saver, cool and with nothing playing: decoding on top of
     * charging and playing made it hot. Each is a whole file decoded, and a playlist's
     * downloads, or a library kept from before, are hundreds of them.
     */
    internal fun backgroundMeasuring(
        levelling: Boolean = AppSettings.playback.value.loudnessNormalization,
        charging: Boolean = battery?.isCharging == true,
        saver: Boolean = power?.isPowerSaveMode == true,
        playing: Boolean = com.opentune.playback.SongFirst.playing || audio?.isMusicActive == true,
        warm: Boolean = batteryWarm(),
    ): Boolean = levelling && charging && !saver && !playing && !warm

    /** Where Android won't say how warm the battery is, it counts as warm: measuring can wait, and must not close the app. */
    private fun batteryWarm(): Boolean = runCatching {
        (measuringIn?.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
            ?.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) >= WARM_TENTHS_C
    }.getOrDefault(true)

    /**
     * Measures the downloads kept before measuring began, newest first and one at a time, when
     * [backgroundMeasuring] allows: a big library is hours of decoding. Songs played meanwhile,
     * and the song after each, are measured as they come up anyway.
     */
    private fun measureBacklog(context: Context): kotlinx.coroutines.Job {
        power = context.getSystemService(android.os.PowerManager::class.java)
        battery = context.getSystemService(android.os.BatteryManager::class.java)
        audio = context.getSystemService(android.media.AudioManager::class.java)
        measuringIn = context.applicationContext
        return scope.launch { measureOlder() }
    }

    private suspend fun measureOlder() {
        kotlinx.coroutines.delay(BACKGROUND_WAIT_MS)
        val ids = _entries.value.values.filter { it.state == DownloadState.DONE && it.currentMeasurement() == null }
            .sortedByDescending { it.addedAt }.map { it.song.videoId }
        for (id in ids) {
            while (!backgroundMeasuring()) kotlinx.coroutines.delay(BACKGROUND_WAIT_MS)
            measureLoudness(id, urgent = false)
            kotlinx.coroutines.delay(BACKGROUND_GAP_MS)
        }
    }

    /** Where a downloaded song's lyrics are kept, if it's downloaded. */
    fun lyricsFileFor(videoId: String): File? {
        if (spokenDownload(videoId)) return null
        val entry = playbackEntry(videoId)?.takeIf { it.state == DownloadState.DONE } ?: return null
        val root = dir ?: return null
        val id = entry.song.videoId
        val folder = entry.workId?.let { File(root, "$id.$it") } ?: root
        return File(folder, "$id.lyrics.json")
    }

    @Synchronized
    fun enqueue(context: Context, song: Song) = enqueueAll(context, listOf(song))

    /**
     * Queues many songs in one state change ("Download all"). Only a small window is handed to
     * WorkManager: a 1,650-song playlist used to create 1,650 expedited jobs at once, which made
     * WorkManager start hundreds of foreground workers and left the app unusable. Each finished
     * job releases a slot for the next waiting song (see [pumpQueue]).
     */
    @Synchronized
    fun enqueueAll(context: Context, songs: List<Song>) {
        val app = context.applicationContext
        // Build the new rows first; the expensive lookups don't need to be repeated if a
        // worker advances one of the entries while the update decides what to merge.
        val additions = LinkedHashMap<String, DownloadEntry>()
        for (song in songs) {
            if (!downloadable(song.videoId) || song.videoId in additions) continue
            // A device with its own rules (the watch) never asks for lossless.
            val preferred = if (DownloadRules.device != null || spokenDownload(song.videoId)) null else com.opentune.data.lossless.ExternalStreams.downloadPreference(song.videoId)
            additions[song.videoId] = DownloadEntry(
                SongRef.of(song),
                workId = null,
                preferLossless = preferred != null,
                preferredRenditionKey = preferred?.key,
            )
        }
        if (additions.isEmpty()) return
        val cancel = mutableListOf<String>()
        var changed = false
        // Apply against the latest map atomically: a worker may finish or fail a song while a
        // big playlist is being prepared, and that update must never be overwritten.
        _entries.update { current ->
            cancel.clear()
            changed = false
            val next = current.toMutableMap()
            // Include pending work and earlier additions in this very batch, even before the
            // background index sees a completion. A smart promotion keeps the owner's metadata.
            val index = DownloadCopies(current.values)
            for ((requested, addition) in additions) {
                val existing = index.find(addition.song, next)
                val id = existing?.song?.videoId ?: requested
                // An explicit download keeps this copy permanently, outside the smart budget.
                if (existing?.smartDownload == true) {
                    if (existing.state == DownloadState.DONE) {
                        next[id] = existing.copy(smartDownload = false)
                        changed = true
                        continue
                    }
                    if (existing.state == DownloadState.DOWNLOADING) {
                        next[id] = existing.copy(smartDownload = false)
                        changed = true
                        continue
                    }
                    if (existing.state == DownloadState.QUEUED) existing.workId?.let { cancel += it }
                }
                if (existing?.state == DownloadState.DONE || existing?.state == DownloadState.DOWNLOADING ||
                    (existing?.state == DownloadState.QUEUED && !existing.smartDownload)) continue
                // A promoted queued copy uses the listener's manual-download constraints.
                val owner = existing?.song?.takeIf { id != requested } ?: addition.song
                if (existing?.song != owner) index.add(owner)
                next[id] = addition.copy(
                    song = owner,
                    preferLossless = addition.preferLossless || existing?.preferLossless == true,
                    // A stream picked for the other ID isn't found under this one.
                    preferredRenditionKey = addition.preferredRenditionKey?.takeIf { id == requested } ?: existing?.preferredRenditionKey,
                )
                changed = true
            }
            if (changed) next else current
        }
        if (!changed) return
        val manager = runCatching { WorkManager.getInstance(app) }.getOrNull()
        cancel.forEach { id ->
            runCatching { java.util.UUID.fromString(id) }.getOrNull()?.let { manager?.cancelWorkById(it) }
        }
        pumpQueue(app)
    }

    @Synchronized
    internal fun enqueueSmart(context: Context, song: Song) {
        if (!com.opentune.data.isYouTubeId(song.videoId)) return
        val rows = _entries.value
        // Here already, as most of up to 500 are each time: no need to read every download's title to know.
        if (rows[song.videoId]?.let { !it.smartDownload || it.state != DownloadState.FAILED } == true) return
        // Not the index kept in the background: the song queued just before this one may not be in it yet.
        val existing = DownloadCopies(rows.values).find(SongRef.of(song), rows)
        if (existing != null && (!existing.smartDownload || existing.state != DownloadState.FAILED)) return
        if (!AppSettings.library.value.smartDownloads) return
        if (existing == null && _entries.value.values.count { it.smartDownload } >= AppSettings.library.value.smartDownloadLimit.coerceIn(10, 500)) return
        val preferred = com.opentune.data.lossless.ExternalStreams.downloadPreference(song.videoId)
        put(song.videoId) {
            DownloadEntry(SongRef.of(song), workId = null, preferLossless = preferred != null || existing?.preferLossless == true,
                preferredRenditionKey = preferred?.key ?: existing?.preferredRenditionKey, smartDownload = true)
        }
        pumpQueue(context.applicationContext)
    }

    /**
     * Fetches [videoId] again from a lossless add-on, keeping the finished copy, which
     * plays and stays listed until the new file is in. With no lossless file to be had
     * the old copy is simply kept. False when there's nothing to replace.
     */
    @Synchronized
    fun downloadAgainLossless(context: Context, videoId: String): Boolean {
        if (spokenDownload(videoId)) return false
        val e = _entries.value[videoId]?.takeIf { it.state == DownloadState.DONE && it.upgrade == null } ?: return false
        launchUpgrade(context.applicationContext, e)
        return true
    }

    /** Songs handed to WorkManager at once; a playlist's rest waits in the queue until a slot frees. */
    internal const val MAX_ACTIVE = 6

    private fun request(context: Context, song: SongRef, smart: Boolean, upgrading: Boolean = false): OneTimeWorkRequest {
        val wifiOnly = smart || AppSettings.library.value.downloadWifiOnly
        // Behind a VPN that calls itself metered Android's "unmetered" never comes, even on
        // Wi-Fi: the job waits for any connection and the worker checks for Wi-Fi itself.
        val network = when {
            // The device decides itself which network is fit (see DownloadRules); the worker checks.
            DownloadRules.device != null -> NetworkType.CONNECTED
            !wifiOnly -> NetworkType.CONNECTED
            context.getSystemService(android.net.ConnectivityManager::class.java)
                ?.let(::anyConnectionWifi) == true -> NetworkType.CONNECTED
            else -> NetworkType.UNMETERED
        }
        return OneTimeWorkRequestBuilder<DownloadWorker>()
            .setInputData(when {
                spokenDownload(song.videoId) -> workDataOf(DownloadWorker.KEY_SPOKEN to true)
                upgrading -> workDataOf(DownloadWorker.KEY_ID to song.videoId, DownloadWorker.KEY_UPGRADE to true)
                else -> workDataOf(DownloadWorker.KEY_ID to song.videoId)
            })
            .setConstraints(Constraints.Builder().setRequiredNetworkType(network)
                .setRequiresBatteryNotLow(smart).setRequiresStorageNotLow(true).build())
            // Started straight away rather than whenever Android next runs background work,
            // which on a phone saving battery could be a long while; past the quota it's ordinary work.
            .apply { if (smart) addTag(SmartDownloads.TAG) else setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST) }
            .setBackoffCriteria(androidx.work.BackoffPolicy.EXPONENTIAL, 15, java.util.concurrent.TimeUnit.SECONDS)
            .addTag(TAG)
            .build()
    }

    @Synchronized
    private fun launchUpgrade(context: Context, entry: DownloadEntry) {
        val current = _entries.value[entry.song.videoId] ?: return
        if (current.state != DownloadState.DONE || (current.upgrade != null && current.upgrade.workId != entry.upgrade?.workId)) return
        val request = request(context, entry.song, smart = false, upgrading = true)
        // A re-download keeps the finished copy listed; asked for by name, it's the listener's, outside the smart budget.
        put(entry.song.videoId) { (it ?: current).copy(upgrade = DownloadUpgrade(request.id.toString()), smartDownload = false) }
        WorkManager.getInstance(context).enqueueUniqueWork(workName(entry.song.videoId), ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * Hands waiting songs to WorkManager while fewer than [MAX_ACTIVE] jobs are out. Manual
     * downloads go before smart ones, and each in the order it joined the queue.
     */
    @Synchronized
    private fun pumpQueue(context: Context) {
        val app = context.applicationContext
        val manager = runCatching { WorkManager.getInstance(app) }.getOrNull() ?: return
        val entries = _entries.value
        fun scheduled(e: DownloadEntry) = (e.state == DownloadState.QUEUED || e.state == DownloadState.DOWNLOADING) && e.workId != null
        // Manual and smart downloads each get their own window: smart jobs can sit waiting
        // for Wi-Fi or battery without stopping a song the listener just asked for.
        var manualSlots = MAX_ACTIVE - entries.values.count { !it.smartDownload && (scheduled(it) || (it.state == DownloadState.DONE && it.upgrade != null)) }
        var smartSlots = MAX_ACTIVE - entries.values.count { it.smartDownload && scheduled(it) }
        if (manualSlots <= 0 && smartSlots <= 0) return
        val ready = entries.values
            .filter { it.state == DownloadState.QUEUED && it.workId == null }
            .sortedWith(compareBy({ it.smartDownload }, { it.addedAt }))
        for (entry in ready) {
            val slots = if (entry.smartDownload) smartSlots else manualSlots
            if (slots <= 0) continue
            if (_entries.value[entry.song.videoId]?.let { it.state == DownloadState.QUEUED && it.workId == null } != true) continue
            val request = request(app, entry.song, entry.smartDownload)
            put(entry.song.videoId) {
                (it ?: entry).copy(workId = request.id.toString(), state = DownloadState.QUEUED,
                    progress = 0f, error = null, networkWaits = 0)
            }
            manager.enqueueUniqueWork(workName(entry.song.videoId), ExistingWorkPolicy.REPLACE, request)
            if (entry.smartDownload) smartSlots-- else manualSlots--
        }
    }

    private val finishes = AtomicInteger(0)

    /** Called when a worker finishes (or fails before entering its body) so the next queued song starts. */
    internal fun refill(context: Context) {
        val app = context.applicationContext
        // Completed WorkManager rows would otherwise pile up over a long playlist.
        if (finishes.incrementAndGet() % 25 == 0) runCatching { WorkManager.getInstance(app).pruneWork() }
        pumpQueue(app)
    }

    /**
     * Schedules every waiting download again under the current settings: a
     * job keeps the network it was queued for, so turning "Wi-Fi only" off
     * left the songs already waiting still waiting for Wi-Fi.
     */
    @Synchronized
    fun requeueWaiting(context: Context) {
        val app = context.applicationContext
        val manager = runCatching { WorkManager.getInstance(app) }.getOrNull() ?: return
        val entries = _entries.value
        // Only jobs already handed to WorkManager keep the network they were queued for; the
        // rest wait in the queue (workId == null) and pick up the new settings when scheduled.
        entries.values.filter { it.state == DownloadState.QUEUED && it.workId != null }.forEach { entry ->
            if (_entries.value[entry.song.videoId]?.state == DownloadState.QUEUED) {
                val request = request(app, entry.song, entry.smartDownload)
                put(entry.song.videoId) {
                    (it ?: entry).copy(workId = request.id.toString(), progress = 0f, error = null, networkWaits = 0)
                }
                manager.enqueueUniqueWork(workName(entry.song.videoId), ExistingWorkPolicy.REPLACE, request)
            }
        }
        // Only re-downloads not started yet: scheduling one again replaces the running job,
        // which started a big FLAC over from nothing on every network change.
        entries.values.filter { it.state == DownloadState.DONE && it.upgrade != null && it.upgrade.progress == 0f }
            .forEach { entry -> if (_entries.value[entry.song.videoId]?.upgrade != null) launchUpgrade(app, entry) }
        pumpQueue(app)
    }

    /**
     * Downloads wait because only Wi-Fi is allowed and the phone is on mobile data. Wi-Fi under
     * a VPN counts as Wi-Fi, and so does Wi-Fi Android counts as metered (a hotspot, or one
     * marked metered): it used to say "Waiting for Wi-Fi" while on Wi-Fi.
     */
    fun waitingForWifi(context: Context): Boolean {
        DownloadRules.device?.let { return !it.networkReady() }
        if (!AppSettings.library.value.downloadWifiOnly) return false
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return false
        return !com.opentune.data.UnmeteredNetwork.onWifi(cm)
    }

    /**
     * On Wi-Fi that Android's "unmetered" (what WorkManager waits on) never covers: behind a
     * metered VPN, or on metered Wi-Fi. Wi-Fi-only jobs are then scheduled for any connection,
     * and the worker checks for Wi-Fi itself.
     */
    private fun anyConnectionWifi(cm: android.net.ConnectivityManager): Boolean =
        com.opentune.data.UnmeteredNetwork.behindMeteredVpn(cm) || com.opentune.data.UnmeteredNetwork.meteredWifi(cm)

    /**
     * Queued songs with no job behind them, scheduled again: a job lost to a backup restore
     * (the list comes back, WorkManager's jobs don't), or a worker that ended without a word.
     * They showed "Waiting" for ever, as nothing ran them and asking again did nothing.
     */
    private fun rescheduleOrphans(context: Context, loaded: Map<String, DownloadEntry>) {
        val app = context.applicationContext
        val wm = runCatching { WorkManager.getInstance(app) }.getOrNull() ?: return
        val liveStates = setOf(androidx.work.WorkInfo.State.ENQUEUED, androidx.work.WorkInfo.State.RUNNING, androidx.work.WorkInfo.State.BLOCKED)
        val live = runCatching {
            wm.getWorkInfosByTag(TAG).get()
                .filter { it.state in liveStates }
                .mapTo(HashSet()) { it.id.toString() }
        }.getOrNull()
        if (live == null) {
            // WorkManager couldn't be asked which jobs are alive: leave existing ownership alone,
            // but still hand out slots to songs that are just waiting in our queue.
            synchronized(this) { pumpQueue(app) }
            return
        }
        // Older versions scheduled every song in the playlist at once. Keep only the bounded
        // window alive and let the rest go back to the queue, so an update doesn't resume the storm.
        val scheduled = loaded.values.filter { e ->
            (e.state == DownloadState.QUEUED || e.state == DownloadState.DOWNLOADING) &&
                    e.workId != null && e.workId in live
        }
        val excess = scheduled.filter { !it.smartDownload }.sortedBy { it.addedAt }.drop(MAX_ACTIVE) +
                scheduled.filter { it.smartDownload }.sortedBy { it.addedAt }.drop(MAX_ACTIVE)
        excess.forEach { e ->
            e.workId?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }?.let(wm::cancelWorkById)
        }
        val excessIds = excess.mapTo(HashSet()) { it.song.videoId }
        _entries.update { map ->
            var changed = false
            val next = map.mapValues { (id, e) ->
                val old = loaded[id] ?: return@mapValues e
                // A row queued or replaced after startup owns its fresh job; leave it alone.
                if (old.state != DownloadState.QUEUED || old.workId != e.workId) return@mapValues e
                val queued = e.state == DownloadState.QUEUED
                val stale = e.workId != null && e.workId !in live
                if (queued && (id in excessIds || stale)) {
                    changed = true
                    e.copy(workId = null, progress = 0f, error = null)
                } else e
            }
            if (changed) next else map
        }
        // A lossless re-download interrupted by the process dying is picked up again too.
        loaded.values.filter { e ->
            e.state == DownloadState.DONE && e.upgrade != null && e.upgrade.workId !in live
        }.forEach { old ->
            val current = _entries.value[old.song.videoId]
            if (current?.state == DownloadState.DONE && current.upgrade?.workId == old.upgrade?.workId) {
                launchUpgrade(app, current)
            }
        }
        val pending = _entries.value.values.count { it.state == DownloadState.QUEUED && it.workId == null }
        if (pending > 0) android.util.Log.i(TAG, "Resuming $pending queued downloads (${scheduled.size - excess.size} already active)")
        runCatching { wm.pruneWork() }
        synchronized(this) { pumpQueue(app) }
    }

    /** Why a download sits waiting, as far as the app can tell. */
    enum class WaitReason { WIFI, STORAGE, RETRYING }

    /**
     * What [entry], queued, is waiting for: Wi-Fi, room on the phone (the job asks for storage
     * that isn't low, and Android holds it until there is), or another go after a failed try.
     * Null when it's simply next in line. Each used to show as plain "Waiting", which looked stuck.
     */
    fun waitReason(context: Context, entry: DownloadEntry): WaitReason? = when {
        waitingForWifi(context) -> WaitReason.WIFI
        context.filesDir.let { storageLow(it.totalSpace, it.usableSpace) } -> WaitReason.STORAGE
        entry.error != null -> WaitReason.RETRYING
        else -> null
    }

    /** Android's "storage low": under 5% free, at most 500 MB. */
    internal fun storageLow(total: Long, usable: Long): Boolean =
        total > 0 && usable < minOf(total / 20, 500L * 1024 * 1024)

    /** Whether the phone is behind a metered VPN on Wi-Fi, as of the last network change seen. */
    @Volatile private var behindVpn: Boolean? = null

    /**
     * Waiting downloads are scheduled for the network as it was: a VPN coming up or going
     * away on Wi-Fi changes which constraint lets them run, so they're scheduled again.
     */
    private fun watchNetwork(context: Context) {
        val cm = context.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        fun check() {
            val now = anyConnectionWifi(cm)
            val before = behindVpn
            behindVpn = now
            // On start only a VPN or metered Wi-Fi matters: jobs queued while the app was closed waited for "unmetered".
            if (now != before && (before != null || now)) {
                runCatching { requeueWaiting(context) }
                // The smart-download refresh keeps the network it was scheduled for too.
                runCatching { SmartDownloads.init(context) }
            }
        }
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) = check()
            override fun onCapabilitiesChanged(network: android.net.Network, caps: android.net.NetworkCapabilities) = check()
            override fun onLost(network: android.net.Network) = check()
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
    }

    fun remove(context: Context, song: Song) {
        copyOf(song)?.let { remove(context, it.song.videoId) }
    }

    fun remove(context: Context, videoId: String) = remove(context, videoId, onlyActive = false)

    internal fun removeSmart(context: Context, videoId: String, onlyPending: Boolean = false) =
        remove(context, videoId, onlyActive = false, onlySmart = true, onlyPending = onlyPending)

    @Synchronized
    private fun remove(context: Context, videoId: String, onlyActive: Boolean, onlySmart: Boolean = false,
                       onlyPending: Boolean = false, refill: Boolean = true) {
        // Withdraw ownership first: progress, failure and completion callbacks can
        // never resurrect the row while WorkManager stops its coroutine.
        // Recheck ownership in the atomic update: a manual save can promote an
        // entry after the smart worker takes its snapshot of cleanup candidates.
        fun eligible(entry: DownloadEntry?) = entry != null && (!onlySmart || entry.smartDownload) &&
                (!onlyPending || entry.state != DownloadState.DONE) &&
                (!onlyActive || entry.state == DownloadState.QUEUED || entry.state == DownloadState.DOWNLOADING)
        val entry = _entries.getAndUpdate { if (eligible(it[videoId])) it - videoId else it }[videoId]
            ?.takeIf { eligible(it) } ?: return
        discard(context, videoId, entry)
        val hadJob = ((entry.state == DownloadState.QUEUED || entry.state == DownloadState.DOWNLOADING) &&
                entry.workId != null) || entry.upgrade != null
        if (refill && hadJob) pumpQueue(context.applicationContext)
    }

    /** Stops [entry]'s work and deletes its files, once its row is gone. */
    private fun discard(context: Context, videoId: String, entry: DownloadEntry) {
        val manager = WorkManager.getInstance(context)
        val workId = entry.workId?.let { runCatching { java.util.UUID.fromString(it) }.getOrNull() }
        if (workId != null) manager.cancelWorkById(workId) else manager.cancelUniqueWork(workName(videoId))
        entry.upgrade?.let { runCatching { java.util.UUID.fromString(it.workId) }.getOrNull() }?.let(manager::cancelWorkById)
        val directory = dir
        scope.launch {
            entry.exportUri?.let { DownloadExport.unpublish(context, it) }
            entry.path?.let { File(it).delete() }
            entry.artPath?.let { File(it).delete() }
            directory?.let { d ->
                val key = downloadKey(videoId)
                entry.workId?.let { File(d, "$key.$it").deleteRecursively() }
                entry.upgrade?.let { File(d, "$key.${it.workId}").deleteRecursively() }
                File(d, "$key.part").delete()
                if (entry.workId == null) File(d, "$key.lyrics.json").delete()
            }
        }
    }

    /**
     * Copies every finished download not yet in the Music folder there, for
     * Export compatible downloads being turned on. The number copied, and the
     * number left out because their format can't go there (older Opus downloads).
     */
    suspend fun exportExisting(context: Context): Pair<Int, Int> {
        var copied = 0
        var skipped = 0
        for (entry in doneNow()) {
            if (entry.exportUri != null || spokenDownload(entry.song.videoId)) continue
            val file = entry.path?.let(::File)?.takeIf { it.exists() } ?: continue
            if (!DownloadExport.compatible(file)) { skipped++; continue }
            // Tagged with the figure the file has now; one not measured yet isn't decoded here
            // (a whole library's worth would hold the export up for a long time).
            val uri = DownloadExport.publish(context, entry.song, file, entry.artPath?.let(::File), LyricsRepository.offlineText(entry.song.videoId), trackGain(entry)) ?: continue
            put(entry.song.videoId) { (it ?: entry).copy(exportUri = uri.toString()) }
            copied++
        }
        return copied to skipped
    }

    /** Cancel only queued/in-flight songs, preserving completed offline copies. */
    fun cancelAll(context: Context, songs: List<Song>) {
        val selected = selection(songs)
        removeIds(context, selected.active.mapNotNull { selected.owners[it] }.toSet() + own(selected), onlyActive = true)
    }

    /** Removes the downloads of [ids] together; with [onlyActive], those not finished. */
    fun removeIds(context: Context, ids: Set<String>, onlyActive: Boolean = false) {
        val here = ids.filter { it in _entries.value }
        if (here.isEmpty()) return
        synchronized(this) {
            // All the rows in one change: one by one, each copied the whole list of downloads.
            fun goes(entry: DownloadEntry?) = entry != null &&
                    (!onlyActive || entry.state == DownloadState.QUEUED || entry.state == DownloadState.DOWNLOADING)
            val before = _entries.getAndUpdate { rows -> rows - here.filterTo(HashSet()) { goes(rows[it]) } }
            here.forEach { id -> before[id]?.takeIf(::goes)?.let { discard(context, id, it) } }
            // The queue moves up once they're all gone, not onto the next of them.
            pumpQueue(context.applicationContext)
        }
    }

    /** Remove these offline copies, leaving playlist membership and likes intact. */
    fun removeAll(context: Context, songs: List<Song>) {
        removeIds(context, selection(songs).let { it.owners.values.toSet() + own(it) })
    }

    /** The songs' own downloads, also those a finished copy under another ID stands before. */
    private fun own(selected: DownloadSelection) = selected.wanted.map { it.videoId }.filter { it in _entries.value }

    /** The downloads that stand for [songs] under another ID, by the song's own (see [DownloadedLists.Saved.copies]). */
    fun copiesOf(songs: List<Song>): Map<String, String> =
        selection(songs).owners.filter { (id, owner) -> id != owner }

    /** Worked out off the main thread, and not for each download's progress: a long list is looked through by title. */
    fun selections(songs: List<Song>): Flow<DownloadSelection> =
        kotlinx.coroutines.flow.combine(_entries.distinctUntilChanged(::sameStates), copies) { rows, index -> downloadSelection(songs, rows, index) }
            .distinctUntilChanged().flowOn(Dispatchers.Default)

    private fun sameStates(a: Map<String, DownloadEntry>, b: Map<String, DownloadEntry>) =
        a.size == b.size && a.all { (id, row) -> b[id]?.let { it.state == row.state && it.song == row.song && it.fileDurationMs == row.fileDurationMs } == true }

    fun currentSelection(songs: List<Song>) = downloadSelection(songs, _entries.value, copies.value)

    fun selection(songs: List<Song>): DownloadSelection = downloadSelection(songs, _entries.value)

    @Synchronized
    fun retry(context: Context, videoId: String) {
        val e = _entries.value[videoId]?.takeIf { it.state == DownloadState.FAILED } ?: return
        remove(context, videoId, onlyActive = false, refill = false) // replaces the failed row below
        val preferred = if (spokenDownload(videoId)) null else com.opentune.data.lossless.ExternalStreams.downloadPreference(videoId)
        put(videoId) {
            DownloadEntry(e.song, workId = null, preferLossless = e.preferLossless || preferred != null,
                preferredRenditionKey = preferred?.key ?: e.preferredRenditionKey, smartDownload = e.smartDownload)
        }
        pumpQueue(context.applicationContext)
    }

    /** Reject stale callbacks from removed/replaced workers atomically. */
    internal fun updateWorker(videoId: String, workId: String?, transform: (DownloadEntry) -> DownloadEntry): Boolean {
        while (true) {
            val before = _entries.value
            val entry = before[videoId]?.takeIf { it.workId == workId } ?: return false
            if (_entries.compareAndSet(before, before + (videoId to transform(entry)))) return true
        }
    }

    /**
     * What a FLAC search for a downloaded song found, kept with the download: a miss lets
     * "Prefer the download when it's as good" play the file instead of streaming in hope of a FLAC.
     */
    fun noteLosslessLookup(requested: String, found: Boolean) {
        val videoId = playbackEntry(requested)?.song?.videoId ?: return
        val miss = if (found) null else LosslessMiss(System.currentTimeMillis(), DownloadedCopy.addonSet())
        _entries.update { m ->
            val e = m[videoId] ?: return@update m
            if (e.losslessMiss == miss) m else m + (videoId to e.copy(losslessMiss = miss))
        }
    }

    /** A lossless re-download's progress; false once it's no longer wanted (removed, or another took its place). */
    internal fun updateUpgrade(videoId: String, workId: String, progress: Float): Boolean {
        while (true) {
            val before = _entries.value
            val entry = before[videoId]?.takeIf { it.upgrade?.workId == workId } ?: return false
            val after = entry.copy(upgrade = entry.upgrade!!.copy(progress = progress))
            if (_entries.compareAndSet(before, before + (videoId to after))) return true
        }
    }

    /**
     * The lossless file is in: [fresh] takes the old copy's place, and the old
     * copy's files go. False when the re-download was withdrawn meanwhile.
     */
    internal fun finishUpgrade(context: Context, videoId: String, workId: String, fresh: DownloadEntry): Boolean {
        var replaced: DownloadEntry? = null
        while (true) {
            val before = _entries.value
            val old = before[videoId]?.takeIf { it.upgrade?.workId == workId } ?: return false
            val after = fresh.copy(workId = workId, upgrade = null, addedAt = old.addedAt, smartDownload = false)
            if (_entries.compareAndSet(before, before + (videoId to after))) { replaced = old; break }
        }
        val old = replaced ?: return true
        val directory = dir
        scope.launch {
            old.exportUri?.let { DownloadExport.unpublish(context, it) }
            old.path?.let { File(it).delete() }
            old.artPath?.let { File(it).delete() }
            directory?.let { d ->
                old.workId?.let { File(d, "${downloadKey(videoId)}.$it").deleteRecursively() } ?: File(d, "${downloadKey(videoId)}.lyrics.json").delete()
            }
        }
        return true
    }

    /** The re-download found no lossless file or failed: the old copy simply stays. */
    internal fun abandonUpgrade(videoId: String, workId: String) {
        _entries.update { m ->
            val e = m[videoId]?.takeIf { it.upgrade?.workId == workId } ?: return@update m
            m + (videoId to e.copy(upgrade = null))
        }
    }

    /** A legacy download failed the player's extractor; keep the row so it can be repaired. */
    fun markBroken(videoId: String) {
        val entry = _entries.value[videoId] ?: return
        entry.path?.let { File(it).delete() }
        updateWorker(videoId, entry.workId) { it.copy(state = DownloadState.FAILED, path = null, progress = 0f,
            error = "Saved audio is incomplete. Tap to download again.") }
    }

    fun put(videoId: String, t: (DownloadEntry?) -> DownloadEntry) {
        _entries.update { entries -> entries + (videoId to t(entries[videoId])) }
    }

    internal fun directory(): File = dir ?: error("Downloads not initialised")

    private fun workName(videoId: String) = "download:${downloadKey(videoId)}"
    private const val TAG = "downloads"
    private const val BACKGROUND_WAIT_MS = 60_000L
    /** How long a file that wouldn't decode is left before it's tried again. */
    private const val UNMEASURABLE_RETRY_MS = 10 * 60_000L
    private const val BACKGROUND_GAP_MS = 2_000L
    /** The battery's temperature, in tenths of a degree, from which files wait to be measured. */
    private const val WARM_TENTHS_C = 360
}

/** Fetches one track's audio (and cover) into app storage, with progress. */
class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    private fun requestId(): String? {
        if (!inputData.getBoolean(KEY_SPOKEN, false)) return inputData.getString(KEY_ID)
        // The worker UUID was recorded before scheduling. Do not persist private
        // enclosure identifiers in WorkManager, even for cancelled jobs.
        return Downloads.entries.value.values.firstOrNull { it.workId == id.toString() }?.song?.videoId
    }

    private fun notificationTitle(): String {
        val key = requestId() ?: return "Download"
        return Downloads.entries.value[key]?.song?.title ?: "Song"
    }

    /** Asked for by Android before an expedited job starts on versions before 12. */
    override suspend fun getForegroundInfo(): ForegroundInfo =
        foregroundInfo(notificationTitle())

    override suspend fun doWork(): Result {
        val id = requestId() ?: return Result.failure()
        val spoken = spokenDownload(id)
        val entry = Downloads.entries.value[id] ?: return Result.failure()
        val myWork = this.id.toString()
        // "Download again in lossless": the finished copy stays listed and playing while this runs.
        val upgrading = inputData.getBoolean(KEY_UPGRADE, false)
        if (upgrading && entry.upgrade?.workId != myWork) return Result.success()
        if (!upgrading && entry.workId != null && entry.workId != myWork) return Result.success()
        // Stopped by Android after its file was in, and run again: downloaded a second time, a failure lost both.
        val finished = entry.path?.let(::File)?.takeIf { !upgrading && entry.state == DownloadState.DONE && it.length() > 0 }
        if (entry.smartDownload && !SmartDownloads.allowed(applicationContext)) return Result.retry()
        // Scheduled for any connection because of a VPN (see Downloads.schedule): still Wi-Fi only.
        if (!entry.smartDownload && Downloads.waitingForWifi(applicationContext)) {
            if (!upgrading) Downloads.updateWorker(id, entry.workId) { it.copy(networkWaits = it.networkWaits + 1) }
            return Result.retry()
        }
        runCatching { setForeground(foregroundInfo(notificationTitle())) }
        // A re-download works on its own copy of the entry, which replaces the listed one once its file is in.
        var shadow: DownloadEntry? = if (!upgrading) null else entry.copy(
            state = DownloadState.QUEUED, progress = 0f, path = null, artPath = null, bytes = 0, error = null,
            loudnessDb = null, exportUri = null, source = null, bits = null, sampleRate = null, codec = null, renditionKey = null, measured = null, fromYouTube = null,
            preferLossless = true, upgrade = null, losslessMiss = null, workId = myWork)
        var owner = entry.workId
        fun publish(transform: (DownloadEntry) -> DownloadEntry) {
            val copy = shadow
            if (copy == null) {
                if (!Downloads.updateWorker(id, owner, transform)) throw CancellationException("Download removed or replaced")
                return
            }
            val next = transform(copy)
            when (next.state) {
                DownloadState.DONE -> {
                    if (!Downloads.finishUpgrade(applicationContext, id, myWork, next)) throw CancellationException("Re-download withdrawn")
                    shadow = null
                    owner = myWork
                }
                DownloadState.FAILED -> { Downloads.abandonUpgrade(id, myWork); shadow = null }
                else -> {
                    if (!Downloads.updateUpgrade(id, myWork, next.progress)) throw CancellationException("Re-download withdrawn")
                    shadow = next
                }
            }
        }
        val jobDir = File(Downloads.directory(), "${downloadKey(id)}.${this.id}")
        val rules = DownloadRules.device
        val exportWanted = rules == null && !entry.smartDownload && AppSettings.library.value.exportDownloads && DownloadExport.supported
        // What a finished song gets on top: its lyrics, so they show offline and can ride inside the
        // exported copy (a miss doesn't fail the download), and a copy in the Music folder for other
        // apps, when asked for and the format allows.
        suspend fun extras(target: File, art: File?) {
            runCatching {
                LyricsRepository.saveOffline(id, entry.song.title, entry.song.artist, parseDuration(entry.song.durationText))
            }
            if (exportWanted && Downloads.entryNow(id)?.exportUri == null && DownloadExport.compatible(target)) {
                DownloadExport.publish(applicationContext, entry.song, target, art, LyricsRepository.offlineText(id), Downloads.entryNow(id)?.let(Downloads::trackGain))?.let { uri ->
                    runCatching { publish { it.copy(exportUri = uri.toString()) } }
                }
            }
        }
        if (finished != null) {
            extras(finished, entry.artPath?.let(::File)?.takeIf { it.exists() })
            return Result.success()
        }
        if (DeviceDownloadCheck.verdict(rules, Downloads.directory().usableSpace) == DeviceDownloadCheck.Verdict.NO_SPACE) {
            publish { it.copy(state = DownloadState.FAILED, progress = 0f, error = rules?.noSpaceMessage) }
            Downloads.refill(applicationContext)
            return Result.failure()
        }
        publish { it.copy(state = DownloadState.DOWNLOADING, error = null) }
        var addon: com.opentune.data.addons.AddonStream? = null
        var fromSaavn = false
        var waiting: kotlinx.coroutines.Job? = null
        return try {
            val maxKbps = rules?.maxKbps ?: AppSettings.library.value.downloadQuality.maxKbps
            val exporting = exportWanted
            val dir = jobDir.apply { mkdirs() }
            // A playlist queues every song at once; a few at a time each get the
            // bandwidth, and YouTube isn't asked for dozens of streams together.
            // Waiting its turn, it keeps its notification up to date too: Android shows that one when the job before it ends.
            waiting = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.currentCoroutineContext()).launch {
                Downloads.entries.map { DownloadNotice.of(it, "").text }.distinctUntilChanged()
                    .collect { runCatching { setForegroundAsync(foregroundInfo(entry.song.title)) } }
            }
            val target = songsAtOnce.withPermit {
                waiting?.cancel()
                com.opentune.playback.SongFirst.await()
                checkSmartPolicy(force = true)
                if (spoken) {
                    var last = -1000L
                    SpokenDownload.save(entry, dir, cover = {
                        fetchArt(entry.song.thumbnailUrl.artworkAt(PLAYER_ART_PX), File(dir, "${downloadKey(id)}.jpg"))
                    }) { progress ->
                        checkSmartPolicy()
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - last >= 500L || progress >= 1f) {
                            last = now
                            publish { it.copy(progress = progress) }
                            runCatching { setForegroundAsync(foregroundInfo(entry.song.title)) }
                        }
                    }
                    return Result.success()
                }
                // Lossless: every add-on that allows downloads and has this recording verified,
                // best file first; one that won't hand its file over is passed over for the
                // next, and with none that works the song comes from the normal stream.
                val preferred = entry.preferredRenditionKey?.let {
                    com.opentune.data.lossless.ExternalStreams.get(id, it)
                } ?: com.opentune.data.lossless.ExternalStreams.downloadPreference(id)
                var handOverFailed = false
                if (rules == null && LosslessDownloads.shouldTry(maxKbps, entry.preferLossless || upgrading, preferred)) {
                    suspend fun save(candidate: com.opentune.data.addons.AddonStream, holdFailure: Boolean = true): File? {
                        val file = File(dir, "$id.${candidate.extension}")
                        try {
                            fetch(candidate.url, File(dir, "$id.part"), file, entry.song.title, candidate) { p -> publish { it.copy(progress = p) } }
                            Downloads.checkWhole(entry.song, file)
                            addon = candidate
                            return file
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: SmartDownloadDeferred) {
                            throw e
                        } catch (e: Exception) {
                            handOverFailed = true
                            com.opentune.data.addons.AddonResolver.failed(candidate.addonId, id, hold = holdFailure)
                            Log.w(TAG, "${candidate.provider} wouldn't hand over $id (${e.javaClass.simpleName}: ${e.message}); trying the next source")
                            publish { it.copy(progress = 0f) }
                            return null
                        }
                    }
                    // Reuse the already verified file first, avoiding another catalogue lookup.
                    LosslessDownloads.direct(preferred)?.let { save(it, holdFailure = false) }?.let { return@withPermit it }
                    val duration = com.opentune.data.lossless.CatalogMetadata.duration(entry.song.toSong(), parseDuration(entry.song.durationText))
                    val candidates = com.opentune.data.addons.AddonResolver
                        .resolveAll(entry.song.toSong(), duration, download = true)
                        .filter { it.extension != null }
                    for (candidate in candidates) save(candidate)?.let { return@withPermit it }
                }
                // Asked for lossless only: the copy already here is as good as any other stream.
                // A source that had the file but wouldn't hand it over just then (busy, 429) is
                // asked again later, like any failed download; with none that has it, that's that.
                if (upgrading) throw if (handOverFailed) IOException("The lossless source didn't hand the file over") else NoLosslessCopy()
                // No lossless file: JioSaavn's 320 kbps next, before YouTube's own stream,
                // when JioSaavn is on and the download quality reaches that far.
                if (rules == null && maxKbps >= SAAVN_KBPS && AppSettings.playback.value.jioSaavnQuality) {
                    val song = entry.song.toSong()
                    val duration = com.opentune.data.lossless.CatalogMetadata.duration(song, parseDuration(entry.song.durationText))
                    val url = try {
                        if (duration > 0) com.opentune.data.lossless.JioSaavnSource.resolve(song, duration) else null
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "JioSaavn lookup for $id failed (${e.javaClass.simpleName}: ${e.message}); using YouTube")
                        null
                    }
                    if (url != null) {
                        val file = File(dir, "$id.m4a")
                        try {
                            fetch(url, File(dir, "$id.part"), file, entry.song.title) { p -> publish { it.copy(progress = p) } }
                            Downloads.checkWhole(entry.song, file)
                            fromSaavn = true
                            return@withPermit file
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: SmartDownloadDeferred) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "JioSaavn wouldn't hand over $id (${e.javaClass.simpleName}: ${e.message}); using YouTube")
                            publish { it.copy(progress = 0f) }
                        }
                    }
                }
                // Last, YouTube's stream. Exported copies have to be AAC in MP4: the Music folder refuses WebM.
                val kept = RangedFetch.Kept()
                // Twice only: each try asks YouTube for the stream all over again.
                goingOn(here = kept::bytes, tries = 2) {
                    checkSmartPolicy(force = true)
                    // Asked for each time: an address that stopped working is what often ends one.
                    val stream = StreamResolver.resolveForDownload(id, maxKbps, requireM4a = exporting)
                    File(dir, "$id.${stream.downloadExtension}").also { target ->
                        fetch(stream.url, File(dir, "$id.part"), target, entry.song.title, kept = kept) { p ->
                            publish { it.copy(progress = p) }
                        }
                    }
                }
            }
            val art = runCatching { fetchArt(entry.song.thumbnailUrl.artworkAt(PLAYER_ART_PX), File(dir, "$id.jpg")) }.getOrNull()
            // The file's own loudness and true peak, measured on all of it: the figure for a
            // master YouTube's number isn't for, and the headroom a quiet one has to be lifted
            // into. An exported copy carries it in its ReplayGain tag, so that file is measured
            // here, before it's listed as done: stopped meanwhile, the download is simply still
            // under way. Any other is measured in the background (see Downloads.measureSoon).
            val youtube = addon == null && !fromSaavn
            val measuredNow = if (exporting && DownloadExport.compatible(target))
                com.opentune.playback.SpectralDecoder.measuringTurn(urgent = false) { com.opentune.playback.SpectralDecoder.measure(target) }
            else null
            val fileDuration = Downloads.fileDuration(entry.song, target)
            // Stopped while measuring: not done, so the job runs again rather than leaving a half-finished entry.
            kotlinx.coroutines.yield()
            publish {
                it.copy(
                    state = DownloadState.DONE, progress = 1f, path = target.path, artPath = art?.path,
                    bytes = target.length(), fromYouTube = youtube, fileDurationMs = fileDuration,
                    measured = measuredNow?.let { m -> MeasuredLoudness(m.integratedLufs, m.truePeakDb, target.length(), MeasuredLoudness.METHOD) },
                    // YouTube's figure for its own stream; any other file goes by its own.
                    loudnessDb = if (youtube) StreamResolver.loudnessDbFor(id)
                    else measuredNow?.let { m -> m.integratedLufs - com.opentune.playback.LoudnessCheck.REFERENCE_LUFS },
                    source = addon?.provider ?: if (fromSaavn) "JioSaavn · 320 kbps" else null, bits = addon?.bits, sampleRate = addon?.sampleRate,
                    codec = addon?.codec,
                    renditionKey = addon?.takeIf { a -> a.addonId.isNotEmpty() && a.trackId.isNotEmpty() }?.let { a ->
                        com.opentune.data.lossless.ExternalStreams.keyFor(id, a.addonId, a.trackId, a.tier.ifEmpty { null })
                    },
                )
            }
            if (measuredNow == null) Downloads.measureSoon(id)
            if (upgrading) com.opentune.data.Pills.done(com.opentune.i18n.Tr.f("{0} is now downloaded in lossless", entry.song.title), applicationContext)
            extras(target, art)
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SmartDownloadDeferred) {
            publish { it.copy(state = DownloadState.QUEUED, progress = 0f, error = null, networkWaits = it.networkWaits + 1) }
            Result.retry()
        } catch (e: NoLosslessCopy) {
            publish { it.copy(state = DownloadState.FAILED, progress = 0f) }
            com.opentune.data.Pills.info(com.opentune.i18n.Tr.f("No lossless copy of {0} to download; keeping the one you have", entry.song.title), applicationContext)
            Result.failure()
        } catch (e: Exception) {
            if (!spoken) Log.w(TAG, "Download of $id failed", e)
            // A stream YouTube wouldn't hand over just then fails the same way as a
            // dropped connection: both are worth another go a little later.
            // Waits for Wi-Fi are retries too, but not failures.
            val waits = Downloads.entryNow(id)?.networkWaits ?: 0
            val retrying = runAttemptCount - waits < MAX_ATTEMPTS
            publish { it.copy(state = if (retrying) DownloadState.QUEUED else DownloadState.FAILED,
                progress = 0f, error = if (spoken) "Audio download failed" else e.message) }
            if (upgrading && !retrying) com.opentune.data.Pills.error(com.opentune.i18n.Tr.f("Couldn't download {0} again; keeping the one you have", entry.song.title), applicationContext)
            if (retrying) Result.retry() else Result.failure()
        } finally {
            waiting?.cancel()
            val current = Downloads.entryNow(id)
            // The folder is this job's: kept only when its file became the download.
            if (current == null || current.workId != (if (upgrading) myWork else entry.workId) || current.state != DownloadState.DONE) {
                jobDir.deleteRecursively()
            }
            Downloads.refill(applicationContext)
        }
    }

    private var smartCheckedAt = -1_000L
    private fun checkSmartPolicy(force: Boolean = false) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (!force && now - smartCheckedAt < 1_000L) return
        smartCheckedAt = now
        val entry = requestId()?.let(Downloads::entryNow) ?: return
        if (entry.smartDownload && !SmartDownloads.allowed(applicationContext)) throw SmartDownloadDeferred()
        // Wi-Fi only, checked as the file comes in too: behind a VPN the job runs on any
        // connection, so one started on Wi-Fi carried on over mobile data when Wi-Fi went.
        if (!entry.smartDownload && Downloads.waitingForWifi(applicationContext)) throw SmartDownloadDeferred()
    }

    /** The audio, in ranges (see [RangedFetch]), then moved into place. */
    private suspend fun fetch(url: String, part: File, target: File, title: String, addon: com.opentune.data.addons.AddonStream? = null,
                              kept: RangedFetch.Kept = RangedFetch.Kept(), onProgress: (Float) -> Unit) {
        fun permitted() {
            checkSmartPolicy()
            if (addon != null) {
                val current = com.opentune.data.addons.AddonStore.addons.value.firstOrNull { it.key == addon.addonId }
                check(current != null && current.manifest.downloads && com.opentune.data.addons.AddonStore.usable(current)) { "Add-on disabled or download permission changed." }
            }
        }
        permitted()
        var reportedAt = 0L
        var reportedProgress = -1f
        RangedFetch.fetch(if (addon == null) Http.client else com.opentune.data.addons.AddonHttp.mediaClient, url,
            if (addon == null) StreamResolver.mediaHeadersFor(url) else emptyMap(), part,
            maxBytes = if (addon == null) Long.MAX_VALUE else 512L * 1024 * 1024, kept = kept) { p ->
            permitted()
            // Keep the shared entries map and notification calm: a progress tick copies the
            // whole map and redraws screens watching it, so a couple a second is plenty.
            val now = android.os.SystemClock.elapsedRealtime()
            if (reportedProgress < 0f || p >= 1f || now - reportedAt >= 500L) {
                reportedProgress = p
                reportedAt = now
                onProgress(p)
                runCatching { setForegroundAsync(foregroundInfo(title)) }
            }
        }
        permitted()
        try {
            DownloadAudio.validate(part, addon)
        } catch (e: Exception) {
            // Going on with it would only bring the same bad file again.
            kept.ranges.clear()
            throw e
        }
        if (!part.renameTo(target)) throw IOException("Couldn't save the file")
    }

    private fun fetchArt(url: String?, file: File): File? {
        url ?: return null
        Http.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (!r.isSuccessful) return null
            file.outputStream().use { out -> r.body?.byteStream()?.copyTo(out) }
        }
        // A 200 that's a web page (a captive portal's login page) is no cover: the player and
        // the lists would show it broken rather than ask for the real one.
        if (!Downloads.isPicture(file)) { file.delete(); return null }
        return file
    }

    private val openDownloads by lazy {
        android.app.PendingIntent.getActivity(applicationContext, NOTIFICATION_ID,
            com.opentune.data.AppHooks.openApp(applicationContext).setAction(com.opentune.data.AppHooks.ACTION_OPEN_DOWNLOADS),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun foregroundInfo(song: String): ForegroundInfo {
        val nm = applicationContext.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, com.opentune.i18n.Tr.t("Downloads"), NotificationManager.IMPORTANCE_LOW))
        }
        val shown = DownloadNotice.of(Downloads.entries.value, song)
        val notification = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(AppIcons.Download)
            .setContentTitle(shown.title)
            .setContentText(shown.text)
            .setContentIntent(openDownloads)
            // Android otherwise holds it back for ten seconds, by when a song is done.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, shown.percent ?: 0, shown.percent == null)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    /** "3:45" or "1:02:03" in milliseconds, or 0. */
    private fun parseDuration(text: String?): Long =
        text?.split(':')?.mapNotNull { it.trim().toLongOrNull() }?.takeIf { it.isNotEmpty() }
            ?.fold(0L) { acc, part -> acc * 60 + part }?.times(1000) ?: 0L

    companion object {
        const val KEY_ID = "videoId"
        const val KEY_SPOKEN = "spoken"
        const val KEY_UPGRADE = "upgrade"
        private const val TAG = "DownloadWorker"
        private const val CHANNEL = "downloads"
        private const val NOTIFICATION_ID = 4120
        private const val MAX_ATTEMPTS = 3
        /** JioSaavn's quality: a download quality below it goes straight to YouTube. */
        private const val SAAVN_KBPS = 320
        /** Songs downloading at once, across the whole queue. */
        private val songsAtOnce = Semaphore(3)
    }
}

/**
 * Runs [fetch] again after a failure for as long as that brings more of the file ([here], in
 * bytes), so an hour of audio isn't started over for a moment without a connection. Given up
 * after [tries] in a row that brought nothing (four take some half a minute), or at once with
 * nothing here to go on from.
 */
internal suspend fun <T> goingOn(here: () -> Long, waitMs: Long = 2_000L, tries: Int = 4, fetch: suspend () -> T): T {
    // Of the last try, not the most ever: it may have become another file, begun again.
    var last = 0L
    var stuck = 0
    while (true) {
        try {
            return fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SmartDownloadDeferred) {
            throw e
        } catch (e: Exception) {
            val now = here()
            if (now == 0L) throw e
            stuck = if (now > last) 0 else stuck + 1
            last = now
            if (stuck >= tries) throw e
            delay(waitMs * (1 + 2 * stuck))
        }
    }
}

/**
 * A file fetched in [CHUNK]-sized ranges, a few at a time. One open-ended
 * request is slowed by googlevideo to about the speed the song plays at;
 * ranges the size the player asks for come at the connection's full speed.
 * Stream URLs are probed with a range this size (see [StreamResolver]), so
 * they serve them.
 */
internal object RangedFetch {
    /** The range the player fetches with. */
    const val CHUNK = 2L * 1024 * 1024
    private const val PARALLEL = 3
    private const val ATTEMPTS = 3
    /**
     * Less than [STALL_BYTES] in this long and the address is given up. YouTube can slow one to a
     * trickle: bytes still come, so no timeout ends it, and the download stood still for good.
     */
    private const val STALL_SECONDS = 60
    private const val STALL_BYTES = 64 * 1024L

    /** The ranges already in the part file, for the same file asked for again (see [goingOn]). */
    class Kept {
        internal var of: String? = null
        internal val ranges = java.util.concurrent.ConcurrentHashMap<Long, Long>()
        /** What the next fetch can go on from: nothing, when it couldn't tell the file is the same. */
        fun bytes() = if (of == null) 0L else ranges.values.sum()
    }

    /** What tells YouTube's files apart, whichever address they come from: the format, its size and when it was made. */
    private fun fileOf(url: String): String? {
        val u = url.toHttpUrlOrNull() ?: return null
        return listOf("itag", "clen", "lmt").map { u.queryParameter(it) ?: return null }.joinToString(" ")
    }

    suspend fun fetch(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        part: File,
        parallel: Int = PARALLEL,
        maxBytes: Long = Long.MAX_VALUE,
        kept: Kept = Kept(),
        stallSeconds: Int = STALL_SECONDS,
        onProgress: (Float) -> Unit,
    ) = withContext(Dispatchers.IO) {
        // Ranges land out of order, so a partial file isn't a prefix to resume from: [kept] says which are in.
        val file = fileOf(url)
        if (file == null || file != kept.of || !part.exists()) {
            part.delete()
            kept.ranges.clear()
            kept.of = file
        }
        val total = url.toHttpUrlOrNull()?.queryParameter("clen")?.toLongOrNull()?.takeIf { it > 0 }
            ?: sizeFrom(client, url, headers)
            // A server that doesn't serve ranges (many add-ons' file hosts) sends the file whole.
            ?: return@withContext fetchWhole(client, url, headers, part, maxBytes, onProgress)
        require(total in 1..maxBytes) { "Audio file exceeds the download size limit." }
        val done = AtomicLong(kept.bytes())
        val reported = AtomicLong(done.get())
        RandomAccessFile(part, "rw").use { file ->
            file.setLength(total)
            val starts = (0 until total step CHUNK).filterNot(kept.ranges::containsKey)
            val next = AtomicInteger(0)
            // Only ever counts up, unlike [done], which a failed try takes its bytes back from.
            val received = AtomicLong(0)
            coroutineScope {
                val watch = launch {
                    var mark = 0L
                    var quiet = 0
                    while (quiet < stallSeconds) {
                        delay(1_000)
                        val now = received.get()
                        if (now - mark >= STALL_BYTES) { mark = now; quiet = 0 }
                        // Held back for the song being waited for: not the address's doing.
                        else if (!com.opentune.playback.SongFirst.holds) quiet++
                    }
                    com.opentune.data.DebugLog.w("DownloadWorker", "Nothing much came for $stallSeconds s, at ${done.get() / 1024} of ${total / 1024} kB; asking for a new address")
                    // As good as refused: the next try leaves out the client this address came from.
                    StreamResolver.onDownloadRefused(url, 403)
                    throw IOException("The download stood still")
                }
                List(minOf(parallel, starts.size)) {
                    launch {
                        while (true) {
                            val start = starts.getOrNull(next.getAndIncrement()) ?: break
                            val end = minOf(start + CHUNK, total) - 1
                            fetchRange(client, url, headers, start, end, total, file) { n ->
                                if (n > 0) received.addAndGet(n)
                                val now = done.addAndGet(n)
                                val last = reported.get()
                                if (now - last > 256 * 1024 && reported.compareAndSet(last, now)) onProgress(now.toFloat() / total)
                            }
                            kept.ranges[start] = end - start + 1
                        }
                    }
                }.joinAll()
                watch.cancel()
            }
        }
        if (part.length() != total) throw IOException("Download came out the wrong size")
    }

    /** Told on only by the [last] try: a refusal that passes says nothing about the address. */
    private fun refusal(url: String, code: Int, last: Boolean = true): IOException {
        if (last) StreamResolver.onDownloadRefused(url, code)
        return IOException("Server answered $code")
    }

    /**
     * The file's size, from the total in a one-byte range's Content-Range;
     * null when the server doesn't serve ranges (it answers with the whole
     * file, or without a total).
     */
    private fun sizeFrom(client: OkHttpClient, url: String, headers: Map<String, String>): Long? {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (k, v) -> header(k, v) }
            header("Accept-Encoding", "identity")
            header("Range", "bytes=0-0")
        }.build()
        client.newCall(request).execute().use { r ->
            if (!r.isSuccessful) throw refusal(url, r.code)
            if (r.code != 206) return null
            return r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()?.takeIf { it > 0 }
        }
    }

    /** The whole file in one request, from the start, tried a few times. */
    private suspend fun fetchWhole(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        part: File,
        maxBytes: Long,
        onProgress: (Float) -> Unit,
    ) {
        var attempt = 0
        while (true) {
            try {
                runInterruptible {
                    val request = Request.Builder().url(url).apply {
                        headers.forEach { (k, v) -> header(k, v) }
                        header("Accept-Encoding", "identity")
                    }.build()
                    client.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) throw refusal(url, response.code, last = attempt + 1 >= ATTEMPTS)
                        val type = response.header("Content-Type").orEmpty().lowercase()
                        if (type.contains("text/") || type.contains("json") || type.contains("html")) {
                            throw IOException("Server returned a page instead of audio")
                        }
                        val body = response.body ?: throw IOException("Empty response")
                        val length = body.contentLength().takeIf { it > 0 }
                        if (length != null && length > maxBytes) throw IOException("Audio file exceeds the download size limit.")
                        var got = 0L
                        var reported = 0L
                        part.outputStream().buffered().use { out ->
                            val input = body.byteStream()
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                com.opentune.playback.SongFirst.block()
                                val n = input.read(buf)
                                if (n < 0) break
                                got += n
                                if (got > maxBytes) throw IOException("Audio file exceeds the download size limit.")
                                out.write(buf, 0, n)
                                if (got - reported > 256 * 1024) {
                                    reported = got
                                    // Unknown-size streams still need policy/cancellation checks.
                                    onProgress(if (length != null) got.toFloat() / length else 0f)
                                }
                            }
                        }
                        if (got == 0L || (length != null && got != length)) throw IOException("Download came out the wrong size")
                    }
                }
                return
            } catch (e: SmartDownloadDeferred) {
                part.delete()
                throw e
            } catch (e: IOException) {
                part.delete()
                if (++attempt >= ATTEMPTS) throw e
                delay(500L * attempt)
            }
        }
    }

    /** Bytes [start]..[end] into [file] at their place, tried a few times. */
    private suspend fun fetchRange(
        client: OkHttpClient,
        url: String,
        headers: Map<String, String>,
        start: Long,
        end: Long,
        total: Long,
        file: RandomAccessFile,
        onBytes: (Long) -> Unit,
    ) {
        var attempt = 0
        while (true) {
            var got = 0L
            try {
                runInterruptible {
                    val request = Request.Builder().url(url).apply {
                        headers.forEach { (k, v) -> header(k, v) }
                        header("Accept-Encoding", "identity")
                        header("Range", "bytes=$start-$end")
                    }.build()
                    client.newCall(request).execute().use { response ->
                        if (response.code != 206) throw refusal(url, response.code, last = attempt + 1 >= ATTEMPTS)
                        if (response.header("Content-Range") != "bytes $start-$end/$total") {
                            throw IOException("Server returned a different audio range")
                        }
                        val type = response.header("Content-Type").orEmpty().lowercase()
                        if (type.contains("text/") || type.contains("json") || type.contains("html")) {
                            throw IOException("Server returned a page instead of audio")
                        }
                        val input = response.body?.byteStream() ?: throw IOException("Empty response")
                        val buf = ByteArray(64 * 1024)
                        var at = start
                        while (true) {
                            com.opentune.playback.SongFirst.block()
                            val n = input.read(buf)
                            if (n < 0) break
                            if (at + n > end + 1) throw IOException("Audio range is longer than requested")
                            synchronized(file) { file.seek(at); file.write(buf, 0, n) }
                            at += n
                            got += n
                            onBytes(n.toLong())
                        }
                        if (at != end + 1) throw IOException("Range ended early")
                    }
                }
                return
            } catch (e: SmartDownloadDeferred) {
                throw e
            } catch (e: IOException) {
                // Take back what this try counted, so progress doesn't run past the end.
                if (got > 0) onBytes(-got)
                if (++attempt >= ATTEMPTS) throw e
                delay(500L * attempt)
            }
        }
    }
}
