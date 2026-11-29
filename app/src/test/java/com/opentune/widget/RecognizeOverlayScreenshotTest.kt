package com.opentune.widget

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.recognize.Recognized
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The card over other apps, drawn over a made-up video app: listening, a result, no match and
 * a refused microphone, in dark and light. Saved to build/screenshots/recognize-overlay.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class RecognizeOverlayScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val song = Recognized("Lanterns Over Kestrel Bay", "The Marrow Hours", "Saltwater Radio", "https://cover/kestrel", null)

    @Before fun setUp() {
        AppSettings.init(compose.activity)
        val engine = FakeImageLoaderEngine.Builder()
            .intercept({ it is String && it.contains("cover") }, android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR, intArrayOf(0xFFF2994A.toInt(), 0xFF7B2FF7.toInt()),
            ).asImage())
            .build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(compose.activity).components { add(engine) }.build())
    }

    @Test fun cards() {
        compose.mainClock.autoAdvance = false
        var mode by mutableStateOf(ThemeMode.DARK)
        var card by mutableStateOf<RecognizeOverlay.Card>(RecognizeOverlay.Card.Listening())
        var still by mutableStateOf(false)
        compose.setContent {
            FakeVideoApp {
                OpenTuneTheme(ThemeSettings(mode = mode, colorFromArtwork = false)) {
                    RecognizeCard(card, level = { 0.62f }, still = still, actions = RecognizeCardActions(), modifier = Modifier.padding(horizontal = 12.dp, vertical = 40.dp))
                }
            }
        }
        val states = listOf(
            "listening" to RecognizeOverlay.Card.Listening(),
            "found" to RecognizeOverlay.Card.Found(song),
            "no-match" to RecognizeOverlay.Card.NoMatch,
            "refused" to RecognizeOverlay.Card.Failed("Android didn't let NepTune listen over this app", openApp = true),
        )
        for (m in listOf(ThemeMode.DARK, ThemeMode.LIGHT)) {
            for ((name, c) in states) {
                settle { mode = m; card = c }
                save("${m.name.lowercase()}-$name")
            }
        }
        // Reduce animation: the orb holds still, no rings.
        settle { mode = ThemeMode.DARK; still = true; card = RecognizeOverlay.Card.Listening(late = true) }
        save("dark-listening-still")
    }

    /** Changes what's drawn, then lets it recompose and every change of state finish. */
    private fun settle(change: () -> Unit) {
        compose.runOnUiThread(change)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeBy(1_400)
        compose.waitForIdle()
    }

    private fun save(name: String) {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val file = File("build/screenshots/recognize-overlay/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

/** Somebody else's video app under the card: a playing video and its title, all made up. */
@Composable
private fun FakeVideoApp(card: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Color(0xFF0F0F0F))) {
        Column {
            Spacer(Modifier.height(28.dp))
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 9f)
                    .background(Brush.linearGradient(listOf(Color(0xFF1B3A4B), Color(0xFF3E1F47), Color(0xFFB5523B)))),
            ) {
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(3.dp).background(Color(0x55FFFFFF)))
                Box(Modifier.align(Alignment.BottomStart).fillMaxWidth(0.38f).height(3.dp).background(Color(0xFFFF2D2D)))
            }
            Column(Modifier.padding(14.dp)) {
                Text("Night drive through Varrow Pass, full live set", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text("Ostrander Live · 48K views · 2 days ago", color = Color(0xFFAAAAAA), fontSize = 12.sp)
                Spacer(Modifier.height(14.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(36.dp).background(Color(0xFF5C6BC0), CircleShape))
                    Spacer(Modifier.width(10.dp))
                    Text("Ostrander Live", color = Color.White, fontSize = 14.sp)
                }
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Like", "Share", "Save", "Clip").forEach {
                        Box(Modifier.widthIn(min = 64.dp).background(Color(0xFF272727), RoundedCornerShape(18.dp)).padding(horizontal = 14.dp, vertical = 8.dp)) {
                            Text(it, color = Color.White, fontSize = 13.sp)
                        }
                    }
                }
                repeat(4) {
                    Spacer(Modifier.height(16.dp))
                    Row {
                        Box(Modifier.width(150.dp).aspectRatio(16f / 9f).background(Color(0xFF2A2A2A), RoundedCornerShape(8.dp)))
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Box(Modifier.fillMaxWidth(0.9f).height(12.dp).background(Color(0xFF2E2E2E), RoundedCornerShape(4.dp)))
                            Spacer(Modifier.height(8.dp))
                            Box(Modifier.fillMaxWidth(0.5f).height(10.dp).background(Color(0xFF262626), RoundedCornerShape(4.dp)))
                        }
                    }
                }
            }
        }
        card()
    }
}
