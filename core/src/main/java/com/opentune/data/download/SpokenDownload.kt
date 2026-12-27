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

fun spokenDownload(id: String) = Audiobooks.isChapter(id) || PodcastFeeds.isFeedEpisode(id)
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

/**
 * Where Play starts in [chapters] (see [downloadedChapters]): the book listened to last, where it
 * was left, or else one not begun. Null when neither is on the phone: a book has one place kept,
 * and playing another chapter of it would lose that.
 */
fun chapterToPlay(chapters: List<DownloadEntry>): Int? {
    val ids = chapters.map { it.song.videoId }
    val begun = Audiobooks.progress.value.values.filterNot { it.finished }
    return begun.sortedByDescending { it.updatedAt }.firstNotNullOfOrNull { saved ->
        // By the whole book, so a chapter that isn't here isn't passed over for a later one.
        val book = Audiobooks.savedOrder(saved.bookId).ifEmpty { ids.filter { Audiobooks.bookOf(it) == saved.bookId } }
        saved.resumeIndex(book)?.let { ids.indexOf(book[it]) }?.takeIf { it >= 0 }
    } ?: ids.indexOfFirst { id -> begun.none { it.bookId == Audiobooks.bookOf(id) } }.takeIf { it >= 0 }
}

/**
 * What chapter [id] plays with, of those here ([ids]): its book's, up to the first one that isn't
 * here either way. Going on past a gap, or into the next book, would lose the place kept in it.
 */
fun chaptersAround(ids: List<String>, id: String): List<String> {
    val here = ids.filterTo(HashSet()) { Audiobooks.bookOf(it) == Audiobooks.bookOf(id) }
    val book = Audiobooks.savedOrder(Audiobooks.bookOf(id)).takeIf { id in it } ?: ids.filter { it in here }
    val at = book.indexOf(id)
    return book.take(at).takeLastWhile { it in here } + book.drop(at).takeWhile { it in here }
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

    // Enclosures are single HTTP resources. Many podcast hosts redirect or ignore ranges, so one cut off is fetched again whole.
    suspend fun fetch(
        id: String,
        dir: File,
        http: OkHttpClient = com.opentune.data.Http.client,
        progress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val url = if (Audiobooks.isChapter(id)) Audiobooks.urlOf(id) else PodcastFeeds.urlOf(id)
        val key = downloadKey(id)
        val part = File(dir, "$key.part")
        try {
            // As it's streamed: some podcast hosts turn OkHttp's own agent away.
            http.newCall(Request.Builder().url(url).header("User-Agent", com.opentune.playback.DIRECT_AGENT).header("Accept-Encoding", "identity").build()).execute().use { response ->
                if (response.code != 200) throw IOException("Audio unavailable")
                if (response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase() in PAGES) throw IOException("Expected audio")
                val body = response.body ?: throw IOException("Missing audio")
                val length = body.contentLength()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                val input = body.byteStream()
                part.outputStream().use { output ->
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
                // Named by what it is: hosts send all kinds of types, and casting goes by the name.
                val target = File(dir, "$key.${DownloadAudio.validate(part, spoken = true)}")
                currentCoroutineContext().ensureActive()
                if (!part.renameTo(target)) throw IOException("Could not save audio")
                target
            }
        } finally {
            part.delete()
        }
    }

    private val PAGES = setOf("text/html", "application/xhtml+xml")
}
