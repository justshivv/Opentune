package com.opentune

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.asImage
import coil3.intercept.Interceptor
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Dimension
import coil3.size.Size
import com.opentune.data.model.NOTIFICATION_ART_PX
import com.opentune.data.model.PLAYER_ART_PX
import com.opentune.data.model.Song
import com.opentune.playback.toMediaItem
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The media session's cover goes through the app's image loader (and so its disk cache), at the
 * player's size: the same file the player shows, not a second one fetched afresh at each song.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SessionArtworkTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val asked = mutableListOf<Pair<ImageRequest, Size>>()

    private val images = ImageLoader.Builder(context)
        .components {
            add(object : Interceptor {
                override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
                    asked += chain.request to chain.size
                    val bmp = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
                    return SuccessResult(bmp.asImage(), chain.request)
                }
            })
        }
        .build()

    @Test
    fun theNotificationsCoverIsThePlayersFromTheImageCache() {
        val song = Song("aaaaaaaaaa1", "Dil Deewana", "Kumar Sanu", "https://lh3.googleusercontent.com/abc=w60-h60-l90-rj")
        val uri = song.toMediaItem().mediaMetadata.artworkUri!!
        val future = SessionArtwork(context) { images }.loadBitmap(uri)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(future.get(5, TimeUnit.SECONDS) != null)

        assertEquals(1, asked.size)
        val (request, size) = asked.single()
        // The player's own address for the cover, so the file it already fetched is used ...
        assertEquals("https://lh3.googleusercontent.com/abc=w$PLAYER_ART_PX-h$PLAYER_ART_PX-l90-rj", request.data)
        // ... drawn at the notification's size, as an ordinary bitmap the system can take.
        assertEquals(Size(Dimension(NOTIFICATION_ART_PX), Dimension(NOTIFICATION_ART_PX)), size)
        assertFalse(request.allowHardware)
    }

    @Test
    fun aFileOnThePhoneIsNotSentThroughTheImageLoader() {
        val file = java.io.File.createTempFile("cover", ".jpg", context.cacheDir)
        file.outputStream().use { Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
        SessionArtwork(context) { images }.loadBitmap(Uri.fromFile(file))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(asked.isEmpty())
    }

    @Test
    fun aCoverWithNoSizeInItsAddressIsAskedForAsItIs() {
        assertEquals("https://i.ytimg.com/vi/aaaaaaaaaa1/hqdefault.jpg", SessionArtwork.sharedUrl("https://i.ytimg.com/vi/aaaaaaaaaa1/hqdefault.jpg"))
    }
}
