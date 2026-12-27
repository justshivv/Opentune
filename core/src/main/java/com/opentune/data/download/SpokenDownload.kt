package com.opentune.data.download

import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.isYouTubeId
import com.opentune.data.podcasts.PodcastFeeds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
        parts: File = dir,
        progress: (Float) -> Unit,
    ) {
        val id = entry.song.videoId
        val file = fetch(id, dir, http, parts, progress)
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

    /** A job replaced by another for the same file may still be in a read: the two never write it at once. */
    private val writing = java.util.concurrent.ConcurrentHashMap<String, Mutex>()

    // Enclosures are single HTTP resources. Many podcast hosts redirect or ignore ranges.
    /** What there is so far stays in [parts] when it's stopped (WorkManager does, with no connection), and the next try goes on from it. */
    suspend fun fetch(
        id: String,
        dir: File,
        http: OkHttpClient = com.opentune.data.Http.client,
        parts: File = dir,
        progress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) { writing.getOrPut(downloadKey(id)) { Mutex() }.withLock {
        val url = if (Audiobooks.isChapter(id)) Audiobooks.urlOf(id) else PodcastFeeds.urlOf(id)
        val key = downloadKey(id)
        val part = File(parts, "$key.part")
        val mark = File(parts, "$key.part.version")
        /** What names this version of the file, so the rest of it can be asked for. */
        var version: Version? = if (part.length() > 0) runCatching { Version.read(mark) }.getOrNull() else null
        var startedOver = 0
        /** The host gives neither the rest nor all of it: asking again at once won't change that. */
        var refused = false

        /** The whole file ([afresh], whatever is here), or the rest of it after a connection dropped. */
        suspend fun transfer(afresh: Boolean = false) {
            val have = if (version != null && !afresh) part.length() else 0L
            // As it's streamed: some podcast hosts turn OkHttp's own agent away.
            val request = Request.Builder().url(url).header("User-Agent", com.opentune.playback.DIRECT_AGENT).header("Accept-Encoding", "identity")
            if (have > 0) request.header("Range", "bytes=$have-").header("If-Range", version!!.name!!)
            http.newCall(request.build()).execute().use { response ->
                // Removed meanwhile, its files are gone and stay so.
                currentCoroutineContext().ensureActive()
                // Stopped with all of it here.
                if (have > 0 && response.code == 416 && response.header("Content-Range") == "bytes */$have" && version!!.sameAs(response)) return
                // Some hosts don't look at If-Range: the rest of another version is no use.
                val rest = have > 0 && response.code == 206 && version!!.sameAs(response) &&
                    response.header("Content-Range").orEmpty().startsWith("bytes $have-")
                // It won't send the rest, and not for being busy: all of it, then. What's here goes only once that comes.
                if (have > 0 && !rest && response.code != 200 && response.code < 500 && response.code !in BUSY) {
                    response.close()
                    return transfer(afresh = true)
                }
                // A host that doesn't do ranges, or has another version by now, sends all of it again.
                if (!rest && response.code != 200) {
                    refused = afresh && response.code < 500 && response.code !in BUSY
                    throw IOException("Audio unavailable")
                }
                if (response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase() in PAGES) {
                    refused = afresh
                    throw IOException("Expected audio")
                }
                val body = response.body ?: throw IOException("Missing audio")
                var total = if (rest) have else 0L
                val length = body.contentLength().let { if (it < 0) it else total + it }
                if (!rest) {
                    if (have > 0 || afresh) startedOver++
                    // Before the mark, or the old part could pass for this version's.
                    part.delete()
                    version = Version(response.header("ETag"), response.header("Last-Modified"), length).takeIf { it.name != null }
                    mark.writeText(version?.written().orEmpty())
                }
                val buffer = ByteArray(64 * 1024)
                val input = body.byteStream()
                if (rest && part.length() != have) throw IOException("Incomplete audio")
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
                // Some hosts send the rest a piece at a time: the next is asked for as after a drop.
                val size = if (rest) sizeIn(response) ?: version?.size?.takeIf { it >= 0 } ?: length else length
                if ((size >= 0 && total != size) || part.length() != total) throw IOException("Incomplete audio")
            }
        }
        var whole = false
        var removed = false
        try {
            var stuck = 0
            while (true) {
                val before = part.length()
                try {
                    transfer()
                    break
                } catch (e: SmartDownloadDeferred) {
                    // Off Wi-Fi, say: it waits for that, rather than going on here.
                    throw e
                } catch (e: IOException) {
                    // With a host the rest can be asked of, hours of audio aren't started over for a moment without a connection.
                    if (refused || version == null || part.length() == 0L || startedOver > MAX_STARTED_OVER) throw e
                    stuck = if (part.length() > before) 0 else stuck + 1
                    if (stuck > MAX_STUCK) throw e
                    kotlinx.coroutines.delay(DROP_WAIT_MS * (1 + 2 * stuck))
                }
            }
            whole = true
            // Named by what it is: hosts send all kinds of types, and casting goes by the name.
            val target = File(dir, "$key.${DownloadAudio.validate(part, spoken = true)}")
            currentCoroutineContext().ensureActive()
            if (!part.renameTo(target)) throw IOException("Could not save audio")
            target
        } catch (e: CancellationException) {
            removed = id !in Downloads.entries.value
            throw e
        } finally {
            // Nor kept on a phone that's nearly full (it would hold up its own next try, which waits for room), or once removed.
            val full = parts.usableSpace.let { Downloads.storageLow(parts.totalSpace, it) || it < (DownloadRules.device?.keepFreeBytes ?: 0L) }
            if (whole || version == null || part.length() == 0L || removed || full) { part.delete(); mark.delete() }
        }
    } }

    /** What a host says of the version it sends: its labels, and its size (below 0 where unknown). */
    private class Version(val etag: String?, val date: String?, val size: Long) {
        /** What the rest is asked for by: a weak ETag won't do for that. */
        val name get() = etag?.takeUnless { it.startsWith("W/") } ?: date

        /** Whether the part of a file in [response] is this version's, by all that both say. */
        fun sameAs(response: okhttp3.Response): Boolean {
            fun same(mine: String?, its: String?) = mine == null || its == null || mine.removePrefix("W/") == its.removePrefix("W/")
            val total = sizeIn(response)
            val its = response.header("ETag")
            // A strong ETag says it all: a host's copies can differ in date.
            val named = etag != null && its != null && !etag.startsWith("W/") && !its.startsWith("W/")
            return same(etag, its) && (named || same(date, response.header("Last-Modified"))) && (size < 0 || total == null || total == size)
        }

        fun written() = "${etag.orEmpty()}\n${date.orEmpty()}\n$size"

        companion object {
            fun read(file: File): Version? = file.readText().split("\n").takeIf { it.size == 3 }
                ?.let { (etag, date, size) -> Version(etag.ifEmpty { null }, date.ifEmpty { null }, size.toLong()) }?.takeIf { it.name != null }
        }
    }

    /** Lets go of what came of [id] so far, in [parts]. */
    fun drop(id: String, parts: File) = listOf("part", "part.version").forEach { File(parts, "${downloadKey(id)}.$it").delete() }

    /** The whole file's size, as a reply with part of it says. */
    private fun sizeIn(response: okhttp3.Response) = response.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()

    /** Times all of it is fetched again from a host that can't send the rest. */
    private const val MAX_STARTED_OVER = 3
    /** Tries in a row that brought nothing: some half a minute without a connection. */
    private const val MAX_STUCK = 4
    private const val DROP_WAIT_MS = 2_000L

    /** Too slow, or too many requests: the same is asked again. */
    private val BUSY = setOf(408, 429)
    private val PAGES = setOf("text/html", "application/xhtml+xml")
}
