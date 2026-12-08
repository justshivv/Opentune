package com.opentune.ui.library

import android.graphics.Bitmap
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.reco.ListenerPortrait
import com.opentune.data.reco.ListenerPortrait.Trait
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

/** The listening profile page, filled and still empty, drawn to build/screenshots/profile. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h2400dp-xhdpi", application = android.app.Application::class)
class ListeningProfileScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val theme = ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false, seedColor = 0xFF6750A4.toInt(), pureBlack = false)

    @Before fun settings() = AppSettings.init(ApplicationProvider.getApplicationContext())

    private val hours = listOf(9, 6, 3, 1, 0, 0, 1, 4, 6, 5, 4, 3, 5, 4, 3, 4, 6, 8, 10, 12, 14, 18, 22, 16)

    private fun listening(plays: Int = hours.sum()) = ListenerPortrait.Listening(
        plays = plays, listenedMs = 61L * 3_600_000, activeDays = 71, songs = 412, artists = 96, newArtists = 23,
        firstListenShare = 0.31, finishShare = 0.74, skipShare = 0.18, repeatShare = 0.38, topArtistShare = 0.41,
        topArtists = listOf(
            ListenerPortrait.ArtistPlays("Phoebe Bridgers", 88), ListenerPortrait.ArtistPlays("Big Thief", 61),
            ListenerPortrait.ArtistPlays("Mitski", 44), ListenerPortrait.ArtistPlays("Low", 30), ListenerPortrait.ArtistPlays("Adrianne Lenker", 21),
        ),
        byPart = listOf(0.12, 0.14, 0.18, 0.56), byHour = hours, weekendShare = 0.33,
        sessions = 84, averageSessionMs = 41 * 60_000L, averageSessionSongs = 11.0,
    )

    private val engine = ListenerPortrait.Engine(
        learned = 640, moved = 0.27,
        shifts = listOf(
            ListenerPortrait.Shift("Songs that flow from this session", 0.7, 1.31),
            ListenerPortrait.Shift("Songs you skipped before", -2.2, -2.71),
            ListenerPortrait.Shift("Songs you've never played", 0.3, -0.12),
        ),
        discovery = 0.24, newArtistRate = 0.44, knownArtistRate = 0.76, smoothness = 1.87, songsRead = 1_284, soundReady = true,
        artistsKnown = 312, liked = 205,
        session = ListenerPortrait.Session(songs = 14, through = 11, skipped = 2, autoplaySkipStreak = 0, discovery = 0.22),
    )

    private fun show(portrait: ListenerPortrait) {
        compose.setContent {
            OpenTuneTheme(theme) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    ListeningProfileBody(portrait, PaddingValues(), still = true, onBack = {})
                }
            }
        }
        compose.waitForIdle()
    }

    @Test fun filled() {
        show(
            ListenerPortrait(
                listening(), listOf(Trait.EVENING, Trait.FINISHER, Trait.ON_REPEAT, Trait.MINOR_KEYS),
                ListenerPortrait.Sound(energy = 0.36, bpm = 112.0, minorShare = 0.64), engine,
            ),
        )
        compose.onNodeWithText("Evening listener").assertExists()
        compose.onNodeWithText("Tuned to you").assertExists()
        compose.onNodeWithText("Learned from 640 songs · 27% moved from where it started").assertExists()
        save("profile/filled")
    }

    @Test fun stillEmpty() {
        val fresh = ListenerPortrait.Engine(0, 0.0, emptyList(), 0.3, 0.5, 0.7, 1.0, 0, false, 3, 0, null)
        show(ListenerPortrait(listening(plays = 7), emptyList(), null, fresh))
        compose.onNodeWithText("Still getting to know you").assertExists()
        compose.onNodeWithText("Starting out").assertExists()
        compose.onNodeWithText("Still on its starting weights").assertExists()
        save("profile/empty")
    }

    private fun save(name: String) {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val file = File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
