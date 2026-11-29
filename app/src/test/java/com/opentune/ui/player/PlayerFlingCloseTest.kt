package com.opentune.ui.player

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.performTouchInput
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.library.LibraryStore
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.PageLayout
import com.opentune.data.settings.SoundSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.LyricsState
import com.opentune.ui.components.PlayerMorph
import com.opentune.ui.components.PlayerSheet
import com.opentune.ui.theme.OpenTuneTheme
import org.junit.After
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
 * A quick flick down closes the player wherever it starts on the cover page, also while the
 * player is still growing out of the mini player and in the first second after it has.
 *
 * Two things lost it. While the card grew, the drag's own velocity was measured in the moving,
 * growing card and came out a fraction of the finger's, or upward, so the flick settled back.
 * And about a second after opening, the lyrics and queue are laid out under the cover page for a
 * few frames before being put away; where the cover page has nothing of its own to touch, the
 * lists under it took the swipe and scrolled, invisible.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = Application::class)
class PlayerFlingCloseTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val song = Song("fling", "Lantern Weather", "Corin Ashby", null, "3:41")
    private val lyrics = LyricsState.Found(
        Lyrics.Synced(
            (0 until 30).map { i -> LyricLine(1_000L + i * 4_000L, 4_500L + i * 4_000L, "Lantern line $i over the water", emptyList(), false) },
            "test",
        ),
    )
    private var open by mutableStateOf(false)
    private var closes = 0

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        AppSettings.init(context)
        LibraryStore.init(context)
        PlayerMorph.playerCover = null
        PlayerMorph.lastPlayerCover = null
        PlayerMorph.flying = false
        PlayerMorph.sheetDrag = 0f
        // Where the mini player sits on this screen, above the dock.
        PlayerMorph.miniBar = Rect(36f, 2300f, 1197f, 2492f)
    }

    @After fun tearDown() {
        PlayerMorph.miniBar = null
        PlayerMorph.sheetDrag = 0f
        PlayerMorph.sheetMorph = false
    }

    private fun state(ui: InterfaceSettings) = PlayerUiState(
        song = song, isPlaying = true, isSounding = true, isBuffering = false, hasNext = true,
        shuffle = false, repeatMode = Player.REPEAT_MODE_OFF, durationMs = 221_000,
        lyrics = lyrics, queue = List(20) { song.copy(videoId = "q$it", title = "Queued tune $it") }, currentIndex = 0, upNext = emptyList(),
        sound = SoundSettings(), theme = ThemeSettings(), source = null, ui = ui,
    )

    private fun show(morph: Boolean, ui: InterfaceSettings = InterfaceSettings()) {
        PlayerMorph.sheetMorph = morph
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                val actions = PlayerActions({}, {}, {}, {}, {}, {}, {}, {}, { closes++; open = false })
                if (morph) PlayerSheet(open = open, onSettled = {}) {
                    PlayerLayout(state(ui), { 92_000L }, { 0L }, actions)
                } else if (open) Box(Modifier.fillMaxSize()) {
                    PlayerLayout(state(ui), { 92_000L }, { 0L }, actions)
                }
            }
        }
        compose.mainClock.advanceTimeBy(500)
    }

    private fun openTo(value: Boolean) {
        open = value
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
    }

    /** A quick flick: 300 px down in four steps 8 ms apart, about 9,000 px a second. */
    private fun flick(at: Offset) {
        compose.onAllNodes(isRoot())[0].performTouchInput {
            down(at)
            repeat(4) { moveBy(Offset(0f, 75f), 8) }
            up()
        }
        compose.mainClock.advanceTimeBy(1_500)
    }

    private val screen get() = compose.activity.window.decorView.let { Offset(it.width.toFloat(), it.height.toFloat()) }

    /**
     * Where a point [fx], [fy] of the full-size player is on screen while the card is part of
     * the way up, or null when the card doesn't show it yet.
     */
    private fun onCard(fx: Float, fy: Float): Offset? {
        val k = PlayerMorph.sheetProgress?.invoke()?.coerceIn(0f, 1f) ?: return null
        val mini = PlayerMorph.miniBar!!
        val (w, h) = screen
        val top = mini.top * (1f - k)
        val left = mini.left * (1f - k)
        val s = (mini.width + (w - mini.width) * k) / w
        val height = mini.height + (h - mini.height) * k
        val y = fy * h * s
        if (y > height - 60f) return null
        return Offset(left + fx * w * s, top + y)
    }

    @Test fun aFlickDownWhileThePlayerGrowsOpenClosesIt() {
        show(morph = true)
        var tried = 0
        val misses = mutableListOf<String>()
        for (waitMs in listOf(150L, 200L, 250L, 300L, 400L)) for ((fx, fy) in listOf(0.5f to 0.3f, 0.3f to 0.62f, 0.15f to 0.8f)) {
            openTo(true)
            compose.mainClock.advanceTimeBy(waitMs)
            val at = onCard(fx, fy)
            if (at == null) { openTo(false); compose.mainClock.advanceTimeBy(1_500); continue }
            val before = closes
            tried++
            flick(at)
            if (closes == before) { misses += "$waitMs ms at ($fx, $fy)"; openTo(false); compose.mainClock.advanceTimeBy(1_500) }
        }
        assertTrue("only $tried flicks landed on the card", tried >= 10)
        assertEquals("flicks that didn't close: $misses", emptyList<String>(), misses)
    }

    private fun flickJustAfterOpening(morph: Boolean, ui: InterfaceSettings) {
        show(morph, ui)
        val (w, h) = screen
        val misses = mutableListOf<String>()
        // A second after the tap: the card is up, and the lists are being laid out under the cover page.
        for (waitMs in listOf(950L, 1_050L, 1_150L)) for (fy in listOf(0.2f, 0.35f, 0.5f, 0.58f, 0.64f, 0.7f)) for (fx in listOf(0.06f, 0.5f, 0.94f)) {
            openTo(true)
            compose.mainClock.advanceTimeBy(waitMs)
            val before = closes
            flick(Offset(w * fx, h * fy))
            if (closes == before) { misses += "$waitMs ms at ($fx, $fy)"; openTo(false); compose.mainClock.advanceTimeBy(1_500) }
        }
        assertEquals("flicks that didn't close: $misses", emptyList<String>(), misses)
    }

    @Test fun aFlickDownJustAfterOpeningClosesItAnywhereOnTheCoverPage() = flickJustAfterOpening(true, InterfaceSettings())

    @Test fun aFlickDownJustAfterOpeningClosesItInThePosterLayout() = flickJustAfterOpening(true, InterfaceSettings(pageLayout = PageLayout.POSTER))

    @Test fun aFlickDownJustAfterOpeningClosesItWithMotionReduced() = flickJustAfterOpening(false, InterfaceSettings())

    @Test fun aFlickDownJustAfterOpeningClosesItWithLiquidSongStart() {
        AppSettings.updateUi { it.copy(liquidSongStart = true) }
        try { flickJustAfterOpening(true, InterfaceSettings(liquidSongStart = true)) } finally { AppSettings.updateUi { it.copy(liquidSongStart = false) } }
    }

    /** The thresholds for an unhurried drag are as they were: short of 140 dp settles back, past it closes. */
    @Test fun aSlowDragClosesOnlyPastItsLine() {
        show(morph = true)
        openTo(true)
        compose.mainClock.advanceTimeBy(2_000)
        val (w, h) = screen
        val density = compose.activity.resources.displayMetrics.density
        // 100 dp at about 400 dp a second, held still before letting go.
        compose.onAllNodes(isRoot())[0].performTouchInput {
            down(Offset(w / 2, h * 0.3f))
            repeat(25) { moveBy(Offset(0f, 4f * density), 10) }
            advanceEventTime(120)
            up()
        }
        compose.mainClock.advanceTimeBy(1_500)
        assertEquals(0, closes)
        // 200 dp, slowly.
        compose.onAllNodes(isRoot())[0].performTouchInput {
            down(Offset(w / 2, h * 0.3f))
            repeat(50) { moveBy(Offset(0f, 4f * density), 10) }
            advanceEventTime(120)
            up()
        }
        compose.mainClock.advanceTimeBy(1_500)
        assertEquals(1, closes)
    }
}
