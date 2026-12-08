package com.opentune.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.playback.ShuffleMode
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.data.settings.materialLookApplied
import com.opentune.ui.player.GlassToggle
import com.opentune.ui.player.MiniPlayer
import com.opentune.ui.player.ModesPill
import com.opentune.ui.player.PlayerControls
import com.opentune.ui.player.SeekBar
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.OpenTuneTheme
import com.opentune.ui.theme.PlayerTheme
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
 * The Material look in Material 3 Expressive's style, drawn to build/screenshots/expressive so it
 * can be looked over: the player's buttons (playing, paused, loading), the dock with the mini
 * player in dark and light, Home's and Library's tonal cards, and switches and loading.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class ExpressiveLookScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    /** A purple seed, as a wallpaper might give; not pure black, as the Material look sets it. */
    private val theme = ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false, seedColor = 0xFF6750A4.toInt(), pureBlack = false)

    @Before fun materialLookOn() {
        AppSettings.init(ApplicationProvider.getApplicationContext())
        AppSettings.updateAll { materialLookApplied(it, true) }
    }

    @After fun materialLookOff() {
        AppSettings.updateAll { materialLookApplied(it, false) }
    }

    @Composable
    private fun tabs() = listOf(
        ChromeTab("Home", ImageVector.vectorResource(AppIcons.HomeOutline), ImageVector.vectorResource(AppIcons.Home)),
        ChromeTab("Explore", ImageVector.vectorResource(AppIcons.ExploreOutline), ImageVector.vectorResource(AppIcons.Explore)),
        ChromeTab("Podcasts", ImageVector.vectorResource(AppIcons.Podcasts), ImageVector.vectorResource(AppIcons.Podcasts)),
        ChromeTab("Library", ImageVector.vectorResource(AppIcons.LibraryMusicOutline), ImageVector.vectorResource(AppIcons.LibraryMusic)),
    )

    /** The bottom of the full player: the wavy bar, the button group, and the round and pill buttons under it. */
    @Test fun playerControls() {
        var playing by mutableStateOf(true)
        var buffering by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            PlayerTheme(seed = Color(0xFF3F7FBF), settings = theme) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp)) {
                        SeekBar({ 83_000L }, { 120_000L }, 214_000L, onSeek = {}, wavy = true, playing = playing)
                        Spacer(Modifier.height(8.dp))
                        PlayerControls(playing, buffering, true, { playing = !playing }, {}, {})
                        Spacer(Modifier.height(18.dp))
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            GlassToggle(ImageVector.vectorResource(AppIcons.Lyrics), "Lyrics", true, {})
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                ModesPill(ShuffleMode.ON, false, 0, {}, {})
                            }
                            GlassToggle(ImageVector.vectorResource(AppIcons.FormatListBulleted), "Queue", false, {})
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithContentDescription("Pause").assertExists()
        save("expressive/player-playing")
        playing = false
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithContentDescription("Play").assertExists()
        save("expressive/player-paused")
        // The corners on their way round after the tap, a few frames apart.
        compose.runOnUiThread { playing = true }
        var at = 0L
        for (t in listOf(48L, 96L, 160L, 260L)) {
            compose.mainClock.advanceTimeBy(t - at)
            at = t
            save("expressive/player-morph-$t")
        }
        compose.mainClock.advanceTimeBy(1_000)
        buffering = true
        compose.mainClock.advanceTimeBy(1_500)
        save("expressive/player-loading")
    }

    @Test fun dockDark() = dock(dark = true, "expressive/dock-dark")

    @Test fun dockLight() = dock(dark = false, "expressive/dock-light")

    private fun dock(dark: Boolean, name: String) {
        val song = Song("x", "Run For Roses", "NMIXX", null)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenTuneTheme(theme.copy(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT)) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
                        BottomChrome(
                            inline = false,
                            tabs = tabs(),
                            selected = 0,
                            onSelect = {},
                            onExpand = {},
                            searchSelected = false,
                            onSearch = {},
                            mini = { inline, m ->
                                MiniPlayer(song, isPlaying = true, isBuffering = false, hasNext = true, progress = { 0.4f },
                                    onTogglePlay = {}, onNext = {}, onPrevious = {}, onClick = {}, modifier = m, inline = inline)
                            },
                        )
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        save(name)
    }

    /** Picking Library: the tonal pill springing over from Home, frame by frame. */
    @Test fun dockPick() {
        var selected by mutableStateOf(0)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenTuneTheme(theme) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 24.dp)) {
                        BottomChrome(inline = false, tabs = tabs(), selected = selected, onSelect = { selected = it }, onExpand = {},
                            searchSelected = false, onSearch = {}, mini = null)
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        selected = 3
        var at = 0L
        for (t in listOf(60L, 140L, 240L, 400L, 1_500L)) {
            compose.mainClock.advanceTimeBy(t - at)
            at = t
            save("expressive/dock-pick-$t")
        }
    }

    /** Home's mixes and streak pills on plain cards, the switches and the segmented picker. */
    @Test fun tonalCards() {
        val songs = List(8) { Song("v$it", "Song $it", "Artist $it", null) }
        val mixes = listOf("Chill mix", "Workout mix", "Throwback mix", "Focus mix").mapIndexed { i, t ->
            com.opentune.data.history.DailyMixes.Mix("m$i", t, "Artist 1, Artist 2 and more", songs)
        }
        compose.setContent {
            OpenTuneTheme(theme) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Column {
                        com.opentune.ui.home.StreakPills(listOf(
                            com.opentune.data.history.Streaks.Badge.DayStreak(12),
                            com.opentune.data.history.Streaks.Badge.NewArtists(4),
                            com.opentune.data.history.Streaks.Badge.ArtistHours("NMIXX", 3),
                        ))
                        com.opentune.ui.home.MixesShelf(mixes, com.opentune.ui.browse.SongActions(null, false, { _, _, _, _ -> }, {}, {}))
                        Row(Modifier.padding(20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            com.opentune.ui.components.AppSwitch(true, {})
                            com.opentune.ui.components.AppSwitch(false, {})
                        }
                        com.opentune.ui.components.PillSegmented(listOf("Small", "Medium", "Large"), "Medium", { it }, {},
                            Modifier.padding(horizontal = 20.dp))
                    }
                }
            }
        }
        compose.waitForIdle()
        save("expressive/home-cards")
    }

    @Test fun libraryTiles() = library(dark = true, "expressive/library")

    @Test fun libraryTilesLight() = library(dark = false, "expressive/library-light")

    /** A warm seed, as a sunset or wood wallpaper gives: the surfaces stay graphite, the accent stays bright. */
    @Test fun libraryTilesWarm() = library(dark = true, "expressive/library-warm", seed = 0xFF9C4A3E.toInt())

    @Test fun libraryTilesWarmLight() = library(dark = false, "expressive/library-warm-light", seed = 0xFF9C4A3E.toInt())

    private fun library(dark: Boolean, name: String, seed: Int = theme.seedColor) {
        com.opentune.data.library.LibraryStore.init(ApplicationProvider.getApplicationContext())
        listOf("Lub", "Old Hindi Romantic Songs", "Throwback Workout", "Late night drive", "Punjabi hits", "Ghazals").forEachIndexed { i, name ->
            com.opentune.data.library.LibraryStore.createPlaylist(name, Song("v$i", "Song $i", "Artist $i", null))
        }
        val nav = com.opentune.ui.library.LibraryNav({}, {}, {}, {}, {}, {}, {}, {}, {})
        compose.setContent {
            OpenTuneTheme(theme.copy(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, seedColor = seed)) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    com.opentune.ui.library.LibraryScreen(PaddingValues(), com.opentune.ui.browse.SongActions(null, false, { _, _, _, _ -> }, {}, {}), nav)
                }
            }
        }
        compose.waitForIdle()
        save(name)
    }

    /** The Expressive loading indicator a page shows while it loads, a few moments apart. */
    @Test fun loading() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenTuneTheme(theme) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) {
                        com.opentune.ui.theme.AppLoading()
                    }
                }
            }
        }
        for (t in listOf(100L, 400L)) {
            compose.mainClock.advanceTimeBy(t)
            save("expressive/loading-$t")
        }
    }

    private fun save(name: String) {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val file = File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
