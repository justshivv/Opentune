package com.opentune.playback

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.opentune.data.download.DownloadEntry
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Android Auto's covers come from the app's own lasting copies before the web, so they show offline. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
// Real decoding: the car only gets a kept cover that decodes.
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarArtworkOfflineTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()
    private val realCheck = Downloads.isPicture

    @Before fun setup() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        Downloads.isPicture = { it.length() > 0 }
        Downloads.init(context)
    }

    @After fun tearDown() { Downloads.isPicture = realCheck }

    @Test fun anAlbumsCoverInTheCarIsADownloadedSongsOwnArtWithNoNetwork() {
        // A real image: the car's covers are decode-checked as a fetched one is.
        val bytes = java.util.Base64.getDecoder()
            .decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==")
        val art = File(context.filesDir, "car-offline.png").apply { writeBytes(bytes) }
        // The album folder asks for its cover at the car's size; the song's art was saved at the player's.
        val cover = "https://lh3.googleusercontent.com/car-album=w544-h544-l90-rj"
        Downloads.put("car-offline") {
            DownloadEntry(SongRef.of(Song("car-offline", "Song", "Artist", cover)), state = DownloadState.DONE, artPath = art.path)
        }
        val until = System.currentTimeMillis() + 2_000
        while (Downloads.artForArtwork(cover) == null && System.currentTimeMillis() < until) Thread.sleep(5)
        val provider = Robolectric.setupContentProvider(ArtworkProvider::class.java, "${context.packageName}.artwork")
        val uri = Uri.parse("content://${context.packageName}.artwork/web").buildUpon()
            .appendQueryParameter("u", "https://lh3.googleusercontent.com/car-album=w300-h300-l90-rj").build()
        // No network in a test: only the kept copy can answer.
        val served = provider.openFile(uri, "r").let { pfd -> android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() } }
        assertArrayEquals(bytes, served)
    }
}
