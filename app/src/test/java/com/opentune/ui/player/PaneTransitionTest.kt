package com.opentune.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.settings.*
import com.opentune.ui.LyricsState
import com.opentune.ui.components.PlayerMorph
import com.opentune.ui.theme.OpenTuneTheme
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = Application::class)
class PaneTransitionTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        AppSettings.init(context)
        LibraryStore.init(context)
        PlayerMorph.playerCover = null
        PlayerMorph.lastPlayerCover = null
        PlayerMorph.flying = false
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.CYAN) }
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components {
            add(FakeImageLoaderEngine.Builder().default(BitmapDrawable(context.resources, bitmap).asImage()).build())
        }.coroutineContext(Dispatchers.Unconfined).build())
    }

    /**
     * The pill turns straight into the other one: its width goes directly from one set's to
     * the other's (never drawing in), every frame shows a row of buttons, and no place in the
     * pill ever shows both sets at once.
     */
    @Test fun pillTransformsWithoutAnEmptyMomentOrOverlap() {
        val (a, b) = 300f to 420f
        for (step in 0..100) {
            val p = step / 100f
            var shown = 0f
            for (k in 0..200) {
                val u = k / 200f
                val old = sweepOld(p, u)
                val new = sweepNew(p, u)
                org.junit.Assert.assertFalse("both sets show at p=$p u=$u", old > 0f && new > 0f)
                shown += maxOf(old, new) / 201f
            }
            // Only the soft edge and the sliver between the sets is ever dim: most of the row shows.
            org.junit.Assert.assertTrue("the pill is mostly empty at $p ($shown)", shown > 0.7f)
            val w = pillWidth(a, b, p)
            org.junit.Assert.assertTrue("narrower than both sets at $p", w >= minOf(a, b) - 0.01f && w <= maxOf(a, b) + 0.01f)
        }
        for (k in 0..20) {
            val u = k / 20f
            org.junit.Assert.assertEquals(1f, sweepOld(0f, u), 0.0001f)
            org.junit.Assert.assertEquals(0f, sweepNew(0f, u), 0.0001f)
            org.junit.Assert.assertEquals(0f, sweepOld(1f, u), 0.0001f)
            org.junit.Assert.assertEquals(1f, sweepNew(1f, u), 0.0001f)
        }
    }

    @Test fun classicLyricsShrinksBeforeReachingTheHeader() = transition(PlayerStyle.CLASSIC, "Lyrics")
    @Test fun classicQueueShrinksBeforeReachingTheHeader() = transition(PlayerStyle.CLASSIC, "Queue")
    @Test fun appleLyricsShrinksBeforeReachingTheHeader() = transition(PlayerStyle.APPLE_MUSIC, "Lyrics")
    @Test fun appleQueueShrinksBeforeReachingTheHeader() = transition(PlayerStyle.APPLE_MUSIC, "Queue")
    @Test fun fullClassicCoverShrinksBeforeReachingTheHeader() = transition(PlayerStyle.CLASSIC, "Lyrics", true)

    /** The switch is drawn again over the flying cover: in the glass it has at rest, never as a flat pill. */
    @Test fun theSongVideoSwitchWaitsForTheTitleAndKeepsItsGlassAsTheQueueCloses() {
        val song = Song("test", "Save Your Tears", "The Weeknd, Max Martin", "https://covers.invalid/test.jpg", "3:00")
        val state = PlayerUiState(
            song = song, isPlaying = false, isSounding = false, isBuffering = false, hasNext = true,
            shuffle = false, repeatMode = Player.REPEAT_MODE_OFF, durationMs = 180_000,
            lyrics = LyricsState.NotFound, queue = listOf(song), currentIndex = 0, upNext = emptyList(),
            sound = SoundSettings(), theme = ThemeSettings(), source = null, videoAvailable = true,
            ui = InterfaceSettings(playerStyle = PlayerStyle.CLASSIC, reduceAnimation = false),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                PlayerLayout(state, { 30_000L }, { 60_000L }, PlayerActions({}, {}, {}, {}, {}, {}, {}, {}, {}))
            }
        }
        compose.mainClock.advanceTimeBy(1_500)
        val rest = shot("rest")
        val song0 = compose.onAllNodesWithText("Song")[0].fetchSemanticsNode().boundsInRoot
        compose.onNodeWithContentDescription("Queue").performClick()
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithContentDescription("Queue").performClick()
        compose.mainClock.advanceTimeByFrame()
        val flown = mutableListOf<Bitmap>()
        while (compose.onAllNodesWithTag("pane-cover-flight").fetchSemanticsNodes().isNotEmpty() && flown.size < 120) {
            flown += shot("close-%02d".format(flown.size))
            compose.mainClock.advanceTimeByFrame()
        }
        assertTrue("the cover never flew", flown.size > 10)
        // The title comes down through the switch's place: nothing of the switch shows until it has.
        val video = compose.onAllNodesWithText("Video")[0].fetchSemanticsNode().boundsInRoot
        // By its rim: the sharpest step in colour going down from the page into the pill, above its word.
        fun Bitmap.switchShows(): Int {
            val x = video.center.x.toInt()
            return (song0.top.toInt() - 30..song0.top.toInt() + 20).maxOf { y ->
                val (above, below) = getPixel(x, y) to getPixel(x, y + 2)
                listOf<(Int) -> Int>(Color::red, Color::green, Color::blue).maxOf { kotlin.math.abs(it(above) - it(below)) }
            }
        }
        // The title is white, and starts well to the left of the switch.
        fun Bitmap.titleCrosses() = (song0.top.toInt()..song0.bottom.toInt() step 2).any { y ->
            (60..300 step 2).any { x -> getPixel(x, y).let { minOf(Color.red(it), Color.green(it), Color.blue(it)) } > 235 }
        }
        assertTrue("the switch can't be told from the page (${rest.switchShows()})", rest.switchShows() > 20)
        val crossing = flown.withIndex().filter { it.value.titleCrosses() }
        assertTrue("the title never crossed it", crossing.size > 3)
        for ((i, frame) in crossing) assertTrue("the switch shows over the title in frame $i", frame.switchShows() <= 4)
        // Nearly home: the title is clear of the switch, and it's still the flight's copy that shows
        // (the flight's very last frame can be the one at rest already).
        val landing = flown[flown.size - 3]
        // The pill's own face, in the gap between its words.
        val x = song0.right.toInt() + 20
        val ys = (song0.top.toInt() + 4)..(song0.bottom.toInt() - 4)
        fun Bitmap.face(channel: (Int) -> Int) = ys.map { channel(getPixel(x, it)) }.average()
        for (c in listOf<(Int) -> Int>(Color::red, Color::green, Color::blue)) {
            org.junit.Assert.assertEquals("the switch changes as it lands", rest.face(c), landing.face(c), 12.0)
        }
    }

    private fun shot(name: String): Bitmap {
        val view = compose.activity.window.decorView
        val shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        // As the phone draws it: the glass's shaders need the hardware renderer.
        var copied = -1
        android.view.PixelCopy.request(compose.activity.window, shot, { copied = it }, android.os.Handler(android.os.Looper.getMainLooper()))
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        org.junit.Assert.assertEquals(android.view.PixelCopy.SUCCESS, copied)
        java.io.File("build/screenshots/switch-flight/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return shot
    }

    private fun transition(style: PlayerStyle, pane: String, fullCover: Boolean = false) {
        val song = Song("test", "Test track", "Test artist", "https://covers.invalid/test.jpg", "3:00")
        val state = PlayerUiState(
            song = song, isPlaying = true, isSounding = true, isBuffering = false, hasNext = true,
            shuffle = false, repeatMode = Player.REPEAT_MODE_OFF, durationMs = 180_000,
            lyrics = LyricsState.NotFound, queue = listOf(song), currentIndex = 0, upNext = emptyList(),
            sound = SoundSettings(), theme = ThemeSettings(), source = null,
            ui = InterfaceSettings(playerStyle = style, reduceAnimation = false, fullScreenCover = fullCover),
        )
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                PlayerLayout(state, { 30_000L }, { 60_000L }, PlayerActions({}, {}, {}, {}, {}, {}, {}, {}, {}))
            }
        }
        compose.mainClock.advanceTimeBy(32)
        compose.onNodeWithContentDescription(pane).performClick()
        compose.mainClock.advanceTimeByFrame()
        val start = compose.onNodeWithTag("pane-cover-flight").fetchSemanticsNode().boundsInRoot
        compose.mainClock.advanceTimeBy(96)
        val middle = compose.onNodeWithTag("pane-cover-flight").fetchSemanticsNode().boundsInRoot
        assertTrue("Cover must move during the transition instead of appearing in the corner later", middle.width < start.width * .95f)
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithTag("pane-cover-flight").assertDoesNotExist()
        compose.onNodeWithContentDescription(pane).performClick()
        compose.mainClock.advanceTimeByFrame()
        val returning = compose.onNodeWithTag("pane-cover-flight").fetchSemanticsNode().boundsInRoot
        compose.mainClock.advanceTimeBy(96)
        val grown = compose.onNodeWithTag("pane-cover-flight").fetchSemanticsNode().boundsInRoot
        assertTrue("Cover must grow back continuously", grown.width > returning.width * 1.05f)
        compose.mainClock.advanceTimeBy(600)
        compose.onNodeWithTag("pane-cover-flight").assertDoesNotExist()
    }
}
