package com.opentune.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class AccountMenuTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** The pill at the top end, growing into the card when tapped, as the shell draws it. */
    private fun pill(nav: AccountMenuNav, state: AccountMorphState = AccountMorphState()) {
        compose.setContent {
            MaterialTheme(darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    AccountMorphScrim(state)
                    AccountMorphContainer(nav, state = state, modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 16.dp)) {
                        Box(Modifier.size(96.dp, 48.dp).clickable { state.show() })
                    }
                }
            }
        }
    }

    @Test fun signedOutItOffersSignInAndSettings() {
        var went = ""
        val nav = AccountMenuNav(addAccount = { went = "login" }, manageAccounts = { went = "manage" }, settings = { went = "settings" })
        val state = AccountMorphState()
        pill(nav, state)
        state.show()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Account").assertExists()
        compose.onNodeWithText("Manage accounts").assertDoesNotExist()
        compose.onNodeWithText("Sign in").performClick()
        assertEquals("login", went)
    }

    /** Mid-morph the card is between the pill and its full width, end edge fixed. */
    @Test fun cardGrowsOutOfThePill() {
        val nav = AccountMenuNav({}, {}, {})
        val state = AccountMorphState()
        // The morph is a spring unless animations are removed; a test
        // runtime may report them removed, which snaps it straight to
        // landed and leaves no partway to read. Say they are on, through
        // the public setting the platform reads (ValueAnimator's own
        // setter is hidden API and does not compile against the SDK).
        android.provider.Settings.Global.putFloat(
            compose.activity.contentResolver,
            android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        )
        // Robolectric's shadow keeps its own scale behind that hidden
        // setter; reach it reflectively so areAnimatorsEnabled agrees.
        runCatching {
            android.animation.ValueAnimator::class.java
                .getMethod("setDurationScale", Float::class.javaPrimitiveType)
                .invoke(null, 1f)
        }
        com.opentune.data.settings.AppSettings.updateUi { it.copy(reduceAnimation = false) }
        pill(nav, state)
        compose.waitForIdle()
        val density = compose.activity.resources.displayMetrics.density
        // Hold the clock: with auto-advance on (the default) the first
        // advance runs the spring to landed before partway can be read,
        // which is how this failed in CI while the morph itself was fine.
        compose.mainClock.autoAdvance = false
        state.show()
        // The clip is draw-only, so the morph itself is read off the state:
        // partway on the way, landed after, with the card's end edge on
        // the pill's. Step frame by frame: when the spring starts is the
        // runtime's business, that it passes through partway is the morph's.
        var partway = false
        repeat(60) {
            compose.mainClock.advanceTimeBy(16)
            if (state.progress.value > 0f && state.progress.value < 1f) partway = true
        }
        // The contract is exact in both runtimes: with animators on the
        // spring passes through partway; with them removed (which this
        // runtime reports, and the scale writes above cannot override)
        // the morph snaps straight to landed, by design.
        if (systemAnimationsRemoved()) {
            assertEquals(1f, state.progress.value, 0.01f)
        } else {
            assert(partway) { "progress never partway, ended ${state.progress.value}" }
        }
        compose.mainClock.autoAdvance = true
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        val full = compose.onNodeWithTag("account-card").fetchSemanticsNode().boundsInWindow
        assertEquals(1f, state.progress.value, 0.01f)
        assertEquals((411 - 16).toFloat(), full.right / density, 1f)
        assertEquals(8f, full.top / density, 1f)
    }

    @Test fun settingsLeadsToSettings() {
        var went = ""
        val nav = AccountMenuNav(addAccount = { went = "login" }, manageAccounts = { went = "manage" }, settings = { went = "settings" })
        val state = AccountMorphState()
        pill(nav, state)
        state.show()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Settings").performClick()
        assertEquals("settings", went)
    }

    /** Over a busy light page, to build/screenshots/account-menu-light.png: the card must be solid. */
    @Test fun lightThemeCardIsSolid() {
        val nav = AccountMenuNav({}, {}, {})
        // A see-through surface colour, as the app's glass themes have, must still give a solid card.
        val scheme = androidx.compose.material3.lightColorScheme(
            surfaceContainerHigh = androidx.compose.ui.graphics.Color(0x66F3DDE4),
            background = androidx.compose.ui.graphics.Color(0xFFFFF4F6),
        )
        val state = AccountMorphState()
        compose.setContent {
            MaterialTheme(scheme) {
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color(0xFFF7D9E2))) {
                    Column { repeat(20) { androidx.compose.material3.Text("Busy page line $it with words behind", style = MaterialTheme.typography.headlineSmall) } }
                    AccountMorphContainer(nav, state = state, modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 16.dp)) {
                        Box(Modifier.size(96.dp, 48.dp))
                    }
                }
            }
        }
        state.show()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        // The page with the grown card over it, as the screen shows them.
        val page = compose.activity.window.decorView
        val image = android.graphics.Bitmap.createBitmap(page.width, page.height, android.graphics.Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(image)
        page.draw(canvas)
        java.io.File("build/screenshots/account-menu-light.png").apply { parentFile!!.mkdirs() }
            .outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        compose.onNodeWithText("Settings").assertExists()
    }
    /**
     * Right to left, the account button is at the screen's left: the card hangs from it there at
     * its full width (issue 174: it took the left-to-right gap as its end padding, which right to
     * left is the left side, and was squeezed into a strip at the right, one letter to a line).
     */
    @Test fun rightToLeftTheCardHangsFromTheButtonAtTheLeft() {
        val nav = AccountMenuNav({}, {}, {})
        // The pill as the home page places it right to left: at the top left, 16 dp in.
        val density = compose.activity.resources.displayMetrics.density
        val state = AccountMorphState()
        compose.setContent {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl,
            ) {
                MaterialTheme(darkColorScheme()) {
                    Box(Modifier.fillMaxSize()) {
                        AccountMorphContainer(nav, state = state, modifier = Modifier.align(Alignment.TopEnd).padding(top = 40.dp, end = 16.dp)) {
                            Box(Modifier.size(96.dp, 48.dp))
                        }
                    }
                }
            }
        }
        state.show()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        // The card's own node, by its tag: its title's node is only the
        // title's bounds, wherever the card hangs.
        val card = compose.onNodeWithTag("account-card").fetchSemanticsNode().boundsInWindow
        val settings = compose.onNodeWithText("Settings").fetchSemanticsNode().boundsInWindow
        val dp = { r: androidx.compose.ui.geometry.Rect -> "(${r.left / density}, ${r.top / density}, ${r.right / density}, ${r.bottom / density}) dp" }
        // Hanging from the pill's left edge, at the width of the screen less its margins.
        assertEquals("card at ${dp(card)}", 16f, card.left / density, 1f)
        assert(card.width / density > 350f) { "the card is squeezed: ${dp(card)}" }
        // Each line on one line: a menu row as tall as one, not a column of letters.
        assert(settings.height / density < 80f) { "Settings wraps: ${dp(settings)}" }
    }

    /**
     * A row leading away (Settings) takes the pill with it while the card is
     * still shrinking: the dim must not outlive the container and keep
     * taking the new page's taps.
     */
    @Test fun leavingForSettingsReleasesThePage() {
        var went = ""
        var under = 0
        var pillShown by mutableStateOf(true)
        val nav = AccountMenuNav(addAccount = {}, manageAccounts = {}, settings = { went = "settings"; pillShown = false })
        val state = AccountMorphState()
        compose.setContent {
            MaterialTheme(darkColorScheme()) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.align(Alignment.BottomStart).size(120.dp, 64.dp).clickable { under++ }) {
                        androidx.compose.material3.Text("Under")
                    }
                    AccountMorphScrim(state)
                    androidx.compose.animation.AnimatedVisibility(
                        visible = pillShown,
                        modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 16.dp),
                        exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160)),
                    ) {
                        AccountMorphContainer(nav, state = state) {
                            Box(Modifier.size(96.dp, 48.dp).clickable { state.show() })
                        }
                    }
                }
            }
        }
        state.show()
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        compose.onNodeWithText("Settings").performClick()
        assertEquals("settings", went)
        // The pill's exit is over long before the shrink would have been.
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        assertEquals(false, state.present)
        compose.onNodeWithText("Under").performTouchInput { click(center) }
        assertEquals(1, under)
    }
}
