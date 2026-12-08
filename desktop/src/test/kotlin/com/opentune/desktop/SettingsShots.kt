package com.opentune.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import java.io.File
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Settings, each group's pane in a tall picture of its own and its search, in dark
 * and light, for looking at the rows below the first screenful without a display. Off unless asked for:
 * ./gradlew :desktop:test --tests '*SettingsShots*' -Dopentune.shots=/some/folder
 */
class SettingsShots {
    private val folder = System.getProperty("opentune.shots")?.takeIf { it.isNotBlank() }?.let(::File)

    private fun shoot(name: String, width: Int, height: Int, waitMs: Long = 3_000, content: @Composable () -> Unit) {
        val scene = ImageComposeScene(width, height, Density(1.5f)) { content() }
        val start = System.nanoTime()
        var at = 0L
        // Let loading finish and animations settle, drawing as time passes.
        while (at < waitMs) {
            scene.render(System.nanoTime() - start)
            Thread.sleep(50)
            at = (System.nanoTime() - start) / 1_000_000
        }
        val image = scene.render(System.nanoTime() - start)
        folder!!.mkdirs()
        File(folder, "$name.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
    }

    /** The page, opened on [group] (by name) and with [query] typed in its search. */
    @Composable
    private fun Page(group: String? = null, query: String = "") = DesktopTheme {
        Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalPageTop provides TOP_BAR_HEIGHT) { SettingsPage(start = group, startQuery = query) }
        }
    }

    @Test fun settings() {
        assumeTrue(folder != null)
        AppSettings.init(appContext)
        shotVault()
        AppSettings.updateTheme { it.copy(mode = ThemeMode.DARK) }
        // Each group's pane, tall enough for all its rows.
        listOf("LOOK" to 2200, "PLAYBACK" to 1300, "SOURCES" to 2200, "SOUND" to 1500, "LYRICS" to 2000, "ACCOUNTS" to 2000, "SERVER" to 1000, "ABOUT" to 1600)
            .forEach { (g, h) -> shoot("settings-${g.lowercase()}-dark", 1600, h) { Page(g) } }
        shoot("settings-narrow-dark", 900, 1800) { Page("PLAYBACK") }
        // Search: the groups that hold the words, all shown, the rows found lit.
        shoot("settings-search-dark", 1600, 1600) { Page(query = "sleep") }
        shoot("settings-search-none", 1200, 800) { Page(query = "zzzz") }
        AppSettings.updateTheme { it.copy(mode = ThemeMode.LIGHT) }
        shoot("settings-look-light", 1600, 2200) { Page("LOOK") }
        shoot("settings-accounts-light", 1600, 2000) { Page("ACCOUNTS") }
        shoot("settings-search-light", 1600, 1400) { Page(query = "lyrics") }
        shoot("settings-narrow-light", 900, 1400) { Page("SOUND") }
        AppSettings.updateTheme { it.copy(mode = ThemeMode.DARK) }
        // The audio sources group alone, as DesktopShots draws it.
        shoot("settings-sources", 900, 1400) {
            DesktopTheme {
                Surface(color = MaterialTheme.colorScheme.background, modifier = Modifier.fillMaxSize()) {
                    Box(Modifier.verticalScroll(rememberScrollState()).padding(24.dp).widthIn(max = 760.dp)) { SourcesSection() }
                }
            }
        }
    }
}
