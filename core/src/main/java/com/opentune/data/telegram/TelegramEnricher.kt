package com.opentune.data.telegram

import com.opentune.data.DebugLog as Log
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Fills in what Telegram doesn't say about each song: its album cover thumbnail, saved next to
 * the app's files, and the file's own tags and picture, read from only the parts of the file the
 * tag reader looks at. Each song is done once. Nothing is fetched while Data saver says to save
 * ([saving]); those songs wait for the next run.
 */
class TelegramEnricher(
    private val client: TelegramClient,
    private val store: TelegramStore,
    private val files: TelegramFiles,
    private val reader: TelegramFileReader,
    private val tags: TagReader,
    private val artDir: File,
    private val saving: () -> Boolean,
    /** Songs the player has open: their file is being streamed, so their tags wait for the next run. */
    private val playing: (String) -> Boolean = { false },
    /** Whether covers are looked up for songs without a picture (the Album covers setting). */
    private val coversOn: () -> Boolean = { false },
    /** Looks up a cover for a song by its name and length in ms. */
    private val findCover: suspend (com.opentune.data.model.Song, Long) -> CoverMatch = { _, _ -> CoverMatch(null, answered = false) },
) {
    data class Progress(val done: Int, val total: Int)

    /** A cover lookup's result: [answered] when every catalogue replied, so a miss is final. */
    data class CoverMatch(val url: String?, val answered: Boolean)

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()
    private val running = Mutex()

    fun wants(t: TgTrack) = !t.tagsRead || t.thumbnailPending || wantsCover(t)

    /** No picture in the file or from Telegram, and the catalogues not yet asked. */
    private fun wantsCover(t: TgTrack) = coversOn() && !t.coverLooked && t.art == null && !t.thumbnailPending

    suspend fun run() = running.withLock {
        val todo = store.tracks.filter(::wants)
        if (todo.isEmpty()) return@withLock
        val started = System.currentTimeMillis()
        var done = 0
        var failed = 0
        try {
            for (t in todo) {
                if (saving()) { Log.i(TAG, "Reading tags paused for Data saver; ${todo.size - done} songs wait"); break }
                _progress.value = Progress(done, todo.size)
                val current = store.track(t.uniqueId) ?: continue
                if (playing(current.uniqueId)) { done++; continue }
                if (!enrich(current)) failed++
                done++
            }
        } finally {
            _progress.value = null
        }
        Log.i(TAG, "Read tags of $done songs ($failed without), ${System.currentTimeMillis() - started} ms")
    }

    /** Fetches what [track] still lacks; false when its file couldn't be read. */
    suspend fun enrich(track: TgTrack): Boolean = withContext(Dispatchers.IO) {
        val located = try {
            files.locate(track)
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            return@withContext false
        }
        var ok = true
        if (track.thumbnailPending) {
            val thumb = runCatching { client.message(located.ref.chatId, located.ref.messageId)?.media?.thumbnail }.getOrNull()
            val saved = thumb?.let { th -> runCatching { saveThumbnail(track.uniqueId, th) }.getOrNull() }
            store.updateTrack(track.uniqueId) { it.copy(thumbnailPending = false, thumbArt = saved ?: it.thumbArt) }
        }
        if (!track.tagsRead) {
            val file = located.file
            val found = if (file.length <= 0) null else runCatching {
                tags.read(TelegramRangeMedia(client, reader, file.id, file.length))
            }.getOrNull()
            if (found == null) ok = false
            val picture = found?.picture?.takeIf { it.isNotEmpty() }?.let { bytes ->
                runCatching { artFile(track.uniqueId, "p").apply { parentFile?.mkdirs() }.also { it.writeBytes(bytes) } }.getOrNull()
            }
            store.updateTrack(track.uniqueId) { it.copy(tagsRead = true, tags = found?.info, tagArt = picture?.toUriString() ?: it.tagArt) }
        }
        // Matched after the tags, which usually name the song better than the file does.
        store.track(track.uniqueId)?.takeIf(::wantsCover)?.let { t ->
            val length = t.info.durationMs
            val match = runCatching { findCover(t.toSong(), length) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                .getOrNull()
            // Without a length only MusicBrainz is asked; the player asks again with the real one.
            val settled = match?.url != null || match?.answered == true || (match != null && length <= 0)
            if (settled) store.updateTrack(t.uniqueId) { it.copy(coverLooked = true, matchedArt = match?.url ?: it.matchedArt) }
        }
        ok
    }

    private suspend fun saveThumbnail(uniqueId: String, thumb: TgFile): String? {
        val got = client.download(thumb.id, 0, 0, TelegramFileReader.BACKGROUND, synchronous = true)
        val bytes = client.readPart(got.id, 0, got.length.toInt().takeIf { it > 0 } ?: return null)
        val out = artFile(uniqueId, "t").apply { parentFile?.mkdirs() }
        out.writeBytes(bytes)
        return out.toUriString()
    }

    private fun artFile(uniqueId: String, kind: String) = File(artDir, uniqueId.replace(Regex("[^A-Za-z0-9_-]"), "_") + "-$kind.img")

    private fun File.toUriString() = android.net.Uri.fromFile(this).toString()

    /** Deletes the saved pictures of songs that are gone. */
    fun forget(gone: List<TgTrack>) {
        gone.forEach { t -> listOf("p", "t").forEach { artFile(t.uniqueId, it).delete() } }
    }

    private companion object {
        const val TAG = "Telegram"
    }
}
