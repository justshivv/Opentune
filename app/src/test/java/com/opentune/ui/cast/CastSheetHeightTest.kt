package com.opentune.ui.cast

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.opentune.cast.Cast
import com.opentune.cast.CastTarget
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-w360dp-h800dp", application = android.app.Application::class)
class CastSheetHeightTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Suppress("UNCHECKED_CAST")
    private fun found(devices: List<CastTarget>) {
        val field = Cast::class.java.getDeclaredField("_devices").apply { isAccessible = true }
        (field.get(Cast) as MutableStateFlow<List<CastTarget>>).value = devices
    }

    /** The sheet opens before anything is found: what comes in later must still be reachable. */
    @Test fun theSheetPullsUpOnceSpeakersAreFound() {
        // The search's radar never stands still.
        compose.mainClock.autoAdvance = false
        compose.setContent { MaterialTheme { CastSheet {} } }
        compose.mainClock.advanceTimeBy(3_000)
        found(List(14) { CastTarget("$it", "Speaker $it", CastTarget.Kind.MUSIC_ASSISTANT, "192.0.2.1") })
        compose.mainClock.advanceTimeBy(1_000)
        val handle = compose.onNodeWithContentDescription("Sheet drag handle")
        handle.performTouchInput { down(center); repeat(20) { moveBy(androidx.compose.ui.geometry.Offset(0f, -60f)) }; up() }
        compose.mainClock.advanceTimeBy(2_000)
        val top = handle.getUnclippedBoundsInRoot().top
        assertTrue("the sheet's top is at $top", top < 100.dp)
    }
}
