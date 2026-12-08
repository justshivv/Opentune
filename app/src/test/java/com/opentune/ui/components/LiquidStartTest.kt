package com.opentune.ui.components

import android.graphics.Bitmap
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Liquid song start's rules: nothing at all with the setting off or motion reduced, a disc only
 * for the song a tap actually starts, and every way of cutting it short (another tap, a skip,
 * the player opening, the layer going) leaves the screen exactly as if it had never run.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class LiquidStartTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val songs = LiquidScene.songs
    private lateinit var current: MutableState<Song>
    private lateinit var open: MutableState<Boolean>
    private var round by mutableIntStateOf(0)

    @Before fun setUp() {
        AppSettings.init(compose.activity)
        // The mini player's tint follows a colour read off the cover in the background, on its own
        // time: off, so two screens built the same way are the same to the pixel.
        AppSettings.updateUi { it.copy(miniPlayerTint = false) }
        LiquidScene.loadCovers(compose.activity)
        LiquidStart.clear()
        LiquidStart.richOverride = false
        PlayerMorph.miniCover = null
        PlayerMorph.miniBar = null
    }

    @After fun tearDown() {
        LiquidStart.clear()
        LiquidStart.richOverride = null
        AppSettings.updateUi { it.copy(liquidSongStart = false, reduceAnimation = false, miniPlayerTint = true) }
    }

    /** One frame on, with state written outside composition (a tap's, the test's) seen first. */
    private fun tick() {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
    }

    private fun advance(ms: Long) {
        var left = ms
        while (left > 0) { tick(); left -= 16 }
    }

    private fun settings(on: Boolean, reduce: Boolean = false) {
        compose.runOnUiThread { AppSettings.updateUi { it.copy(liquidSongStart = on, reduceAnimation = reduce) } }
        frames(2)
    }

    private fun show() {
        compose.mainClock.autoAdvance = false
        current = mutableStateOf(songs[0])
        open = mutableStateOf(false)
        compose.setContent { key(round) { LiquidScene.Screen(current, open) } }
        advance(1_000)
    }

    /** The screen built afresh, as it is when the app starts, playing the first song. */
    private fun rebuild() {
        compose.runOnUiThread {
            LiquidStart.clear()
            current.value = songs[0]
            open.value = false
            round++
        }
        advance(1_000)
    }

    private fun frames(n: Int) = repeat(n) { tick() }

    private fun stepUntil(max: Int = 240, done: () -> Boolean) {
        var n = 0
        while (!done() && n++ < max) tick()
        assertTrue("timed out", done())
    }

    private fun tap(tag: String) {
        compose.onNodeWithTag(tag).performClick()
        frames(3)
    }

    private fun play(song: Song) {
        compose.runOnUiThread { current.value = song }
        frames(3)
    }

    private fun shot(): Bitmap {
        val view = compose.activity.window.decorView
        val b = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(b))
        return b
    }

    private fun assertSame(a: Bitmap, b: Bitmap) {
        assertEquals(a.width, b.width)
        var differing = 0
        for (y in 0 until a.height) for (x in 0 until a.width) if (a.getPixel(x, y) != b.getPixel(x, y)) differing++
        if (differing > 0) {
            // Kept for a look: build/screenshots/liquid-start/mismatch-{a,b}.png
            listOf("a" to a, "b" to b).forEach { (n, bmp) ->
                val f = java.io.File("build/screenshots/liquid-start/mismatch-$n.png").apply { parentFile!!.mkdirs() }
                f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
        assertEquals("pixels differing", 0, differing)
    }

    @Test fun offTapsDropNothing() {
        settings(on = false)
        show()
        tap("harbour")
        frames(30)
        assertNull(LiquidStart.flight)
        assertNull(LiquidStart.dropletFor)
        assertEquals(1f, LiquidStart.miniCoverAlpha())
    }

    @Test fun reducedAnimationDropsNothing() {
        settings(on = true, reduce = true)
        show()
        tap("harbour")
        frames(30)
        assertNull(LiquidStart.flight)
        assertNull(LiquidStart.dropletFor)
    }

    @Test fun aTapThatStartsItsSongDropsItsDiscAndLandsClean() {
        settings(on = true)
        show()
        tap("harbour")
        val f = LiquidStart.flight
        assertNotNull(f)
        assertEquals(LiquidStart.Kind.DROP, f!!.kind)
        assertEquals("harbour", f.videoId)
        // The row's cover is the disc now, and the mini player's waits for it.
        assertEquals(0f, LiquidStart.sourceAlpha(f.source))
        assertEquals(0f, LiquidStart.miniCoverAlpha())
        stepUntil { LiquidStart.flight == null }
        assertEquals(1f, LiquidStart.sourceAlpha(f.source))
        assertEquals(1f, LiquidStart.miniCoverAlpha())
        assertEquals("harbour", LiquidStart.dropletFor)
    }

    @Test fun aTapOnTheSongAlreadyPlayingDropsNothing() {
        settings(on = true)
        show()
        // The first song is playing; tapping its card starts nothing new.
        tap("card-lantern")
        frames(30)
        assertNull(LiquidStart.flight)
    }

    @Test fun aSkipMidDropLeavesNoGhost() {
        settings(on = true)
        show()
        tap("harbour")
        stepUntil { LiquidStart.progress >= 0.5f }
        play(songs[2])
        assertNull(LiquidStart.flight)
        assertNull(LiquidStart.dropletFor)
        advance(2_000)
        val cancelled = shot()
        // The same taps with the setting off: the screen must be the very same.
        settings(on = false)
        rebuild()
        tap("harbour")
        frames(10)
        play(songs[2])
        advance(2_000)
        assertSame(shot(), cancelled)
    }

    @Test fun anotherTapMidDropTakesOver() {
        settings(on = true)
        show()
        tap("harbour")
        val first = LiquidStart.flight!!
        stepUntil { LiquidStart.progress >= 0.4f }
        tap("orchard")
        val second = LiquidStart.flight
        assertNotNull(second)
        assertEquals("orchard", second!!.videoId)
        assertEquals(1f, LiquidStart.sourceAlpha(first.source))
        stepUntil { LiquidStart.flight == null }
        assertEquals(1f, LiquidStart.sourceAlpha(second.source))
        assertEquals(1f, LiquidStart.miniCoverAlpha())
    }

    @Test fun theLayerGoingMidDropTakesTheDiscWithIt() {
        settings(on = true)
        show()
        tap("harbour")
        stepUntil { LiquidStart.progress >= 0.5f }
        // The player card and its layer leave the screen (the app's chrome rebuilt, say).
        compose.runOnUiThread { round++ }
        frames(3)
        assertNull(LiquidStart.flight)
        assertEquals(1f, LiquidStart.miniCoverAlpha())
    }

    @Test fun openingThePlayerMidDropHandsOverToTheDroplet() {
        settings(on = true)
        show()
        tap("harbour")
        stepUntil { LiquidStart.progress >= 0.4f }
        compose.runOnUiThread { open.value = true }
        frames(3)
        assertNull(LiquidStart.flight)
        // The player's cover claimed the drop of glass.
        assertNull(LiquidStart.dropletFor)
        advance(2_000)
        // Closing sends the disc back up into the row it came from.
        compose.runOnUiThread { open.value = false }
        stepUntil { LiquidStart.flight != null }
        assertEquals(LiquidStart.Kind.RETURN, LiquidStart.flight!!.kind)
        stepUntil { LiquidStart.flight == null }
        // Only once: the next close is a plain one.
        compose.runOnUiThread { open.value = true }
        advance(1_500)
        compose.runOnUiThread { open.value = false }
        advance(1_500)
        assertNull(LiquidStart.flight)
    }

    @Test fun aSkipDuringTheDropletShowsThePlainCover() {
        settings(on = true)
        show()
        tap("harbour")
        stepUntil { LiquidStart.flight == null }
        compose.runOnUiThread { open.value = true }
        // The card is up and the drop is forming.
        advance(900)
        play(songs[2])
        advance(2_500)
        val skipped = shot()
        settings(on = false)
        rebuild()
        tap("harbour")
        frames(10)
        advance(1_500)
        compose.runOnUiThread { open.value = true }
        advance(900)
        play(songs[2])
        advance(2_500)
        assertSame(shot(), skipped)
    }

    @Test fun turningTheSettingOffMidDropClearsIt() {
        settings(on = true)
        show()
        tap("harbour")
        stepUntil { LiquidStart.progress >= 0.3f }
        settings(on = false)
        assertNull(LiquidStart.flight)
        assertEquals(1f, LiquidStart.miniCoverAlpha())
    }
}
