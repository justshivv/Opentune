package com.opentune.data.local

import android.content.Context
import android.content.Intent
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Base64
import androidx.core.net.toUri
import com.opentune.data.DebugLog as Log
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.LibrarySettings
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * Songs in one folder the user picked through Android's folder picker, read without access
 * to every audio file on the phone. The folder and its subfolders are walked through the
 * Storage Access Framework; each file's tags (and its cover, saved next to the app's files)
 * are read once and kept until the file changes.
 */
object MusicFolder {
    private const val TAG = "MusicFolder"
    /** After [LocalMusic.PREFIX]: the file's document uri, Base64 so the id holds no '/' or ':'. */
    internal const val MARK = "f:"
    private const val TAGS_FILE = "music-folder-tags.json"
    private const val ART_DIR = "music-folder-art"
    private val AUDIO_EXTENSIONS = setOf("mp3", "m4a", "aac", "flac", "ogg", "oga", "opus", "wav", "wma", "alac", "aiff", "aif", "mka", "webm", "amr", "3gp")

    /** A scan this recent is handed out again instead of walking the folder once more. */
    private const val FRESH_MS = 15_000L
    /** New tags are saved every this many files, so a scan cut short keeps what it read. */
    private const val SAVE_EVERY = 25

    private val json = Json { ignoreUnknownKeys = true }

    // Scans run here, not in the caller's scope: the Library tile, the page and a search all
    // wait on the same one, and a caller giving up (the next letter typed) doesn't stop it.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val scanLock = Any()
    private var running: Pair<String, Deferred<List<LocalMusic.Track>>>? = null
    private var last: Scan? = null
    private class Scan(val tree: String, val at: Long, val tracks: List<LocalMusic.Track>)

    /** How far reading new files' tags has got while a scan does that; null otherwise. */
    data class Progress(val done: Int, val total: Int)
    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()

    /** Scans begun, for tests. */
    internal val scansStarted = AtomicInteger()

    /** What a file's tags said, kept against its size and last change. */
    @Serializable
    internal data class Tags(
        val modified: Long,
        val size: Long,
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val durationMs: Long = 0,
        val art: Boolean = false,
    )

    /** One audio file found in the folder. */
    internal data class Found(val uri: Uri, val name: String, val mimeType: String?, val folder: String, val modified: Long, val size: Long)

    fun idOf(document: Uri): String =
        LocalMusic.PREFIX + MARK + Base64.encodeToString(document.toString().toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    fun isFolderSong(videoId: String) = videoId.startsWith(LocalMusic.PREFIX + MARK)

    fun documentOf(videoId: String): Uri =
        String(Base64.decode(videoId.removePrefix(LocalMusic.PREFIX + MARK), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)).toUri()

    /** Whether [tree] is still a folder the app may read (the permission survives restarts, but can be taken away). */
    fun canRead(context: Context, tree: String?): Boolean =
        tree != null && context.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri.toString() == tree }

