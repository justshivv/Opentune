package com.opentune.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.opentune.data.settings.DockLens
import com.opentune.data.settings.DockMotion
import com.opentune.ui.theme.AppIcons
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The dock in a window narrower than it and Search together, as during a zero-width measure
 * while the phone unlocks: it lays out, takes a press-and-drag, moves to another tab and folds
 * without throwing (a negative width made the layout throw, which closed the app and stopped
 * the music).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class DockNarrowTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var width by mutableStateOf(0.dp)
    private var motion by mutableStateOf(DockMotion.MINIMIZE)
    private var lens by mutableStateOf(DockLens.STRETCH)
    private var inline by mutableStateOf(false)
    private var selected by mutableIntStateOf(0)

    @Composable
    private fun tabs() = listOf(
        ChromeTab("Home", ImageVector.vectorResource(AppIcons.HomeOutline), ImageVector.vectorResource(AppIcons.Home)),
        ChromeTab("Explore", ImageVector.vectorResource(AppIcons.ExploreOutline), ImageVector.vectorResource(AppIcons.Explore)),
        ChromeTab("Library", ImageVector.vectorResource(AppIcons.LibraryMusicOutline), ImageVector.vectorResource(AppIcons.LibraryMusic)),
    )

    private fun show() = compose.setContent {
        MaterialTheme(darkColorScheme()) {
            key(width, motion, lens) {
                Box(Modifier.width(width).height(200.dp)) {
                    BottomChrome(
                        inline = inline,
                        tabs = tabs(),
                        selected = selected,
                        onSelect = { selected = it },
                        onExpand = { inline = false },
                        searchSelected = false,
                        onSearch = {},
                        mini = { _, m -> Box(m) },
                        motion = motion,
                        lens = lens,
                    )
                }
            }
        }
    }

    private fun exercise(w: Dp) {
        DockMotion.entries.forEach { m ->
            DockLens.entries.forEach { l ->
                width = w; motion = m; lens = l; inline = false; selected = 0
                compose.waitForIdle()
                // A press held past the long-press wait, then dragged across: the lens follows the finger.
                compose.onRoot().performTouchInput {
                    down(center)
                    advanceEventTime(400)
                    moveBy(Offset(30f, 0f))
                    advanceEventTime(100)
                    moveBy(Offset(-60f, 0f))
                    up()
                }
                compose.waitForIdle()
                // Another tab, so the lens flies over; then folded, and open again.
                selected = 2
                compose.mainClock.advanceTimeBy(300)
                inline = true
                compose.mainClock.advanceTimeBy(1_000)
                inline = false
                compose.waitForIdle()
            }
        }
    }

    @Test fun zeroWide() { show(); exercise(0.dp) }

    @Test fun sixtyWide() { show(); exercise(60.dp) }

    @Test fun theOpenDockKeepsItsWidthWhereThereIsRoom() {
        // A phone's window less the chrome's side padding: all of it but Search and its gap.
        assertEquals(387.dp - CHROME_TAB_HEIGHT - 10.dp, dockWidth(387.dp))
        assertEquals(DOCK_INSET * 2, dockWidth(0.dp))
        assertEquals(DOCK_INSET * 2, dockWidth(60.dp))
    }
}
