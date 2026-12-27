package com.opentune.data.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.opentune.data.DataBackup
import com.opentune.data.isYouTubeId
import com.opentune.data.model.Song
import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.settings.AppSettings
import com.opentune.playback.trackUri
import java.net.ServerSocket
import kotlin.concurrent.thread
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SpokenDownloadTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setup() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        AppSettings.init(context)
        Downloads.init(context)
    }

    @Test fun schedulingKeepsPrivateAndLongIdentifiersOutOfWorkNames() {
        val url = "https://example.invalid/file?token=private-test-" + "a".repeat(12000)
        val ids = listOf(PodcastFeeds.episodeId(url), "book:test/dir/chapter.mp3")
        val songs = ids.map { Song(it, "Title", "Reader", null) }
        assertEquals("abcdefghijk", downloadKey("abcdefghijk"))
        assertEquals(songs, Downloads.selection(songs).wanted)
        Downloads.enqueueAll(context, songs)
        for (id in ids) {
            assertFalse(isYouTubeId(id))
            assertTrue(downloadKey(id).matches(Regex("spoken-[a-f0-9]{64}")))
            assertNotNull(Downloads.entryNow(id)?.workId)
            assertFalse(Downloads.downloadAgainLossless(context, id))
            assertNull(Downloads.lyricsFileFor(id))
        }
        assertFalse(DataBackup.export(includePodcasts = false).toString().contains(ids.first()))
        Downloads.cancelAll(context, songs)
        assertTrue(ids.none { Downloads.entryNow(it) != null })
        assertTrue(ShadowLog.getLogs().none { it.msg.contains("private-test-") || it.msg.contains(ids.first()) })
    }

    @Test fun redirectedEpisodeAndChapterPlayFromDiskAndRejectLoginPages() = runBlocking {
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        val base = "http://127.0.0.1:${server.localPort}"
        val ranged = AtomicBoolean()
        // A header-only RIFF fixture, no audio samples.
        val header = "524946462400000057415645666d74201000000001000100401f0000803e0000020010006461746100000000"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val worker = thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                socket.use {
                    val reader = it.getInputStream().bufferedReader()
                    val path = reader.readLine().split(' ')[1].substringBefore('?')
                    var refused = false
                    while (true) {
                        val line = reader.readLine().orEmpty()
                        // As some podcast hosts do.
                        if (line.startsWith("User-Agent: okhttp", ignoreCase = true)) refused = true
                        if (line.isEmpty()) break
                        if (line.startsWith("Range:", ignoreCase = true)) ranged.set(true)
                    }
                    val output = it.getOutputStream()
                    if (refused) {
                        output.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    } else if (path == "/start") {
                        output.write("HTTP/1.1 302 Found\r\nLocation: /episode.bin\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    } else {
                        val bytes = if (path == "/login") "<html>Expired</html>".toByteArray() else header
                        val type = when (path) {
                            "/login" -> "audio/mpeg"
                            "/episode.bin" -> "audio/wav"
                            else -> "application/octet-stream"
                        }
                        output.write("HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(bytes)
                    }
                }
            }
        }
        val dir = File(context.cacheDir, "spoken-test").apply { mkdirs() }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val url = base.toHttpUrl().newBuilder().encodedPath(request.url.encodedPath).build()
            chain.proceed(request.newBuilder().url(url).build())
        }.build()
        val ids = listOf(PodcastFeeds.episodeId("$base/start?token=private-test"), "book:test/path/part 2.bin")
        try {
            Downloads.enqueueAll(context, ids.map { Song(it, "Title", "Reader", null) })
            for (id in ids) {
                var progress = 0f
                val entry = checkNotNull(Downloads.entryNow(id))
                assertNotNull(entry.workId)
                val cover = File(dir, "${downloadKey(id)}.jpg").apply { writeText("cover") }
                SpokenDownload.save(entry, dir, client, cover = { cover }) { progress = it }
                val saved = checkNotNull(Downloads.entryNow(id))
                assertEquals(DownloadState.DONE, saved.state)
                assertEquals(false, saved.fromYouTube)
                assertEquals(cover, Downloads.artFor(id))
                assertNull(saved.loudnessDb)
                val file = checkNotNull(Downloads.fileFor(id))
                assertEquals(1f, progress)
                assertEquals("${downloadKey(id)}.wav", file.name)
                assertArrayEquals(header, file.readBytes())
            }
            val expired = PodcastFeeds.episodeId("$base/login?token=private-test")
            val failure = runCatching { SpokenDownload.fetch(expired, dir, client) {} }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertFalse(failure.toString().contains("private-test"))
            assertTrue(dir.listFiles().orEmpty().none { it.extension == "part" })
            assertFalse(ranged.get())
        } finally {
            server.close()
            worker.join(2000)
        }
        try {
            for (id in ids) assertEquals(Downloads.fileFor(id)?.path, trackUri(id).path)
            assertTrue(ShadowLog.getLogs().none { it.msg.contains("private-test") || it.msg.contains(ids.first()) })
        } finally {
            ids.forEach { Downloads.remove(context, it) }
            dir.deleteRecursively()
        }
    }

    // A book is listed in its own order, apart from the songs, whatever order it was downloaded in.
    @Test fun booksAndEpisodesAreListedApartFromSongs() {
        fun entry(id: String, at: Long) = DownloadEntry(com.opentune.data.library.SongRef(id, id, "Reader"), state = DownloadState.DONE, addedAt = at)
        val episode = PodcastFeeds.episodeId("https://example.invalid/a.mp3")
        val all = listOf(entry("abcdefghijk", 9), entry("book:one/ch10.mp3", 5), entry("book:two/ch1.mp3", 7), entry("book:one/ch9.mp3", 6), entry(episode, 8))
        assertEquals(listOf("abcdefghijk"), all.filterNot(::isSpoken).map { it.song.videoId })
        assertEquals(listOf(episode), downloadedEpisodes(all).map { it.song.videoId })
        assertEquals(listOf("book:two/ch1.mp3", "book:one/ch9.mp3", "book:one/ch10.mp3"), downloadedChapters(all).map { it.song.videoId })
    }

    @Test fun aChapterIsNotDecodedForItsLoudness() = runBlocking {
        val id = "book:long/ch1.mp3"
        val file = File(context.filesDir, "long.mp3").apply { writeText("audio") }
        try {
            for (ms in listOf(2 * 3_600_000L, 60_000L, null)) {
                Downloads.put(id) { DownloadEntry(com.opentune.data.library.SongRef(id, "One", "Reader"), state = DownloadState.DONE,
                    path = file.path, bytes = file.length(), fileDurationMs = ms) }
                assertFalse(Downloads.measureLoudness(id))
            }
            assertEquals("AAC", DownloadedCopy.describe(Downloads.entryNow(id)!!.copy(path = "/d/x.aac")))
            val tried = Downloads::class.java.getDeclaredField("unmeasurable").apply { isAccessible = true }.get(Downloads) as Map<*, *>
            assertTrue("never opened", tried.keys.none { it.toString().startsWith(file.path) })
        } finally {
            Downloads.remove(context, id)
        }
    }

    @Test fun aDroppedConnectionGoesOnFromWhereItWas() = runBlocking {
        val header = "524946462400000057415645666d74201000000001000100401f0000803e0000020010006461746100000000"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val asked = java.util.Collections.synchronizedList(mutableListOf<String?>())
        var ranges = true
        var careless = false
        var refused: (String?) -> Boolean = { false }
        var page = false
        var dated: String? = null
        var piece = Int.MAX_VALUE
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val range = chain.request().header("Range")
            asked += range
            if (refused(range)) return@addInterceptor okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .message("No").code(if (page && range == null) 200 else 403)
                .apply { if (page) header("Content-Type", "text/html") }.body(okhttp3.ResponseBody.create(null, "")).build()
            val from = if (ranges && (careless && range != null || chain.request().header("If-Range") == "\"v1\"")) range?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0 else 0
            if (from >= header.size) return@addInterceptor okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .message("Range").code(416).header("Content-Range", "bytes */${header.size}").body(okhttp3.ResponseBody.create(null, "")).build()
            // The first time it stops partway.
            val sent = header.drop(from).take(if (asked.size == 1) 20 else header.size).take(piece).toByteArray()
            val body = object : okhttp3.ResponseBody() {
                override fun contentType() = null
                override fun contentLength() = minOf(header.size - from, piece).toLong()
                override fun source() = okio.Buffer().write(sent)
            }
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).message("OK")
                .code(if (from > 0) 206 else 200).header("ETag", "\"v1\"").header("Content-Range", "bytes $from-${header.size - 1}/${header.size}")
                .apply { dated?.let { header("Last-Modified", it) } }.body(body).build()
        }.build()
        val dir = File(context.cacheDir, "spoken-drop").apply { mkdirs() }
        try {
            for (does in listOf(true, false)) {
                ranges = does; asked.clear()
                assertArrayEquals(header, SpokenDownload.fetch("book:drop/$does.mp3", dir, client) {}.readBytes())
                assertEquals(listOf(null, "bytes=20-"), asked)
            }
            // Stopped partway, as a job is with no connection: the next one goes on from there.
            ranges = true; asked.clear()
            val stopped = runCatching { SpokenDownload.fetch("book:drop/later.mp3", dir, client) { throw SmartDownloadDeferred() } }
            assertTrue(stopped.exceptionOrNull() is SmartDownloadDeferred)
            assertArrayEquals(header, SpokenDownload.fetch("book:drop/later.mp3", dir, client) {}.readBytes())
            assertEquals(listOf(null, "bytes=20-"), asked)
            assertTrue(dir.listFiles().orEmpty().none { ".part" in it.name })
            val id = "book:drop/whole.mp3"
            val part = File(dir, "${downloadKey(id)}.part")
            /** What's asked for with [had] here of the version [mark] says. */
            suspend fun goingOn(had: ByteArray, mark: String): List<String?> {
                part.writeBytes(had); File(dir, "${part.name}.version").writeText(mark)
                asked.clear(); asked += "earlier"
                assertArrayEquals(header, SpokenDownload.fetch(id, dir, client) {}.readBytes())
                return asked.drop(1)
            }
            val size = header.size
            val date = "Mon, 28 Dec 2026 00:00:00 GMT"
            assertEquals("all of it was here already", listOf<String?>("bytes=$size-"), goingOn(header, "\"v1\"\n\n$size"))
            // From here on the host sends the rest of whatever it has.
            careless = true
            val old = ByteArray(20)
            assertEquals("another ETag", listOf("bytes=20-", null), goingOn(old, "\"v0\"\n\n$size"))
            assertEquals("another size", listOf("bytes=20-", null), goingOn(old, "\n$date\n${size + 1}"))
            assertEquals("a label only one of them gives", listOf<String?>("bytes=20-"), goingOn(header.copyOf(20), "\n$date\n$size"))
            assertEquals("the same ETag, called weak", listOf<String?>("bytes=20-"), goingOn(header.copyOf(20), "W/\"v1\"\n$date\n$size"))
            dated = "Tue, 29 Dec 2026 00:00:00 GMT"
            assertEquals("the same ETag on a copy of another date", listOf<String?>("bytes=20-"), goingOn(header.copyOf(20), "\"v1\"\n$date\n$size"))
            assertEquals("another date", listOf("bytes=20-", null), goingOn(old, "\n$date\n$size"))
            piece = size - 21
            assertEquals("the rest a piece at a time", listOf<String?>("bytes=20-", "bytes=${size - 1}-"), goingOn(header.copyOf(20), "\"v1\"\n\n$size"))
            piece = Int.MAX_VALUE
            refused = { it != null }
            assertEquals("won't send the rest", listOf("bytes=20-", null), goingOn(header.copyOf(20), "\"v1\"\n\n$size"))
            // Nothing at all for now: what's here is kept for the next time.
            refused = { true }
            part.writeBytes(header.copyOf(20)); File(dir, "${part.name}.version").writeText("\"v1\"\n\n$size")
            assertTrue(runCatching { SpokenDownload.fetch(id, dir, client) {} }.isFailure)
            assertEquals(20L, part.length())
            // Nor is a sign-in page asked for over and over.
            page = true; asked.clear()
            assertTrue(runCatching { SpokenDownload.fetch(id, dir, client) {} }.isFailure)
            assertEquals(listOf("bytes=20-", null), asked.toList())
        } finally { dir.deleteRecursively() }
    }

    @Test fun waitingForWifiIsNotADroppedConnection() = runBlocking {
        var asked = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            asked++
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1).message("OK").code(200).header("ETag", "\"v1\"")
                .body(object : okhttp3.ResponseBody() {
                    override fun contentType() = null
                    override fun contentLength() = 100L
                    override fun source() = okio.Buffer().write(ByteArray(100))
                }).build()
        }.build()
        val dir = File(context.cacheDir, "spoken-wait").apply { mkdirs() }
        try {
            val stopped = runCatching { SpokenDownload.fetch("book:wait/1.mp3", dir, client) { throw SmartDownloadDeferred() } }.exceptionOrNull()
            assertTrue(stopped is SmartDownloadDeferred)
            assertEquals(1, asked)
        } finally { dir.deleteRecursively() }
    }

    // On into the next book, or past a chapter that isn't here, the place kept would be lost.
    @Test fun aChapterPlaysWithItsOwnBookUpToAGap() {
        fun ids(book: String, vararg n: Int) = n.map { "book:$book/$it.mp3" }
        val here = ids("r", 1, 2, 4, 5) + ids("s", 1, 2)
        com.opentune.data.audiobooks.Audiobooks.rememberChapters("r", (1..5).map { com.opentune.data.audiobooks.Audiobooks.Chapter("book:r/$it.mp3", it, "Chapter", 0L) })
        assertEquals(ids("r", 1, 2), chaptersAround(here, "book:r/2.mp3"))
        assertEquals(ids("r", 4, 5), chaptersAround(here, "book:r/4.mp3"))
        // The book's own order isn't known: the ones here, as listed.
        assertEquals(ids("s", 1, 2), chaptersAround(here, "book:s/1.mp3"))
    }

    @Test fun playInDownloadsGoesOnWithTheBookWhereItWasLeft() {
        com.opentune.data.audiobooks.Audiobooks.init(context)
        fun entry(id: String) = DownloadEntry(com.opentune.data.library.SongRef(id, id, "Reader"), state = DownloadState.DONE)
        val chapters = listOf("book:p/1.mp3", "book:p/2.mp3", "book:q/1.mp3", "book:q/2.mp3").map(::entry)
        com.opentune.data.audiobooks.Audiobooks.save("book:q/2.mp3", 60_000L, "Q", "Reader")
        assertEquals(3, chapterToPlay(chapters))
        assertEquals("another not begun", 0, chapterToPlay(chapters.take(2)))
        // The chapter it's at isn't here: nothing that would lose the place.
        assertNull(chapterToPlay(listOf(entry("book:q/1.mp3"))))
        com.opentune.data.audiobooks.Audiobooks.save("book:p/1.mp3", 1_000L, "P", "Reader")
        assertEquals(0, chapterToPlay(chapters))
    }
}
