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

internal fun downloadable(id: String) = isYouTubeId(id) || spokenDownload(id)

// An enclosure ID can contain a private URL and exceed both filename and WorkManager limits.
internal fun downloadKey(id: String): String {
    if (!spokenDownload(id)) return id
    val digest = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
    return "spoken-" + digest.joinToString("") { "%02x".format(it) }
}

internal object SpokenDownload {
    private val client by lazy { OkHttpClient() }

    private fun extension(type: String?, path: String): String = when (type?.substringBefore(';')?.trim()?.lowercase()) {
        "audio/mp4", "audio/x-m4a", "audio/m4a", "video/mp4" -> "m4a"
        "audio/mpeg", "audio/mp3" -> "mp3"
        "audio/aac", "audio/aacp" -> "aac"
        "audio/flac", "audio/x-flac" -> "flac"
        "audio/ogg", "application/ogg", "audio/opus" -> "ogg"
        "audio/webm" -> "webm"
        "audio/wav", "audio/x-wav" -> "wav"
        "text/html", "application/xhtml+xml" -> throw IOException("Expected audio")
        else -> path.substringAfterLast('.').lowercase().takeIf {
            it in setOf("mp3", "m4a", "mp4", "ogg", "webm", "aac", "flac", "wav")
        } ?: "mp3"
    }

    /** Publish only if this work request still owns the entry after the transfer. */
    suspend fun save(
        entry: DownloadEntry,
        dir: File,
        http: OkHttpClient = client,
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
        http: OkHttpClient = client,
        progress: (Float) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val url = if (Audiobooks.isChapter(id)) Audiobooks.urlOf(id) else PodcastFeeds.urlOf(id)
        val key = downloadKey(id)
        val part = File(dir, "$key.part")
        try {
            http.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (response.code != 200) throw IOException("Audio unavailable")
                val ext = extension(response.header("Content-Type"), response.request.url.encodedPath)
                val target = File(dir, "$key.$ext")
                val body = response.body ?: throw IOException("Missing audio")
                val length = body.contentLength()
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                val input = body.byteStream()
                part.outputStream().use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        output.write(buffer, 0, count)
                        total += count
                        progress(if (length > 0) total.toFloat() / length else 0f)
                    }
                }
                if (length >= 0 && total != length) throw IOException("Incomplete audio")
                DownloadAudio.validate(part, spoken = true)
                currentCoroutineContext().ensureActive()
                if (!part.renameTo(target)) throw IOException("Could not save audio")
                target
            }
        } finally {
            part.delete()
        }
    }
}
