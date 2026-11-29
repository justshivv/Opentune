package com.opentune.ui.player

import android.app.Application
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeSettings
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

/**
 * As the player closes, its card shrinks down onto the mini player and lies over it, invisible
 * over the last stretch, until it has landed. A tap on the mini player in that time landed on
 * the card, that is on the closing player's own buttons, and the mini player never saw it.
 * So did a tap while a short pull up on the mini player settled back (the card is shown, tiny,
 * over the mini player for as long as the pull is).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class SheetCloseTapTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val song = Song("close-tap", "Quiet Orbit", "Tamsin Hollow", null, "2:58")
    private var open by mutableStateOf(true)
    private var opens = 0
    private var playerTaps = 0

    @Before fun setUp() {
        AppSettings.init(ApplicationProvider.getApplicationContext<Application>())
        PlayerMorph.sheetMorph = true
        PlayerMorph.sheetDrag = 0f
    }

    @After fun tearDown() {
        PlayerMorph.endPull()
        PlayerMorph.miniBar = null
        PlayerMorph.miniCover = null
        PlayerMorph.sheetDrag = 0f
    }

    private fun openPlayer() {
        opens++
        PlayerMorph.openSheet()
        open = true
    }

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                Box(Modifier.fillMaxSize()) {
                    MiniPlayer(
                        song, isPlaying = true, isBuffering = false, hasNext = true, progress = { 0.3f },
                        onTogglePlay = {}, onNext = {}, onPrevious = {}, onClick = ::openPlayer,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp).fillMaxWidth().height(64.dp).testTag("mini"),
                    )
                    PlayerSheet(open = open, onSettled = {}, onReopen = ::openPlayer) {
                        // The player: buttons all over it, as the real one has.
                        Box(Modifier.fillMaxSize().clickable { playerTaps++ })
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
    }

    private fun set(value: Boolean) {
        open = value
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeByFrame()
    }

    private fun tapMini() {
        compose.onNodeWithTag("mini").performTouchInput {
            down(Offset(width * 0.35f, centerY))
            advanceEventTime(40)
            up()
        }
        compose.mainClock.advanceTimeByFrame()
    }

    @Test fun aTapOnTheMiniPlayerWhileThePlayerClosesOntoItOpensIt() {
        show()
        for (afterMs in listOf(60L, 150L, 250L, 350L, 420L, 460L, 520L, 700L)) {
            set(false)
            compose.mainClock.advanceTimeBy(afterMs)
            val before = opens
            tapMini()
            assertEquals("a tap $afterMs ms into the close", before + 1, opens)
            assertTrue("open again after a tap $afterMs ms into the close", open)
            compose.mainClock.advanceTimeBy(2_000)
        }
        assertEquals("the closing player's own buttons took a tap", 0, playerTaps)
    }

    @Test fun aTapWhileAShortPullSettlesBackOpensThePlayer() {
        show()
        set(false)
        compose.mainClock.advanceTimeBy(2_000)
        val density = compose.activity.resources.displayMetrics.density
        // Up a little and let go: it settles back down.
        compose.onNodeWithTag("mini").performTouchInput {
            down(Offset(width * 0.35f, centerY))
            repeat(4) { moveBy(Offset(0f, -8f * density), 32) }
            advanceEventTime(200)
            up()
        }
        compose.mainClock.advanceTimeBy(48)
        assertEquals(0, opens)
        tapMini()
        assertEquals(1, opens)
        assertEquals(0, playerTaps)
    }

    /** Open, the player gets its taps as before. */
    @Test fun theOpenPlayerStillTakesItsTaps() {
        show()
        compose.onNodeWithTag("mini").performTouchInput {
            down(Offset(width * 0.35f, centerY - 400f))
            advanceEventTime(40)
            up()
        }
        compose.mainClock.advanceTimeBy(500)
        assertEquals(1, playerTaps)
        assertEquals(0, opens)
    }
}
