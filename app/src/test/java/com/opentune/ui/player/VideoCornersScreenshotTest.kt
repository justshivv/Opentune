package com.opentune.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.performClick
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.innertube.VideoQuality
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.SoundSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.LyricsState
import com.opentune.ui.components.PlayerMorph
import com.opentune.ui.theme.OpenTuneTheme
import com.opentune.ui.theme.PlayerTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The video's corners, upright and sideways: the box rounded with the cover or the picture in
 * it, before and after the picture's first frame, and the full screen's side panels sitting
 * on the picture with rounded corners at their start. Drawn to build/screenshots/video-corners.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class)
class VideoCornersScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @org.junit.After fun glassBack() = AppSettings.updateUi { it.copy(reduceBlur = false) }

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        AppSettings.init(context)
        // The pictures here are drawn in software, which can't run the Song | Video switch's glass shaders.
        AppSettings.updateUi { it.copy(reduceBlur = true) }
        LibraryStore.init(context)
        PlayerMorph.playerCover = null
        PlayerMorph.lastPlayerCover = null
        PlayerMorph.flying = false
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components {
            add(FakeImageLoaderEngine.Builder().default(BitmapDrawable(context.resources, cover()).asImage()).build())
        }.coroutineContext(Dispatchers.Unconfined).build())
    }

    private val song = Song("x", "Glass Orchard", "The Velvet Meridian", "https://covers.invalid/orchard.jpg", "3:41")

    private fun state(crop: Boolean = false) = PlayerUiState(
        song = song, isPlaying = true, isSounding = true, isBuffering = false, hasNext = true, shuffle = false,
        repeatMode = Player.REPEAT_MODE_OFF, durationMs = 221_000, lyrics = LyricsState.NotFound, queue = listOf(song),
        currentIndex = 0, upNext = emptyList(), sound = SoundSettings(), theme = ThemeSettings(),
        ui = InterfaceSettings(reduceAnimation = true, videoCrop = crop), videoMode = true, videoAvailable = true,
    )

    /** A square cover in bright colours, so square corners would show against the player. */
    private fun cover(): Bitmap {
        val s = 300
        val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, s.toFloat(), s.toFloat(), 0xFFF2C14E.toInt(), 0xFFD1495B.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s.toFloat(), s.toFloat(), p)
        return b
    }

    /** A 16:9 frame in light colours, so its corners show against the black around it. */
    private fun frame(): Bitmap {
        val w = 1280; val h = 720
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), 0xFF7FD1E8.toInt(), 0xFF3D7EAA.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null
        p.color = 0xFFFDE74C.toInt()
        c.drawCircle(w * 0.7f, h * 0.38f, h * 0.18f, p)
        return b
    }

    /** The picture as the real surface draws it: the whole frame fitted, or cut to fill with crop. */
    private fun picture(bitmap: Bitmap): @Composable BoxScope.(Boolean) -> Unit = { crop ->
        Box(Modifier.matchParentSize().clipToBounds().testTag("video-picture"), contentAlignment = Alignment.Center) {
            Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = if (crop) ContentScale.Crop else ContentScale.Fit)
        }
    }

    private fun player(ready: Boolean, page: Boolean) {
        val bitmap = frame()
        val pic = picture(bitmap)
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                PlayerLayout(
                    state(), position = { 92_000 }, buffered = { 140_000 },
                    actions = PlayerActions({}, {}, {}, {}, {}, {}, {}, {}, {}),
                    // Before the first frame the surface is drawn but empty, as a TextureView is.
                    videoSurface = { if (ready) pic(this, false) else Box(Modifier.matchParentSize().testTag("video-picture")) },
                    videoPage = if (page) VideoPage({ crop -> if (ready) pic(this, crop) }, aspect = 16f / 9f) else null,
                    videoReady = { ready },
                )
            }
        }
        compose.mainClock.advanceTimeBy(1_500)
        compose.waitForIdle()
    }

    @Test @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun portraitVideoBox() {
        player(ready = true, page = true)
        shoot("portrait-video-box")
    }

    @Test @Config(qualifiers = "w411dp-h891dp-xxhdpi")
    fun portraitBeforeTheFirstFrame() {
        player(ready = false, page = true)
        shoot("portrait-before-first-frame")
        // The cover fills the video's rounded box: nothing of the box is left empty around a square.
        val box = compose.onNodeWithTag("video-cover-box").getBoundsInRoot()
        val frame = VideoMorphProbe.last!!
        assertTrue("image ${frame.image} covers clip ${frame.clip}", frame.image.left <= frame.clip.left + 0.5f && frame.image.right >= frame.clip.right - 0.5f)
        assertTrue("image ${frame.image} covers clip ${frame.clip}", frame.image.top <= frame.clip.top + 0.5f && frame.image.bottom >= frame.clip.bottom - 0.5f)
        assertEquals(16f / 9f, (box.right - box.left) / (box.bottom - box.top), 0.02f)
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun landscapeVideoBox() {
        player(ready = true, page = false)
        shoot("landscape-video-box")
        val box = compose.onNodeWithTag("landscape-video-box").getBoundsInRoot()
        // The box is the picture's own shape, so its rounded corners are the picture's.
        assertEquals(16f / 9f, (box.right - box.left) / (box.bottom - box.top), 0.02f)
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun landscapeBeforeTheFirstFrame() {
        player(ready = false, page = false)
        shoot("landscape-before-first-frame")
        compose.onNodeWithTag("landscape-video-cover", useUnmergedTree = true).assertExists()
    }

    private fun fullScreen(crop: Boolean = false, comments: Boolean) {
        val bitmap = frame()
        compose.setContent {
            PlayerTheme(seed = null, settings = ThemeSettings()) {
                FullScreenVideo(
                    state(crop), position = { 92_000 }, buffered = { 140_000 }, actions = PlayerActions({}, {}, {}, {}, {}, {}, {}, {}, {}),
                    page = VideoPage(picture(bitmap), aspect = 16f / 9f, playing = 720, chosen = VideoQuality.AUTO),
                    liked = false, onLike = {}, commentsOpen = comments, onComments = {}, entry = FullScreenEntry.ROTATION, onExit = {},
                )
            }
        }
        compose.waitForIdle()
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun fullScreenWithComments() {
        fullScreen(comments = true)
        compose.onNodeWithText("Comments").assertExists()
        shoot("full-screen-comments")
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun fullScreenFilledWithComments() {
        fullScreen(crop = true, comments = true)
        shoot("full-screen-comments-fill")
    }

    @Test @Config(qualifiers = "w891dp-h411dp-land-xxhdpi")
    fun fullScreenWithLyrics() {
        fullScreen(comments = false)
        compose.onNodeWithContentDescription("Lyrics").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Close lyrics").assertExists()
        shoot("full-screen-lyrics")
    }

    private fun shoot(name: String) {
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        File("build/screenshots/video-corners/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
