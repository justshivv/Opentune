package com.opentune.ui.components

import android.graphics.Bitmap
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
 * A row and a card tapped, the player opened and closed, with the app's settings as they come
 * (Liquid song start off), to build/screenshots/liquid-start/parity: frames to set against the
 * same test run on the code before Liquid song start, which must match them pixel for pixel.
 * Uses nothing Liquid song start added, so it runs on that code unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class LiquidStartOffParityTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Before fun setUp() {
        AppSettings.init(compose.activity)
        // The mini player's tint is read off the cover in the background, on its own time.
        AppSettings.updateUi { it.copy(miniPlayerTint = false) }
        LiquidScene.loadCovers(compose.activity)
        PlayerMorph.miniCover = null
        PlayerMorph.miniBar = null
    }

    @After fun tearDown() {
        AppSettings.updateUi { it.copy(miniPlayerTint = true) }
    }

    private fun advance(ms: Long) {
        var left = ms
        while (left > 0) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            compose.mainClock.advanceTimeByFrame()
            left -= 16
        }
    }

    @Test fun frames() {
        compose.mainClock.autoAdvance = false
        val current = mutableStateOf(LiquidScene.songs[0])
        val open = mutableStateOf(false)
        compose.setContent { LiquidScene.Screen(current, open) }
        advance(1_000)
        save("list")
        compose.onNodeWithTag("harbour").performClick()
        advance(96)
        save("row-tap-96ms")
        advance(304)
        save("row-tap-400ms")
        advance(1_200)
        compose.onNodeWithTag("card-lantern").performClick()
        advance(160)
        save("card-tap-160ms")
        advance(1_200)
        compose.runOnUiThread { open.value = true }
        advance(160)
        save("open-160ms")
        advance(400)
        save("open-560ms")
        advance(1_200)
        save("open")
        compose.runOnUiThread { open.value = false }
        advance(208)
        save("close-208ms")
        advance(1_500)
        save("closed")
    }

    private fun save(name: String) {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val file = File("build/screenshots/liquid-start/parity/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
