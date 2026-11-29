package com.opentune.ui.components

import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A short row pulled past its end, as Library's switch is: its buttons answer while it springs back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class RubberBandTapTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun aTapLandsWhileTheRowSpringsBack() {
        lateinit var state: LazyListState
        var taps = 0
        compose.setContent {
            CompositionLocalProvider(LocalOverscrollFactory provides RubberBandOverscrollFactory) {
                state = rememberLazyListState()
                LazyRow(Modifier.width(300.dp).height(56.dp).testTag("row"), state) {
                    items(5) { i ->
                        Text("Pill $i", Modifier.width(120.dp).padding(8.dp).then(if (i == 1) Modifier.testTag("pill").clickable { taps++ } else Modifier))
                    }
                }
            }
        }
        compose.mainClock.autoAdvance = false
        // Pulled past the start and let go: the row bounces back on its own.
        compose.onNodeWithTag("row").performTouchInput { swipeRight(startX = left + 20f, endX = right - 20f, durationMillis = 200) }
        compose.mainClock.advanceTimeBy(48)
        // A moment later, still mid-bounce, the list no longer counts as scrolling,
        compose.mainClock.advanceTimeBy(16)
        assertFalse("the row still counted as scrolling mid-bounce", state.isScrollInProgress)
        // and a tap on a pill is a tap, not a "stop".
        compose.onNodeWithTag("pill").performClick()
        compose.mainClock.advanceTimeBy(16)
        assertEquals(1, taps)
    }
}
