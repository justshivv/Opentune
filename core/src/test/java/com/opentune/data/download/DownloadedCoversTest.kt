package com.opentune.data.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    @Before fun setup() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        Downloads.init(context)
    }

    private fun art(name: String) = File(context.filesDir, name).apply { writeBytes(byteArrayOf(1, 2, 3)) }

    private fun entry(id: String, state: DownloadState, art: File?, thumbnail: String? = cover) =
        DownloadEntry(SongRef.of(Song(id, "Song $id", "Artist", thumbnail)), state = state, artPath = art?.path)

    @Test fun anyListSizeOfAFinishedDownloadsCoverIsItsSavedArt() {
        val file = art("covers-1.jpg")
        Downloads.put("covers-1") { entry("covers-1", DownloadState.DONE, file) }
        // A list row asks for a small size, a page header a large one: the same picture.
        assertEquals(file.toURI().toString(), Downloads.artForArtwork("https://lh3.googleusercontent.com/cover-abc=w60-h60-l90-rj"))
        assertEquals(file.toURI().toString(), Downloads.artForArtwork("https://lh3.googleusercontent.com/cover-abc=w1200-h1200-l90-rj"))
        // Another picture isn't this one.
        assertNull(Downloads.artForArtwork("https://lh3.googleusercontent.com/other=w60-h60-l90-rj"))
    }

    @Test fun onlyAFinishedDownloadWithItsArtStillThereCounts() {
        val file = art("covers-2.jpg")
        val other = "https://lh3.googleusercontent.com/cover-two=w544-h544"
        Downloads.put("covers-2") { entry("covers-2", DownloadState.DOWNLOADING, file, other) }
        assertNull(Downloads.artForArtwork(other))
        Downloads.put("covers-2") { it!!.copy(state = DownloadState.DONE) }
        assertEquals(file.toURI().toString(), Downloads.artForArtwork(other))
        // Another download's progress leaves the finished ones as they were.
        Downloads.put("covers-3") { entry("covers-3", DownloadState.DOWNLOADING, null) }
        Downloads.put("covers-3") { it!!.copy(progress = 0.5f) }
        assertEquals(file.toURI().toString(), Downloads.artForArtwork(other))
        // The art file gone (the download removed under it): nothing.
        file.delete()
        assertNull(Downloads.artForArtwork(other))
        // Queued again for another try: not a finished one any more.
        val again = art("covers-2.jpg")
        Downloads.put("covers-2") { it!!.copy(state = DownloadState.QUEUED) }
        assertNull(Downloads.artForArtwork(other))
        again.delete()
    }

    @Test fun theIndexHasOnlyFinishedDownloadsWithArtAndAnAddress() {
        val a = entry("a", DownloadState.DONE, File("/a.jpg"))
        val noArt = entry("b", DownloadState.DONE, null, "https://lh3.googleusercontent.com/b=w60-h60")
        val noAddress = entry("c", DownloadState.DONE, File("/c.jpg"), thumbnail = null)
        val failed = entry("d", DownloadState.FAILED, File("/d.jpg"), "https://lh3.googleusercontent.com/d=w60-h60")
        assertEquals(setOf("/a.jpg"), Downloads.coversOf(listOf(a, noArt, noAddress, failed)).values.toSet())
    }
}
