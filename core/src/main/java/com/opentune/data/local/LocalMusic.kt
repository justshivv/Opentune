package com.opentune.data.local

import android.content.ContentUris
import android.content.Context
import android.annotation.SuppressLint
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.net.toUri
import com.opentune.data.model.Song
import com.opentune.data.settings.LibrarySettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Audio files on the device: read from MediaStore, or from one folder the user picked ([MusicFolder]). */
object LocalMusic {
    const val PREFIX = "local:"
    private val ALBUM_ART = "content://media/external/audio/albumart".toUri()

    fun isLocal(videoId: String) = videoId.startsWith(PREFIX)

    fun contentUri(videoId: String): Uri =
        if (MusicFolder.isFolderSong(videoId)) MusicFolder.documentOf(videoId)
        else ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, videoId.removePrefix(PREFIX).toLong())

    /** The permission for every audio file on the phone. */
    val audioPermission: String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) android.Manifest.permission.READ_MEDIA_AUDIO
        else android.Manifest.permission.READ_EXTERNAL_STORAGE

    /**
     * Whether the phone's songs can be read as [settings] ask: the picked folder while one is
     * picked (no other permission needed), every audio file otherwise.
     */
    fun canRead(context: Context, settings: LibrarySettings): Boolean =
        if (settings.localTree != null) MusicFolder.canRead(context, settings.localTree)
        else androidx.core.content.ContextCompat.checkSelfPermission(context, audioPermission) == android.content.pm.PackageManager.PERMISSION_GRANTED

    data class Track(val song: Song, val folder: String, val mimeType: String?, val durationMs: Long, val isMusic: Boolean, val dateAdded: Long)

    suspend fun tracks(context: Context, settings: LibrarySettings): List<Song> = withContext(Dispatchers.IO) {
        filtered(context, settings).map { it.song }
    }

    // The last count read, kept in memory so a surface showing the number can
    // paint it at once instead of after a fresh scan; the scan still runs
    // behind it and replaces it when it lands. Keyed by the folder and the
    // filter, the two settings that change what counts.
    @Volatile private var countCache: Pair<String, Int>? = null

    private fun countKey(settings: LibrarySettings) = settings.localTree + "|" + settings.localFolder + "|" + settings.filterNonMusic

    fun cachedCount(settings: LibrarySettings): Int? = countCache?.takeIf { it.first == countKey(settings) }?.second

    suspend fun count(context: Context, settings: LibrarySettings): Int {
        val n = tracks(context, settings).size
        countCache = countKey(settings) to n
        return n
    }

    /** [tracks] with the moment each file appeared on the device, for newest-first sorting. */
    suspend fun tracksDated(context: Context, settings: LibrarySettings): List<Pair<Song, Long>> = withContext(Dispatchers.IO) {
        filtered(context, settings).map { it.song to it.dateAdded }
    }

    private suspend fun filtered(context: Context, settings: LibrarySettings): List<Track> =
        // A picked folder stands in for MediaStore (and its folder choice) entirely.
        (if (settings.localTree != null) MusicFolder.tracks(context, settings)
        else query(context).filter { settings.localFolder == null || it.folder == settings.localFolder })
            .filter { !settings.filterNonMusic || looksLikeMusic(it) }

    /**
     * The first of [songs] whose album really has artwork. The album-art uri is
     * built for every album, art or not, so each candidate has to be opened to
     * tell; only the first few are tried.
     */
    suspend fun firstWithArtwork(context: Context, songs: List<Song>): Song? = withContext(Dispatchers.IO) {
        songs.asSequence().take(40).firstOrNull { song ->
            val uri = song.thumbnailUrl?.toUri() ?: return@firstOrNull false
            runCatching { context.contentResolver.openInputStream(uri)?.use { true } ?: false }.getOrDefault(false)
        }
    }

    suspend fun folders(context: Context): List<Pair<String, Int>> = withContext(Dispatchers.IO) {
        query(context).groupingBy { it.folder }.eachCount().toList().sortedBy { it.first.lowercase() }
    }

    /**
     * Short clips, WAV recordings, voice notes and system sounds aren't music,
     * even when they sit in a music folder.
     *
     * A song from a folder the user picked ([MusicFolder]) is in it because they chose that
     * folder for music, and its length comes from its own tags, which many files lack: only a
     * length known to be short counts against it there, and WAV files (ripped CDs, masters)
     * are kept.
     */
    fun looksLikeMusic(t: Track): Boolean {
        val folder = t.folder.lowercase()
        val picked = MusicFolder.isFolderSong(t.song.videoId)
        val long = if (picked) t.durationMs <= 0 || t.durationMs >= 30_000 else t.durationMs >= 30_000
        return t.isMusic &&
                long &&
                (picked || t.mimeType?.contains("wav") != true) &&
                listOf("recording", "voice", "whatsapp audio", "notifications", "ringtones", "alarms", "call").none { it in folder }
    }

    // Lint's Recycle check doesn't see Kotlin's use {}, which closes the cursor.
    @SuppressLint("Recycle")
    private fun query(context: Context): List<Track> {
        val folderColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStore.Audio.Media.RELATIVE_PATH else MediaStore.Audio.Media.DATA
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.ALBUM_ID,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.MIME_TYPE,
            MediaStore.Audio.Media.IS_MUSIC,
            folderColumn,
            MediaStore.Audio.Media.DATE_ADDED,
        )
        val out = mutableListOf<Track>()
        val cursor = context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE",
        ) ?: return out
        cursor.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val duration = c.getLong(5)
                val rawFolder = c.getString(8).orEmpty()
                val folder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) rawFolder else rawFolder.substringBeforeLast('/') + "/"
                val artist = c.getString(2)?.takeUnless { it == "<unknown>" } ?: "Unknown artist"
                out += Track(
                    song = Song(
                        videoId = "$PREFIX$id",
                        title = c.getString(1).orEmpty(),
                        artist = artist,
                        thumbnailUrl = ContentUris.withAppendedId(ALBUM_ART, c.getLong(4)).toString(),
                        durationText = formatDuration(duration),
                        albumName = c.getString(3),
                    ),
                    folder = folder,
                    mimeType = c.getString(6),
                    durationMs = duration,
                    isMusic = c.getInt(7) != 0,
                    dateAdded = c.getLong(9),
                )
            }
        }
        return out
    }

    private fun formatDuration(ms: Long): String = com.opentune.data.model.durationTextOf(ms)
}
