package com.opentune.data.download

import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.isYouTubeId
import com.opentune.data.podcasts.PodcastFeeds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

internal fun spokenDownload(id: String) = Audiobooks.isChapter(id) || PodcastFeeds.isFeedEpisode(id)
/** Whether [entry] is an audiobook chapter or a feed's episode: kept apart from the songs, or a book would be shuffled in with them. */
fun isSpoken(entry: DownloadEntry) = spokenDownload(entry.song.videoId)

/** The feeds' episodes among [entries], newest download first. */
fun downloadedEpisodes(entries: Collection<DownloadEntry>): List<DownloadEntry> =
    entries.filter { PodcastFeeds.isFeedEpisode(it.song.videoId) }.sortedByDescending { it.addedAt }

/** The audiobook chapters among [entries], book by book (the last downloaded first), each in its own order. */
fun downloadedChapters(entries: Collection<DownloadEntry>): List<DownloadEntry> =
    entries.filter { Audiobooks.isChapter(it.song.videoId) }.groupBy { Audiobooks.bookOf(it.song.videoId) }.entries
        .sortedByDescending { (_, chapters) -> chapters.maxOf { it.addedAt } }
        .flatMap { (book, chapters) ->
            val byId = chapters.associateBy { it.song.videoId }
            Audiobooks.orderChapters(book, byId.keys.toList()).mapNotNull(byId::get)
        }

/** Where Play starts in [chapters] (see [downloadedChapters]): the book listened to last, where it was left. */
fun chapterToPlay(chapters: List<DownloadEntry>): Int {
    val ids = chapters.map { it.song.videoId }
    return Audiobooks.progress.value.values.sortedByDescending { it.updatedAt }.firstNotNullOfOrNull { saved ->
        val book = ids.filter { Audiobooks.bookOf(it) == saved.bookId }
        saved.resumeIndex(book)?.let { ids.indexOf(book[it]) }
    } ?: 0
}

/** Whether a song's menu can download [id]: not a file already here, nor one on the listener's own server. */
fun downloadable(id: String) = isYouTubeId(id) || spokenDownload(id)

// An enclosure ID can contain a private URL and exceed both filename and WorkManager limits.
internal fun downloadKey(id: String): String {
    if (!spokenDownload(id)) return id
    val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
    return "spoken-" + digest.joinToString("") { "%02x".format(it) }
}

internal object SpokenDownload {
    /** Publish only if this work request still owns the entry after the transfer. */
    suspend fun save(
        entry: DownloadEntry,
        dir: File,
        http: OkHttpClient = com.opentune.data.Http.client,
        cover: () -> File? = { null },
        progress: (Float) -> Unit,
    ) {
        val id = entry.song.videoId
        val file = fetch(id, dir, http, progress)
        val duration = Downloads.fileDuration(entry.song, file)
        val art = withContext(Dispatchers.IO) { runCatching(cover).getOrNull() }
        currentCoroutineContext().ensureActive()
        val kept = Downloads.updateWorker(id, entry.workId) {
            it.copy(state = DownloadState.DONE, progress = 1f, path = file.path, artPath = art?.path, bytes = file.length(),
                fileDurationMs = duration, fromYouTube = false, error = null)
        }
        if (!kept) throw CancellationException("Download removed or replaced")
        Downloads.measureSoon(id)
    }

    // Enclosures are single HTTP resources. Many podcast hosts redirect or ignore ranges.
    suspend fun fetch(
        id: String,
        dir: File,
        http: OkHttpClient = com.opentune.data.Http.client,
        progress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val url = if (Audiobooks.isChapter(id)) Audiobooks.urlOf(id) else PodcastFeeds.urlOf(id)
        val key = downloadKey(id)
        val part = File(dir, "$key.part")
        /** What names this version of the file, so the rest of it can be asked for. */
        var version: String? = null

        /** The whole file, or the rest of it after a connection dropped. */
        suspend fun transfer() {
            val have = if (version != null) part.length() else 0L
            // As it's streamed: some podcast hosts turn OkHttp's own agent away.
            val request = Request.Builder().url(url).header("User-Agent", com.opentune.playback.DIRECT_AGENT).header("Accept-Encoding", "identity")
            if (have > 0) request.header("Range", "bytes=$have-").header("If-Range", version!!)
            http.newCall(request.build()).execute().use { response ->
                val rest = have > 0 && response.code == 206 && response.header("Content-Range").orEmpty().startsWith("bytes $have-")
                // A host that doesn't do ranges, or has another version by now, sends all of it again.
                if (!rest && response.code != 200) throw IOException("Audio unavailable")
                if (response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase() in PAGES) throw IOException("Expected audio")
                val body = response.body ?: throw IOException("Missing audio")
                var total = if (rest) have else 0L
                val length = body.contentLength().let { if (it < 0) it else total + it }
                if (!rest) version = response.header("ETag")?.takeUnless { it.startsWith("W/") } ?: response.header("Last-Modified")
                val buffer = ByteArray(64 * 1024)
                val input = body.byteStream()
                java.io.FileOutputStream(part, rest).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        // The song being waited for goes first.
                        com.opentune.playback.SongFirst.await()
                        val count = input.read(buffer)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                        total += count
                        progress(if (length > 0) total.toFloat() / length else 0f)
                    }
                }
                if (length >= 0 && total != length) throw IOException("Incomplete audio")
            }
        }
        try {
            part.delete()
            var drops = 0
            while (true) {
                val before = part.length()
                try {
                    transfer()
                    break
                } catch (e: IOException) {
                    // Only one that was getting somewhere, with a host the rest can be asked of: hours of audio aren't started over.
                    if (version == null || part.length() <= before || ++drops > MAX_DROPS) throw e
                    kotlinx.coroutines.delay(DROP_WAIT_MS)
                }
            }
            // Named by what it is: hosts send all kinds of types, and casting goes by the name.
            val target = File(dir, "$key.${DownloadAudio.validate(part, spoken = true)}")
            currentCoroutineContext().ensureActive()
            if (!part.renameTo(target)) throw IOException("Could not save audio")
            target
        } finally {
            part.delete()
        }
    }

    private const val MAX_DROPS = 10
    private const val DROP_WAIT_MS = 2_000L

    private val PAGES = setOf("text/html", "application/xhtml+xml")
}