    /**
     * Makes [tree], just picked, the folder songs are read from: keeps the permission to read
     * it across restarts and gives back the one held for a folder picked earlier. False, with
     * nothing changed, when Android won't let the app keep reading it: saved anyway, the page
     * would only say the folder can't be opened.
     */
    fun use(context: Context, tree: Uri): Boolean {
        val resolver = context.contentResolver
        val kept = runCatching { resolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            .onFailure { Log.w(TAG, "couldn't keep access to the folder: ${it.message}") }
            .isSuccess && canRead(context, tree.toString())
        if (!kept) return false
        val old = AppSettings.library.value.localTree
        if (old != null && old != tree.toString()) release(context, old)
        forgetScan()
        AppSettings.updateLibrary { it.copy(localTree = tree.toString(), localTreeName = nameOf(context, tree)) }
        return true
    }

    /** Back to every audio folder on the phone: the picked folder's permission is given back. */
    fun forget(context: Context) {
        AppSettings.library.value.localTree?.let { release(context, it) }
        forgetScan()
        AppSettings.updateLibrary { it.copy(localTree = null, localTreeName = null) }
    }

    /** The next read walks the folder again instead of handing out the last scan. */
    internal fun forgetScan() = synchronized(scanLock) { last = null }

    private fun release(context: Context, tree: String) {
        runCatching { context.contentResolver.releasePersistableUriPermission(tree.toUri(), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private fun nameOf(context: Context, tree: Uri): String? = runCatching {
        val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull() ?: tree.lastPathSegment?.substringAfterLast(':')?.substringAfterLast('/')?.takeIf { it.isNotBlank() }

    /**
     * The songs in the picked folder and its subfolders; none when no folder is picked. Every
     * caller shares one scan (a running one is joined, one just finished is handed out again),
     * and the scan goes on when a caller stops waiting for it. Throws when the folder can't be
     * listed.
     */
    internal suspend fun tracks(context: Context, settings: LibrarySettings): List<LocalMusic.Track> {
        val tree = settings.localTree ?: return emptyList()
        val app = context.applicationContext ?: context
        val scan = synchronized(scanLock) {
            last?.takeIf { it.tree == tree && now() - it.at in 0 until FRESH_MS }?.let { return it.tracks }
            running?.takeIf { it.first == tree && it.second.isActive }?.second
                ?: scope.async { scan(app, tree) }.also { running = tree to it }
        }
        return scan.await()
    }

    private fun now() = android.os.SystemClock.elapsedRealtime()

    private suspend fun scan(context: Context, tree: String): List<LocalMusic.Track> {
        scansStarted.incrementAndGet()
        // A folder that can't be listed right now keeps its saved tags: it isn't empty, only unread.
        val files = runCatching { walk(context, tree.toUri()) }
            .onFailure { Log.w(TAG, "couldn't read the folder: ${it.message}") }
            .getOrThrow()
        val known = loadTags(context)
        val stale = files.filter { f -> known[f.uri.toString()]?.let { it.modified != f.modified || it.size != f.size } ?: true }
        // Files gone from the folder take their tags and covers with them.
        val present = files.mapTo(HashSet()) { it.uri.toString() }
        val gone = known.keys.filterNot { it in present }
        gone.forEach { k -> known.remove(k); artFile(context, k).delete() }
        // Changes not yet written, guarded by [known]; the file is written under [saving], from
        // a copy taken there, so a later write never carries less than an earlier one.
        var unsaved = gone.size
        val saving = Any()
        fun save() = synchronized(saving) {
            val copy = synchronized(known) { if (unsaved == 0) null else HashMap(known).also { unsaved = 0 } }
            if (copy != null) saveTags(context, copy)
        }
        val done = AtomicInteger()
        if (stale.isNotEmpty()) _progress.value = Progress(0, stale.size)
        try {
            coroutineScope {
                stale.chunked(maxOf(1, stale.size / 4 + 1)).map { part ->
                    async {
                        part.forEach { f ->
                            val t = readTags(context, f)
                            val due = synchronized(known) { known[f.uri.toString()] = t; ++unsaved >= SAVE_EVERY }
                            if (due) save()
                            _progress.value = Progress(done.incrementAndGet(), stale.size)
                        }
                    }
                }.awaitAll()
            }
        } finally {
            // What was read is kept, even when the scan stops early.
            withContext(NonCancellable) { save() }
            _progress.value = null
        }
        val tracks = files.map { f -> trackOf(context, f, known.getValue(f.uri.toString())) }
            .sortedBy { it.song.title.lowercase() }
        synchronized(scanLock) { last = Scan(tree, now(), tracks) }
        return tracks
    }

    internal fun trackOf(context: Context, f: Found, t: Tags): LocalMusic.Track = LocalMusic.Track(
        song = Song(
            videoId = idOf(f.uri),
            title = t.title?.takeIf { it.isNotBlank() } ?: f.name.substringBeforeLast('.'),
            artist = t.artist?.takeIf { it.isNotBlank() } ?: "Unknown artist",
            thumbnailUrl = if (t.art) Uri.fromFile(artFile(context, f.uri.toString())).toString() else null,
            durationText = com.opentune.data.model.durationTextOf(t.durationMs),
            albumName = t.album?.takeIf { it.isNotBlank() },
        ),
        folder = f.folder,
        mimeType = f.mimeType,
        durationMs = t.durationMs,
        // The user picked this folder for its music: only the duration and folder rules sort out the rest.
        isMusic = true,
        dateAdded = f.modified / 1000,
    )

    /** Every audio file under [tree], depth first, with the path below the picked folder. */
    private fun walk(context: Context, tree: Uri): List<Found> {
        val out = mutableListOf<Found>()
        val pending = ArrayDeque<Pair<String, String>>()
        pending += DocumentsContract.getTreeDocumentId(tree) to ""
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE,
        )
        while (pending.isNotEmpty()) {
            val (parent, path) = pending.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
            context.contentResolver.query(children, columns, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1).orEmpty()
                    val mime = c.getString(2)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (!name.startsWith(".")) pending += id to "$path$name/"
                    } else if (isAudio(name, mime)) {
                        out += Found(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, mime, path, c.getLong(3), c.getLong(4))
                    }
                }
            }
        }
        return out
    }

    internal fun isAudio(name: String, mime: String?): Boolean =
        mime?.startsWith("audio/") == true || name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS

    private fun readTags(context: Context, f: Found): Tags {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(context, f.uri)
            val art = r.embeddedPicture?.let { bytes ->
                runCatching { artFile(context, f.uri.toString()).apply { parentFile?.mkdirs() }.writeBytes(bytes) }.isSuccess
            } ?: false
            Tags(
                modified = f.modified,
                size = f.size,
                title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?: r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUMARTIST),
                album = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
                durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
                    ?: durationOfTracks(context, f.uri),
                art = art,
            )
        } catch (e: Exception) {
            // A file the platform can't read the tags of still plays (or fails) as a song named after the file.
            Log.d(TAG, "no tags for ${f.name}: ${e.message}")
            Tags(f.modified, f.size, durationMs = durationOfTracks(context, f.uri))
        } finally {
            runCatching { r.release() }
        }
    }

    /** The length the file's own audio track gives, for files whose tags say none; 0 when unknown. */
    private fun durationOfTracks(context: Context, uri: Uri): Long {
        val x = android.media.MediaExtractor()
        return try {
            x.setDataSource(context, uri, null)
            (0 until x.trackCount).asSequence().map { x.getTrackFormat(it) }
                .filter { it.containsKey(android.media.MediaFormat.KEY_DURATION) }
                .map { it.getLong(android.media.MediaFormat.KEY_DURATION) / 1000 }
                .firstOrNull { it > 0 } ?: 0
        } catch (e: Exception) {
            0
        } finally {
            runCatching { x.release() }
        }
    }

    private fun artFile(context: Context, document: String): File =
        File(File(context.filesDir, ART_DIR), Integer.toHexString(document.hashCode()) + "-" + document.length + ".img")

    private val tagsSerializer = MapSerializer(String.serializer(), Tags.serializer())

    private fun savedTags(context: Context) = com.opentune.data.SavedFile(File(context.filesDir, TAGS_FILE), TAG)

    // Read afresh each scan (scans are rare): the file is the one copy, so nothing goes stale.
    private fun loadTags(context: Context): MutableMap<String, Tags> =
        savedTags(context).read(emptyMap()) { json.decodeFromString(tagsSerializer, it) }.toMutableMap()

    private fun saveTags(context: Context, known: Map<String, Tags>) {
        runCatching { savedTags(context).write(json.encodeToString(tagsSerializer, known)) }
            .onFailure { Log.w(TAG, "couldn't save the folder's tags: ${it.message}") }
    }
}
