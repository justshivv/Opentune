package com.opentune.data.telegram

import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Filling in a song's tags and cover from its file: only the parts the tag reader looks at are
 * fetched, the file's own picture wins over Telegram's thumbnail, nothing is fetched while Data
 * saver says to save, and each song is done once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TelegramEnricherTest {
    @get:Rule val tmp = TemporaryFolder()
    private val client = FakeTelegramClient()
    private val store = TelegramStore(null, null)
    private val files = TelegramFiles(client, store)
    private val reader = TelegramFileReader(client, waitMs = 2_000, pollMs = 5)
    private val bytes = Random(3).nextBytes(3_000_000)
    private var saving = false
    private val reads = mutableListOf<Long>()

    /** Reads the first 64 KB and the last 128 bytes, as a tag reader does for ID3v2 and ID3v1. */
    private val tags = TagReader { media ->
        val head = ByteArray(65_536)
        var at = 0L
        while (at < head.size) { val n = media.readAt(at, head, at.toInt(), head.size - at.toInt()); if (n <= 0) break; at += n }
        media.readAt(media.size - 128, ByteArray(128), 0, 128)
        reads += at
        EmbeddedTags(TrackInfo(title = "From Tags", artist = "Tag Artist", album = "Tagged Album", trackNumber = 4), byteArrayOf(1, 2, 3))
    }

    private val artDir by lazy { tmp.newFolder("art") }
    private fun enricher() = TelegramEnricher(client, store, files, reader, tags, artDir, saving = { saving })

    private fun post(thumb: Boolean = true): TgTrack {
        val file = client.addFile(5, "u5", bytes)
        val thumbnail = if (thumb) client.addFile(6, "t6", ByteArray(2_000) { 7 }) else null
        val m = TgMessage(-100321, 12, 1_700_000_000, TgMedia(false, file, "unnamed.flac", "audio/flac", "", "", 0, thumbnail))
        client.post(m)
        store.add(m)
        return store.track("u5")!!
    }

    @Test fun tagsAndPicturesFromOnlyThePartsRead() = runBlocking {
        post()
        enricher().run()
        val t = store.track("u5")!!
        assertTrue(t.tagsRead)
        assertFalse(t.thumbnailPending)
        assertEquals("From Tags", t.info.title)
        assertEquals("Tagged Album", t.info.album)
        assertEquals(4, t.info.trackNumber)
        // The file's own picture is shown over Telegram's thumbnail; both are kept.
        assertTrue(t.art!!.endsWith("-p.img"))
        assertTrue(File(android.net.Uri.parse(t.thumbArt).path!!).exists())
        // The head and the tail were fetched; the middle of the file wasn't.
        assertTrue(client.downloadedBytes(5) < 400_000)
        assertFalse(client.state(5).complete)
        // Done once: another run fetches nothing more.
        val before = client.downloads.size
        enricher().run()
        assertEquals(before, client.downloads.size)
    }

    @Test fun dataSaverPutsItOff() = runBlocking {
        post()
        saving = true
        enricher().run()
        assertTrue(client.downloads.isEmpty())
        assertFalse(store.track("u5")!!.tagsRead)
        saving = false
        enricher().run()
        assertTrue(store.track("u5")!!.tagsRead)
    }

    @Test fun aSongOpenInThePlayerWaits() = runBlocking {
        post(thumb = false)
        TelegramEnricher(client, store, files, reader, tags, tmp.newFolder("art2"), saving = { false }, playing = { it == "u5" }).run()
        assertTrue(client.downloads.isEmpty())
        assertFalse(store.track("u5")!!.tagsRead)
    }

    /** A file whose tags name the song but carry no picture. */
    private val bareTags = TagReader { media ->
        media.readAt(0, ByteArray(1024), 0, 1024)
        EmbeddedTags(TrackInfo(title = "One Love", artist = "Shubh", durationMs = 160_000), null)
    }

    @Test fun aSongWithNoPictureGetsTheCoverItsNameAndLengthMatch() = runBlocking {
        post(thumb = false)
        val asked = mutableListOf<Pair<String, Long>>()
        val e = TelegramEnricher(
            client, store, files, reader, bareTags, artDir, saving = { false },
            coversOn = { true },
            findCover = { song, ms -> asked += "${song.artist} - ${song.title}" to ms; TelegramEnricher.CoverMatch("https://covers.example/one-love.jpg", answered = true) },
        )
        e.run()
        val t = store.track("u5")!!
        // Asked with the tags' name and length, not the file's.
        assertEquals(listOf("Shubh - One Love" to 160_000L), asked)
        assertEquals("https://covers.example/one-love.jpg", t.art)
        assertEquals("https://covers.example/one-love.jpg", t.toSong().thumbnailUrl)
        // Asked once.
        e.run()
        assertEquals(1, asked.size)
    }

    @Test fun anUnansweredLookupIsTriedAgainAndAPictureInTheFileIsNeverReplaced() = runBlocking {
        post(thumb = false)
        var answered = false
        var asks = 0
        val e = TelegramEnricher(
            client, store, files, reader, bareTags, artDir, saving = { false },
            coversOn = { true },
            findCover = { _, _ -> asks++; TelegramEnricher.CoverMatch(null, answered) },
        )
        e.run()
        assertFalse(store.track("u5")!!.coverLooked)
        answered = true
        e.run()
        assertTrue(store.track("u5")!!.coverLooked)
        assertNull(store.track("u5")!!.art)
        assertEquals(2, asks)

        // The file's own picture: no lookup at all.
        val other = TelegramEnricher(client, store, files, reader, tags, tmp.newFolder("art3"), saving = { false },
            coversOn = { true }, findCover = { _, _ -> fail("a song with a picture isn't looked up"); TelegramEnricher.CoverMatch(null, true) })
        store.updateTrack("u5") { it.copy(tagsRead = false, coverLooked = false) }
        other.run()
        assertTrue(store.track("u5")!!.art!!.endsWith("-p.img"))
    }

    @Test fun withAlbumCoversOffNothingIsLookedUp() = runBlocking {
        post(thumb = false)
        TelegramEnricher(client, store, files, reader, bareTags, artDir, saving = { false },
            coversOn = { false }, findCover = { _, _ -> fail("covers are off"); TelegramEnricher.CoverMatch(null, true) }).run()
        assertNull(store.track("u5")!!.art)
    }

    @Test fun aReaderThatWouldReadTheWholeFileIsStopped() {
        client.addFile(9, "u9", bytes)
        val media = TelegramRangeMedia(client, reader, 9, bytes.size.toLong(), budget = 512 * 1024)
        val buf = ByteArray(64 * 1024)
        try {
            var at = 0L
            while (at < bytes.size) { at += media.readAt(at, buf, 0, buf.size) }
            fail("reading on should stop")
        } catch (e: java.io.IOException) {
            assertTrue(media.fetched <= 512 * 1024)
        }
        assertNull(store.track("u9"))
    }
}
