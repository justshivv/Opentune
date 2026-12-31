package com.opentune.data.download

import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.isYouTubeId
import com.opentune.data.podcasts.PodcastFeeds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
        val file = fetch(id, dir, http, progress = progress)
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

    // Enclosures are single HTTP resources, and many podcast hosts redirect or ignore ranges.
    /** One cut off goes on from where it was, with a host that can send the rest of the same file. */
    suspend fun fetch(
        id: String,
        dir: File,
        http: OkHttpClient = com.opentune.data.Http.client,
        waitMs: Long = 2_000L,
        progress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val url = if (Audiobooks.isChapter(id)) Audiobooks.urlOf(id) else PodcastFeeds.urlOf(id)
        val first = url.toHttpUrlOrNull() ?: throw IOException("Audio unavailable")
        val key = downloadKey(id)
        val part = File(dir, "$key.part")
        /** The file what's in [part] is of; null when its rest can't be asked for. */
        var rest: Rest? = null
        try {
            goingOn(here = { if (rest != null) part.length() else 0L }, waitMs) {
                val from = rest
                val have = if (from != null) part.length() else 0L
                // Off Wi-Fi by now, say: that's found out here, before asking for more.
                if (from != null) progress(have.toFloat() / from.size)
                // As it's streamed: some podcast hosts turn OkHttp's own agent away.
                val request = Request.Builder().url(from?.url ?: first).header("User-Agent", com.opentune.playback.DIRECT_AGENT).header("Accept-Encoding", "identity")
                if (from != null) request.header("Range", "bytes=$have-").header("If-Range", from.tag)
                http.newCall(request.build()).execute().use { response ->
                    // Refused, or another file by now: the next try is from the start, as it would be without this.
                    if (from != null && response.code < 500 && response.code !in BUSY && !from.goesOn(response, have)) {
                        // A redirect's own address may only work for a while: the feed's gives a new one.
                        rest = first.takeIf { response.code >= 400 && it != from.url }?.let { Rest(it, from.tag, from.size) }
                        throw IOException("Audio unavailable")
                    }
                    if (response.code != (if (from == null) 200 else 206)) throw IOException("Audio unavailable")
                    if (response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase() in PAGES) {
                        rest = null
                        throw IOException("Expected audio")
                    }
                    val body = response.body ?: throw IOException("Missing audio")
                    // Not every host gives the length of the rest: the whole file's is known.
                    val length = from?.size ?: body.contentLength()
                    val buffer = ByteArray(64 * 1024)
                    var total = have
                    val input = body.byteStream()
                    java.io.FileOutputStream(part, from != null).use { output ->
                        if (from == null) rest = Rest.of(response, length)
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
            // Named by what it is: hosts send all kinds of types, and casting goes by the name.
            val target = File(dir, "$key.${DownloadAudio.validate(part, spoken = true)}")
            currentCoroutineContext().ensureActive()
            if (!part.renameTo(target)) throw IOException("Could not save audio")
            target
        } finally {
            part.delete()
        }
    }

    /** How the rest of a file is asked for: where it came from after any redirects, by its own label, and its whole size. */
    private class Rest(val url: okhttp3.HttpUrl, val tag: String, val size: Long) {
        fun goesOn(response: okhttp3.Response, have: Long) =
            response.code == 206 && response.header("Content-Range") == "bytes $have-${size - 1}/$size"

        companion object {
            /** Null without a size or a label sure to name this very file (a weak ETag isn't). */
            fun of(response: okhttp3.Response, size: Long): Rest? {
                val tag = response.header("ETag")?.takeUnless { it.startsWith("W/") } ?: response.header("Last-Modified")
                return if (tag == null || size <= 0) null else Rest(response.request.url, tag, size)
            }
        }
    }

    /** Too slow, or too many requests: the same is asked again. */
    private val BUSY = setOf(408, 429)
    private val PAGES = setOf("text/html", "application/xhtml+xml")
}
