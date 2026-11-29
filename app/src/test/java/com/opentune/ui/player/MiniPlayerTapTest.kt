package com.opentune.ui.player

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import com.opentune.ui.theme.OpenTuneTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A finger never lands perfectly still: a tap on a phone moves a pixel or two before it lifts.
 * The mini player's pull up to open took any upward pixel as the start of a pull, consumed it,
 * and so cancelled the tap under it; let go, the "pull" was far
 * short of opening and settled back, and the tap did nothing.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class MiniPlayerTapTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val song = Song("mini-tap", "Paper Comet", "Odile Varga", null, "3:12")
    private var opens = 0
    private var nexts = 0

    @Before fun setUp() {
        AppSettings.init(ApplicationProvider.getApplicationContext<Application>())
        PlayerMorph.sheetMorph = true
    }

    @After fun tearDown() {
        PlayerMorph.endPull()
        PlayerMorph.pullFlingPx = 0f
        PlayerMorph.miniBar = null
        PlayerMorph.miniCover = null
    }

    private fun show(round: Boolean) {
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                Box(Modifier.fillMaxSize()) {
                    MiniPlayer(
                        song, isPlaying = true, isBuffering = false, hasNext = true, progress = { 0.3f },
                        onTogglePlay = {}, onNext = { nexts++ }, onPrevious = {}, onClick = { opens++ },
                        inline = round,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(12.dp)
                            .then(if (round) Modifier.size(56.dp) else Modifier.fillMaxWidth().height(64.dp))
                            .testTag("mini"),
                    )
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
    }

    /** A tap on the title, the finger moving [wobble] before it lifts. */
    private fun tap(wobble: Offset) {
        compose.onNodeWithTag("mini").performTouchInput {
            down(Offset(width * 0.35f, centerY))
            moveBy(wobble, 16)
            advanceEventTime(30)
            up()
        }
        compose.mainClock.advanceTimeBy(1_000)
    }

    @Test fun aTapThatWobblesUpOpensThePlayer() {
        show(round = false)
        tap(Offset(0f, -2f))
        assertEquals(1, opens)
    }

    @Test fun aTapThatWobblesUpAndSidewaysOpensThePlayer() {
        show(round = false)
        tap(Offset(3f, -4f))
        assertEquals(1, opens)
    }

    @Test fun aTapOnTheRoundMiniPlayerThatWobblesUpOpensThePlayer() {
        show(round = true)
        tap(Offset(0f, -2f))
        assertEquals(1, opens)
    }

    @Test fun aStillTapOpensThePlayer() {
        show(round = false)
        tap(Offset.Zero)
        assertEquals(1, opens)
    }

    /** The sideways swipe to skip, drifting up a little on the way as thumbs do, is still a skip. */
    @Test fun aSidewaysSwipeThatDriftsUpStillSkips() {
        show(round = false)
        compose.onNodeWithTag("mini").performTouchInput {
            down(Offset(width * 0.7f, centerY))
            repeat(12) { moveBy(Offset(-50f, -1f), 16) }
            up()
        }
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(1, nexts)
        assertEquals(0, opens)
    }

    /** The pull itself is untouched: far enough up opens, a short one settles back. */
    @Test fun aPullUpStillOpensAndAShortOneDoesNot() {
        show(round = false)
        val density = compose.activity.resources.displayMetrics.density
        compose.onNodeWithTag("mini").performTouchInput {
            down(Offset(width * 0.35f, centerY))
            repeat(10) { moveBy(Offset(0f, -12f * density), 16) }
            up()
        }
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(1, opens)

        compose.onNodeWithTag("mini").performTouchInput {
            down(Offset(width * 0.35f, centerY))
            repeat(5) { moveBy(Offset(0f, -8f * density), 32) }
            advanceEventTime(200)
            up()
        }
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals(1, opens)
    }
}
