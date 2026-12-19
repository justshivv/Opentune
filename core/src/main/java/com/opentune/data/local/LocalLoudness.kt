package com.opentune.data.local

import android.content.Context
import android.net.Uri
import com.opentune.playback.LoudnessCheck
import com.opentune.playback.SpectralDecoder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * The phone's own music files measured for loudness (see [com.opentune.playback.LoudnessMeter]),
 * kept across launches by the file's content address. A figure belongs to the file of that
 * size and modification time: one edited or replaced since is measured again.
 */
object LocalLoudness {
    @Serializable
    data class Measured(val lufs: Double, val truePeakDb: Double, val size: Long, val modified: Long,
        val method: Int = 0) // written as METHOD; see MeasuredLoudness

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), Measured.serializer())
    private val stored = ConcurrentHashMap<String, Measured>()
    /** Figures checked against the file as it is now, by content address: what playback reads. */
    private val current = ConcurrentHashMap<String, Measured>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** Files that wouldn't read or decode this session, by address, size and time: not tried again until they change. */
    private val unmeasurable = ConcurrentHashMap<String, Long>()
    private var file: File? = null
    private var pending: Job? = null

    /** The kept figures, read off the main thread at start-up (up to 20,000 of them). */
    private val loaded = kotlinx.coroutines.CompletableDeferred<Unit>()

    fun init(context: Context) {
        val f = File(context.filesDir, "local_loudness.json")
        file = f
        scope.launch {
            runCatching { stored.putAll(json.decodeFromString(serializer, f.readText())) }
            loaded.complete(Unit)
        }
    }

    /**
     * [uri]'s figure in dB over the -14 LUFS reference and its true peak: once checked or
     * measured, or the kept one meanwhile, so a song played since doesn't start at 0 dB on each
     * launch (a file changed since is measured again by [prepare], and its new figure eases in).
     */
    fun figureFor(uri: Uri): Pair<Double, Double>? {
        val key = uri.toString()
        val figure = current[key] ?: stored[key]?.takeIf { it.method == com.opentune.data.download.MeasuredLoudness.METHOD }
        return figure?.let { it.lufs - LoudnessCheck.REFERENCE_LUFS to it.truePeakDb }
    }

    /** Whether [uri]'s figure has been checked against the file as it is now, this session. */
    fun checked(uri: Uri): Boolean = current.containsKey(uri.toString())

    /**
     * Makes [uri]'s figure current: the kept one if the file is unchanged, else a new
     * measurement, one file at a time. True when a figure is ready for it.
     */
    suspend fun prepare(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        loaded.await()
        val key = uri.toString()
        val (size, modified) = stat(context, uri) ?: return@withContext false
        stored[key]?.takeIf { it.size == size && it.modified == modified && it.method == com.opentune.data.download.MeasuredLoudness.METHOD }
            ?.let { current[key] = it; return@withContext true }
        val attempt = "$key:$size:$modified"
        if (unmeasurable[attempt]?.let { android.os.SystemClock.elapsedRealtime() - it < UNMEASURABLE_RETRY_MS } == true) return@withContext false
        SpectralDecoder.measuringTurn(urgent = true) turn@{
            current[key]?.let { if (it.size == size && it.modified == modified) return@turn true }
            val result = SpectralDecoder.measure { it.setDataSource(context, uri, null) }
            if (result == null) {
                if (coroutineContext[Job]?.isActive != false) unmeasurable[attempt] = android.os.SystemClock.elapsedRealtime()
                return@turn false
            }
            // Changed while it was read: the figure is for neither version.
            if (stat(context, uri) != size to modified) return@turn false
            val measured = Measured(result.integratedLufs, result.truePeakDb, size, modified, com.opentune.data.download.MeasuredLoudness.METHOD)
            current[key] = measured
            stored[key] = measured
            // Past the cap, others go (in no particular order, as in LoudnessStore), never the one just measured.
            if (stored.size > MAX_ENTRIES) stored.keys.filter { it != key }.take(stored.size - MAX_ENTRIES).forEach(stored::remove)
            save()
            true
        }
    }

    /** The file's size and modification time, from the media store or the picked folder's provider. */
    @android.annotation.SuppressLint("Recycle") // closed by use below; lint doesn't follow the elvis
    private fun stat(context: Context, uri: Uri): Pair<Long, Long>? = runCatching {
        val cursor = context.contentResolver.query(uri, null, null, null, null) ?: return@runCatching null
        cursor.use { c ->
            if (!c.moveToFirst()) return@use null
            fun long(vararg names: String) = names.firstNotNullOfOrNull { n -> c.getColumnIndex(n).takeIf { it >= 0 && !c.isNull(it) }?.let(c::getLong) }
            // Some document providers give no size: the file's own length then, or none known (0),
            // when the figure goes by the address alone.
            val size = long(android.provider.OpenableColumns.SIZE, android.provider.MediaStore.MediaColumns.SIZE)
                ?: runCatching { context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull()?.takeIf { it >= 0 }
                ?: 0L
            val modified = long(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                android.provider.MediaStore.MediaColumns.DATE_MODIFIED) ?: 0L
            size to modified
        }
    }.getOrNull()

    private fun save() {
        pending?.cancel()
        pending = scope.launch {
            delay(3_000)
            val f = file ?: return@launch
            runCatching {
                val tmp = File(f.parentFile, "local_loudness.json.tmp")
                tmp.writeText(json.encodeToString(serializer, HashMap(stored)))
                tmp.renameTo(f)
            }
        }
    }

    private const val MAX_ENTRIES = 20_000
    /** How long a file that wouldn't decode is left before it's tried again. */
    private const val UNMEASURABLE_RETRY_MS = 10 * 60_000L
}
