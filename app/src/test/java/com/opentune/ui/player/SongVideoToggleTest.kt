package com.opentune.ui.player

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.GlassStyle
import com.opentune.ui.components.LocalBackdrop
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The player's Song | Video switch, in glass; pictures to build/screenshots/song-video. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h300dp-xxhdpi", application = android.app.Application::class)
class SongVideoToggleTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private val before = AppSettings.ui.value

    @After fun back() = AppSettings.updateUi { before }

    @Test fun itShowsWhatPlaysAndTellsATap() {
        var video by mutableStateOf(false)
        val asked = mutableListOf<Boolean>()
        compose.setContent { MaterialTheme { SongVideoToggle(video, { asked += it; video = it }) } }
        compose.onNodeWithText("Song").assertIsSelected()
        compose.onNodeWithText("Video").assertIsNotSelected().performClick()
        compose.onNodeWithText("Video").assertIsSelected().performClick()
        compose.onNodeWithText("Song").performClick()
        // A tap on the side already on asks for nothing.
        assertEquals(listOf(true, false), asked)
        // Both halves are the same width, so the lit one never changes size.
        fun width(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().size.width
        assertEquals(width("Song").toFloat(), width("Video").toFloat(), 1f)
    }

    @Test fun pictures() {
        var dark by mutableStateOf(true)
        var style by mutableStateOf(0)
        compose.setContent {
            MaterialTheme(if (dark) darkColorScheme() else lightColorScheme()) {
                val backdrop = rememberLayerBackdrop()
                Box(Modifier.fillMaxSize()) {
                    val ends = if (dark) listOf(Color(0xFF7A2C4E), Color(0xFF1C3A6B), Color(0xFF0E5C4A)) else listOf(Color(0xFFF2B8CC), Color(0xFFBBD2F5), Color(0xFFB6E8D8))
                    Box(Modifier.fillMaxSize().layerBackdrop(backdrop).background(Brush.linearGradient(ends)))
                    CompositionLocalProvider(LocalBackdrop provides backdrop.takeIf { style < 2 }) {
                        Column(Modifier.padding(40.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
                            SongVideoToggle(false, {})
                            SongVideoToggle(true, {})
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) { SongVideoToggle(true, {}, isEpisode = true) }
                        }
                    }
                }
            }
        }
        for ((i, name) in listOf("liquid", "frosted", "solid").withIndex()) for (d in listOf(true, false)) {
            AppSettings.updateUi { it.copy(glassStyle = if (i == 0) GlassStyle.WEB else GlassStyle.LIQUID, reduceBlur = i == 2) }
            style = i; dark = d
            compose.waitForIdle()
            val view = compose.activity.window.decorView
            val shot = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            // As the phone draws it: the glass's shaders need the hardware renderer.
            var copied = -1
            android.view.PixelCopy.request(compose.activity.window, shot, { copied = it }, android.os.Handler(android.os.Looper.getMainLooper()))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(android.view.PixelCopy.SUCCESS, copied)
            File("build/screenshots/song-video/$name-${if (d) "dark" else "light"}.png").apply { parentFile!!.mkdirs() }.outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
