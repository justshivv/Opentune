package com.opentune.ui.components

import android.graphics.Bitmap
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import java.io.File
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Liquid song start frame by frame, on its clock, to build/screenshots/liquid-start: a song card
 * tapped, turning into a disc, the disc dropping into the mini player, the player opening with
 * its cover filling in through the drop, and the close sending the disc back to the card.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class LiquidStartScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private lateinit var current: MutableState<Song>
    private lateinit var open: MutableState<Boolean>

    @Before fun setUp() {
        AppSettings.init(compose.activity)
        LiquidScene.loadCovers(compose.activity)
        LiquidStart.clear()
        PlayerMorph.miniCover = null
        PlayerMorph.miniBar = null
    }

    @After fun tearDown() {
        LiquidStart.clear()
        LiquidStart.richOverride = null
        AppSettings.updateUi { it.copy(liquidSongStart = false) }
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

    private fun show(on: Boolean) {
        compose.runOnUiThread { AppSettings.updateUi { it.copy(liquidSongStart = on, reduceAnimation = false) } }
        compose.mainClock.autoAdvance = false
        current = mutableStateOf(LiquidScene.songs[0])
        open = mutableStateOf(false)
        compose.setContent { LiquidScene.Screen(current, open) }
        advance(1_000)
    }

    private fun stepUntil(max: Int = 240, done: () -> Boolean) {
        var n = 0
        while (!done() && n++ < max) tick()
    }

    /** The flight's own progress reached [p] (0..1), to the frame. */
    private fun at(p: Float) = stepUntil { LiquidStart.flight == null || LiquidStart.progress >= p }

    @Test fun plainSequence() = sequence("plain", rich = false)

    /**
     * The shader's drop and the perspective turn, drawn the way the phone draws them: through
     * Robolectric's hardware renderer (a PixelCopy of the window), which runs RuntimeShader effects.
     */
    @Test fun richSequence() {
        hardware = true
        sequence("rich", rich = true)
    }

    /** With the setting off: the list, a tap, and the player, as they always were. */
    @Test fun offStill() {
        show(on = false)
        save("off/list")
        compose.onNodeWithTag("card-harbour").performClick()
        advance(300)
        save("off/tap-300ms")
        advance(1_500)
        compose.runOnUiThread { open.value = true }
        advance(1_500)
        save("off/player")
    }

    private fun sequence(dir: String, rich: Boolean) {
        LiquidStart.richOverride = rich
        show(on = true)
        save("$dir/00-list")
        compose.onNodeWithTag("card-harbour").performClick()
        stepUntil { LiquidStart.flight != null }
        // The turn into a disc: 0, 25, 50, 75 and 100% of it.
        listOf(0f, 0.25f, 0.5f, 0.75f, 1f).forEach { q ->
            at(q * LiquidStart.FLIP)
            save("$dir/01-flip-${"%03d".format((q * 100).toInt())}")
        }
        // The drop into the mini player.
        listOf(0.45f, 0.6f, 0.75f, 0.9f).forEach { p ->
            at(p)
            save("$dir/02-drop-${(p * 100).toInt()}")
        }
        stepUntil { LiquidStart.flight == null }
        tick()
        save("$dir/03-landed")
        // The player opens; its cover fills in through the drop of glass.
        compose.runOnUiThread { open.value = true }
        var t = 0L
        listOf(250L, 450, 550, 650, 750, 850, 950, 1050, 1150, 1300, 1600).forEach { ms ->
            advance(ms - t)
            t = ms
            save("$dir/04-open-${"%04d".format(ms)}")
        }
        // Closing: the card shrinks into the mini player, then the disc goes back up into the card.
        compose.runOnUiThread { open.value = false }
        stepUntil { LiquidStart.flight != null }
        listOf(0.1f, 0.3f, 0.55f, 0.75f, 0.85f, 0.95f).forEach { p ->
            at(p)
            save("$dir/05-return-${(p * 100).toInt()}")
        }
        stepUntil { LiquidStart.flight == null }
        tick()
        save("$dir/06-back")
    }

    /** Frames taken through the hardware renderer rather than a software canvas. */
    private var hardware = false

    private fun save(name: String) {
        val bitmap = if (hardware) {
            val view = compose.activity.window.decorView
            val b = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            var copied = -1
            android.view.PixelCopy.request(compose.activity.window, b, { copied = it }, android.os.Handler(android.os.Looper.getMainLooper()))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            check(copied == android.view.PixelCopy.SUCCESS) { "PixelCopy: $copied" }
            b
        } else {
            val view = compose.activity.window.decorView
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
        }
        val file = File("build/screenshots/liquid-start/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
