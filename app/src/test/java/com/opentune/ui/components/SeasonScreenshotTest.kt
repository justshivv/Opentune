package com.opentune.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.opentune.data.Season
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The opening in each season, the snow over a page and Santa, to build/screenshots/season. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class SeasonScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun winter() = opening(Season.WINTER)
    @Test fun spring() = opening(Season.SPRING)
    @Test fun summer() = opening(Season.SUMMER)
    @Test fun rainy() = opening(Season.RAINY)
    @Test fun autumn() = opening(Season.AUTUMN)

    /** The season isn't known at the first frame on a cold start: it joins in, and the opening ends when it would have. */
    @Test fun aSeasonThatComesLateHoldsNothingUp() {
        compose.mainClock.autoAdvance = false
        var season by mutableStateOf<Season?>(null)
        var done = false
        compose.setContent { OpeningReveal(onDive = {}, onDone = { done = true }, icon = com.opentune.ui.settings.AppIcon.Classic, season = { season }) }
        compose.mainClock.advanceTimeBy(500)
        val before = shot()
        season = Season.RAINY
        compose.mainClock.advanceTimeBy(500)
        assertFalse(done)
        assertNotEquals("the rain never came", before.getPixel(40, before.height - 40), shot().getPixel(40, before.height - 40))
        compose.mainClock.advanceTimeBy(1_300)
        assertTrue("the opening ran on", done)
    }

    /** Snow falls over the page, then stops, and the page is as it was. */
    @Test fun snowFallsForAWhileAndStops() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            Box(Modifier.fillMaxSize().background(Color(0xFF101014))) { Snowfall(page = 1, dark = true) }
        }
        val clear = shot()
        compose.mainClock.advanceTimeBy(6_000)
        val snowing = shot()
        save(snowing, "season/in-app")
        assertFalse(clear.sameAs(snowing))
        compose.mainClock.advanceTimeBy(26_000)
        assertTrue("still snowing", clear.sameAs(shot()))
    }

    @Test fun santaWaves() {
        compose.mainClock.autoAdvance = false
        val times = listOf(0.15f, 0.5f, 1.2f, 1.6f, 2f, REST)
        compose.setContent {
            val hat = remember { Path() }
            Box(Modifier.fillMaxSize().background(Color(0xFF26262C))) {
                Canvas(Modifier.fillMaxSize()) {
                    times.forEachIndexed { i, t ->
                        val w = size.width / 2f
                        drawContext.canvas.save()
                        drawContext.canvas.translate((i % 2) * w, (i / 2) * w)
                        drawContext.canvas.scale(0.5f, 0.5f)
                        santa(hat, t)
                        drawContext.canvas.restore()
                    }
                }
            }
        }
        save(shot(), "season/santa")
    }

    /** Drops fly off the account button and run down it, then it's dry again; with motion reduced two just sit there. */
    @Test fun theAccountButtonSweats() {
        compose.mainClock.autoAdvance = false
        var dark by mutableStateOf(true)
        var still by mutableStateOf(false)
        var opened = 0
        compose.setContent {
            androidx.compose.material3.MaterialTheme(if (dark) androidx.compose.material3.darkColorScheme() else androidx.compose.material3.lightColorScheme()) {
                val registry = remember { TabPillRegistry() }
                Box(Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background)) {
                    androidx.compose.runtime.CompositionLocalProvider(LocalTabPill provides registry) {
                        rememberTabPill { GlassIconButton(androidx.compose.ui.graphics.vector.ImageVector.vectorResource(com.opentune.ui.theme.AppIcons.GraphicEq), "Listen", {}) }
                    }
                    TabPillBar(registry, page = registry.specs.keys.firstOrNull(), visible = true, onOpenSettings = { opened++ }, reduceMotion = false, sweat = true, santaStill = still)
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        fun corner() = shot().let { Bitmap.createBitmap(it, it.width - 420, 0, 420, 480) }
        val dry = corner()
        val frames = (1..11).map { compose.mainClock.advanceTimeBy(if (it == 1) 700 else 380); corner() }
        val sheet = Bitmap.createBitmap(420 * 4, 480 * 3, Bitmap.Config.ARGB_8888)
        (listOf(dry) + frames).forEachIndexed { i, b -> android.graphics.Canvas(sheet).drawBitmap(b, (i % 4) * 420f, (i / 4) * 480f, null) }
        save(sheet, "season/sweat")
        assertTrue("never sweated", frames.count { !it.sameAs(dry) } > 6)
        compose.mainClock.advanceTimeBy(2_500)
        assertTrue("still wet", dry.sameAs(corner()))
        still = true
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(300)
        val sitting = corner()
        assertFalse("nothing with motion reduced", dry.sameAs(sitting))
        compose.mainClock.advanceTimeBy(20_000)
        assertTrue("moved with motion reduced", sitting.sameAs(corner()))
        dark = false
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(300)
        save(corner(), "season/sweat-still-light")
    }

    /** On the button itself, dark and light: he covers none of its buttons, and a tap on him is a tap on the account. */
    @Test fun santaSitsOnTheAccountButton() {
        var dark by mutableStateOf(true)
        var opened = 0
        compose.setContent {
            androidx.compose.material3.MaterialTheme(if (dark) androidx.compose.material3.darkColorScheme() else androidx.compose.material3.lightColorScheme()) {
                val registry = remember { TabPillRegistry() }
                Box(Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background)) {
                    androidx.compose.runtime.CompositionLocalProvider(LocalTabPill provides registry) {
                        rememberTabPill { GlassIconButton(androidx.compose.ui.graphics.vector.ImageVector.vectorResource(com.opentune.ui.theme.AppIcons.GraphicEq), "Listen", {}) }
                    }
                    TabPillBar(registry, page = registry.specs.keys.firstOrNull(), visible = true, onOpenSettings = { opened++ }, reduceMotion = false, santa = true, santaStill = true)
                }
            }
        }
        compose.waitForIdle()
        save(shot(), "season/santa-dark")
        dark = false
        compose.waitForIdle()
        save(shot(), "season/santa-light")
        val pill = compose.onNodeWithTag(TAB_PILL_TAG).fetchSemanticsNode().boundsInRoot
        val dp = compose.density.density
        // His beard, over the top of the account button.
        compose.onRoot().performTouchInput { click(androidx.compose.ui.geometry.Offset(pill.right - 24f * dp, pill.top + 10f * dp)) }
        compose.waitForIdle()
        assertTrue("Santa took the tap", opened == 1)
    }

    private fun opening(season: Season) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            var on by remember { mutableStateOf(true) }
            Box(Modifier.fillMaxSize().background(Color(0xFF1D3B5A))) {
                if (on) OpeningReveal(onDive = {}, onDone = { on = false }, icon = com.opentune.ui.settings.AppIcon.Classic, season = { season })
            }
        }
        var at = 0L
        listOf(150L, 600, 1200, 1500, 1750, 2000).forEach { t ->
            compose.mainClock.advanceTimeBy(t - at)
            at = t
            save(shot(), "season/${season.name.lowercase()}-${"%04d".format(t)}")
        }
    }

    private fun shot(): Bitmap {
        val view = compose.activity.window.decorView
        return Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(android.graphics.Canvas(it)) }
    }

    private fun save(bitmap: Bitmap, name: String) {
        val file = File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
