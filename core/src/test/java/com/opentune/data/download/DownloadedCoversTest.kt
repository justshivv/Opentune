package com.opentune.data.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A downloaded song's own cover stands in for its artwork address, so lists show it offline. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DownloadedCoversTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val cover = "https://lh3.googleusercontent.com/cover-abc=w544-h544-l90-rj"
    private val realCheck = Downloads.isPicture

    @Before fun setup() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        // A "picture" here is a file that starts with byte 1; anything else stands for a login page.
        Downloads.isPicture = { it.length() > 0 && it.readBytes()[0] == 1.toByte() }
        Downloads.init(context)
    }

    @After fun tearDown() { Downloads.isPicture = realCheck }

    private fun art(name: String, picture: Boolean = true) =
        File(context.filesDir, name).apply { writeBytes(if (picture) byteArrayOf(1, 2, 3) else "<html>".toByteArray()) }

    private fun entry(id: String, state: DownloadState, art: File?, thumbnail: String? = cover) =
        DownloadEntry(SongRef.of(Song(id, "Song $id", "Artist", thumbnail)), state = state, artPath = art?.path)

    /** The index follows the finished downloads off the main thread: [change] them, and wait for it to be built again. */
    private fun rebuilt(change: () -> Unit) {
        val before = Downloads.coversBuilt
        change()
        val until = System.currentTimeMillis() + 2_000
        while (Downloads.coversBuilt == before && System.currentTimeMillis() < until) Thread.sleep(5)
        assertTrue("the index wasn't built again", Downloads.coversBuilt > before)
    }

    /** Asks until [expected] (a build already under way when a change came may land first) or two seconds pass. */
    private fun assertSoon(expected: String?, url: String) {
        val until = System.currentTimeMillis() + 2_000
        while (Downloads.artForArtwork(url) != expected && System.currentTimeMillis() < until) Thread.sleep(5)
        assertEquals(expected, Downloads.artForArtwork(url))
    }

    @Test fun anyListSizeOfAFinishedDownloadsCoverIsItsSavedArt() {
        val file = art("covers-1.jpg")
        rebuilt { Downloads.put("covers-1") { entry("covers-1", DownloadState.DONE, file) } }
        // A list row asks for a small size, a page header a large one: the same picture.
        assertSoon(file.toURI().toString(), "https://lh3.googleusercontent.com/cover-abc=w60-h60-l90-rj")
        assertEquals(file.toURI().toString(), Downloads.artForArtwork("https://lh3.googleusercontent.com/cover-abc=w1200-h1200-l90-rj"))
        // Another picture isn't this one.
        assertNull(Downloads.artForArtwork("https://lh3.googleusercontent.com/other=w60-h60-l90-rj"))
    }

    @Test fun onlyAFinishedDownloadCountsAndItStopsCountingWhenItsGone() {
        val file = art("covers-2.jpg")
        val other = "https://lh3.googleusercontent.com/cover-two=w544-h544"
        Downloads.put("covers-2") { entry("covers-2", DownloadState.DOWNLOADING, file, other) }
        assertSoon(null, other)
        rebuilt { Downloads.put("covers-2") { it!!.copy(state = DownloadState.DONE) } }
        assertSoon(file.toURI().toString(), other)
        // Another download's progress leaves the index as it was: not even built again.
        val built = Downloads.coversBuilt
        Downloads.put("covers-3") { entry("covers-3", DownloadState.DOWNLOADING, null) }
        Downloads.put("covers-3") { it!!.copy(progress = 0.5f) }
        Thread.sleep(200)
        assertEquals(built, Downloads.coversBuilt)
        assertSoon(file.toURI().toString(), other)
        // Its file gone from under it: left to the network.
        file.renameTo(File(context.filesDir, "covers-2.moved"))
        assertSoon(null, other)
        File(context.filesDir, "covers-2.moved").renameTo(file)
        // Queued again for another try: not a finished one any more.
        rebuilt { Downloads.put("covers-2") { it!!.copy(state = DownloadState.QUEUED) } }
        assertSoon(null, other)
    }

    @Test fun artThatIsntAPictureIsNeverAnyonesCover() {
        val page = art("covers-4.jpg", picture = false)
        val shared = "https://lh3.googleusercontent.com/album-four=w544-h544"
        rebuilt { Downloads.put("covers-4") { entry("covers-4", DownloadState.DONE, page, shared) } }
        // Left to the network (or the library's copy), not shown broken.
        assertSoon(null, shared)
        // Another song of the same album, its art a picture: its copy is the cover.
        val good = art("covers-5.jpg")
        rebuilt { Downloads.put("covers-5") { entry("covers-5", DownloadState.DONE, good, shared) } }
        assertSoon(good.toURI().toString(), shared)
    }

    @Test fun theIndexHasOnlyFinishedDownloadsWithAPictureAndAnAddress() {
        val a = entry("a", DownloadState.DONE, art("covers-a.jpg"))
        val noArt = entry("b", DownloadState.DONE, null, "https://lh3.googleusercontent.com/b=w60-h60")
        val noAddress = entry("c", DownloadState.DONE, art("covers-c.jpg"), thumbnail = null)
        val failed = entry("d", DownloadState.FAILED, art("covers-d.jpg"), "https://lh3.googleusercontent.com/d=w60-h60")
        val missing = entry("e", DownloadState.DONE, File(context.filesDir, "covers-missing.jpg"), "https://lh3.googleusercontent.com/e=w60-h60")
        assertEquals(listOf(File(context.filesDir, "covers-a.jpg").toURI().toString()),
            Downloads.coversOf(listOf(a, noArt, noAddress, failed, missing)).values.map { it.toURI().toString() })
    }

    @Test fun onlyWhatStartsAsAnImageIsAPicture() {
        fun b(vararg x: Int) = ByteArray(x.size) { x[it].toByte() }
        assertTrue(Downloads.looksLikeImage(b(0xFF, 0xD8, 0xFF, 0xE0)))
        assertTrue(Downloads.looksLikeImage(b(0x89, 'P'.code, 'N'.code, 'G'.code, 0x0D, 0x0A)))
        assertTrue(Downloads.looksLikeImage("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray()))
        assertTrue(Downloads.looksLikeImage("\u0000\u0000\u0000\u001cftypavif".toByteArray()))
        // Any other ISO media file isn't (an M4A is one).
        assertFalse(Downloads.looksLikeImage("\u0000\u0000\u0000\u0020ftypM4A ".toByteArray()))
        // SVG, which Coil decodes and Android's own decoder doesn't, is a picture.
        assertTrue(Downloads.looksLikeImage("\uFEFF<?xml version=\"1.0\"?>\n<svg xmlns=".toByteArray()))
        // A captive portal's page isn't, however it starts.
        assertFalse(Downloads.looksLikeImage("<!DOCTYPE html><html><head>".toByteArray()))
        assertFalse(Downloads.looksLikeImage("\uFEFF<!DOCTYPE html>".toByteArray()))
        assertFalse(Downloads.looksLikeImage("<!-- portal --><meta http-equiv=refresh>".toByteArray()))
        assertFalse(Downloads.looksLikeImage("<!DOCTYPE html><meta charset=utf-8><svg class=logo>".toByteArray()))
        assertFalse(Downloads.looksLikeImage(ByteArray(0)))
    }
}
