package com.opentune.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.opentune.ui.theme.AppIcons
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The dock's raised glass lens always lands: whatever happened on the way (a tab picked
 * mid-flight, a press-and-drag, the dock folding or sliding away for a page), once things
 * settle the dock looks the same as a dock that was opened on that tab.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class DockLensSettlesTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private var selected by mutableStateOf<Int?>(0)
    private var inline by mutableStateOf(false)
    private var away by mutableStateOf(false)
    private var search by mutableStateOf(false)

    @Composable
    private fun tabs() = listOf(
        ChromeTab("Home", ImageVector.vectorResource(AppIcons.HomeOutline), ImageVector.vectorResource(AppIcons.Home)),
        ChromeTab("Radio", ImageVector.vectorResource(AppIcons.ExploreOutline), ImageVector.vectorResource(AppIcons.Explore)),
        ChromeTab("Podcasts", ImageVector.vectorResource(AppIcons.ExploreOutline), ImageVector.vectorResource(AppIcons.Explore)),
        ChromeTab("Library", ImageVector.vectorResource(AppIcons.LibraryMusicOutline), ImageVector.vectorResource(AppIcons.LibraryMusic)),
    )

    private fun show() = compose.setContent {
        MaterialTheme(lightColorScheme()) {
            Box(Modifier.fillMaxWidth().height(140.dp).background(Color.White).testTag("chrome")) {
                BottomChrome(
                    inline = inline,
                    tabs = tabs(),
                    selected = selected,
                    onSelect = { selected = it },
                    onExpand = { inline = false },
                    searchSelected = search,
                    onSearch = {},
                    mini = null,
                    dockAway = away,
                )
            }
        }
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(5_000)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
    }

    /** A picture of the window, drawn as it stands (as DockScreenshotTest draws it). */
    private fun picture(): Bitmap {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        return bitmap
    }

    /** How many pixels differ noticeably between two pictures of the same size. */
    private fun differing(a: Bitmap, b: Bitmap): Int {
        var n = 0
        for (y in 0 until a.height) for (x in 0 until a.width) {
            val p = a.getPixel(x, y)
            val q = b.getPixel(x, y)
            val d = maxOf(
                kotlin.math.abs((p shr 16 and 0xff) - (q shr 16 and 0xff)),
                kotlin.math.abs((p shr 8 and 0xff) - (q shr 8 and 0xff)),
                kotlin.math.abs((p and 0xff) - (q and 0xff)),
            )
            if (d > 24) n++
        }
        return n
    }

    /** A touch, with the clock running for it as it would on a phone (the long-press wait is timed on it). */
    private fun touch(block: androidx.compose.ui.test.TouchInjectionScope.() -> Unit) {
        compose.mainClock.autoAdvance = true
        compose.onNodeWithTag("chrome").performTouchInput(block)
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
    }

    private fun scenario(name: String, steps: () -> Unit) {
        selected = 0; inline = false; away = false; search = false
        settle()
        val home = picture()
        steps()
        selected = 0; inline = false; away = false; search = false
        settle()
        val after = picture()
        val diff = differing(home, after)
        // Kept to look at when it fails.
        if (diff >= 40) listOf("home" to home, "after" to after).forEach { (k, b) ->
            java.io.File("build/screenshots/lens-${name.filter { it.isLetter() }}-$k.png").apply { parentFile!!.mkdirs() }.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        assertTrue("$name: the dock didn't come back to rest ($diff pixels differ)", diff < 40)
    }

    @Test fun theLensAlwaysLands() {
        compose.mainClock.autoAdvance = false
        show()
        // Where each tab is, from the tabs themselves, in the chrome's own coordinates.
        val names = listOf("Home", "Radio", "Podcasts", "Library")
        val at = { i: Int ->
            val chrome = compose.onNodeWithTag("chrome").fetchSemanticsNode().boundsInRoot
            compose.onNodeWithText(names[i]).fetchSemanticsNode().boundsInRoot.center - chrome.topLeft
        }
        val slot = { i: Int -> at(i).x }
        val dockY = { at(0).y }

        scenario("Library, then Home") {
            selected = 3; compose.mainClock.advanceTimeBy(2_000)
        }
        scenario("Home picked while flying to Library") {
            selected = 3; compose.mainClock.advanceTimeBy(60)
        }
        scenario("Library opened, then a page hides the tabs") {
            selected = 3; compose.mainClock.advanceTimeBy(60)
            selected = null; away = true; compose.mainClock.advanceTimeBy(2_000)
        }
        scenario("Folded while flying") {
            selected = 3; compose.mainClock.advanceTimeBy(60)
            inline = true; compose.mainClock.advanceTimeBy(2_000)
        }
        scenario("Search opened while flying, then a tab") {
            selected = 3; compose.mainClock.advanceTimeBy(60)
            selected = null; search = true; compose.mainClock.advanceTimeBy(2_000)
            search = false; selected = 3; compose.mainClock.advanceTimeBy(60)
        }
        scenario("The app goes to the background while flying") {
            selected = 3; compose.mainClock.advanceTimeBy(60)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            selected = 0; compose.mainClock.advanceTimeBy(2_000)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        }
        scenario("Held and dragged to Library, let go there") {
            touch {
                down(Offset(slot(0), dockY()))
                advanceEventTime(400)
                moveTo(Offset(slot(3), dockY()))
                advanceEventTime(100)
                up()
            }
            compose.mainClock.advanceTimeBy(2_000)
            assertEquals("the drag opens Library", 3, selected)
        }
        scenario("Held on Library and let go without moving") {
            selected = 3; compose.mainClock.advanceTimeBy(2_000)
            touch {
                down(Offset(slot(3), dockY()))
                advanceEventTime(400)
                up()
            }
            compose.mainClock.advanceTimeBy(2_000)
        }
        scenario("Held and dragged past the last tab") {
            selected = 3; compose.mainClock.advanceTimeBy(2_000)
            touch {
                down(Offset(slot(3), dockY()))
                advanceEventTime(400)
                moveTo(Offset(slot(3) + 300f, dockY()))
                advanceEventTime(100)
                up()
            }
            compose.mainClock.advanceTimeBy(2_000)
        }
        scenario("Held, then the touch is cancelled") {
            selected = 3; compose.mainClock.advanceTimeBy(2_000)
            touch {
                down(Offset(slot(3), dockY()))
                advanceEventTime(400)
                moveTo(Offset(slot(2), dockY()))
                cancel()
            }
            compose.mainClock.advanceTimeBy(2_000)
        }
    }
}
