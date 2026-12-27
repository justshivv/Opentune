package com.opentune.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import com.materialkolor.dynamicColorScheme
import com.opentune.data.settings.PaletteStyleOption
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import java.util.concurrent.FutureTask

/**
 * The theme's colours for the first frame, worked out on a thread of their own while the app
 * starts. They are some hundred searches through a colour space: a moment once Android has
 * compiled the app, but on the first opens after an install or an update it hasn't, and the
 * first frame waited for them.
 */
internal object EarlyScheme {
    private data class Key(val seed: Color, val dark: Boolean, val black: Boolean, val style: PaletteStyleOption)

    private class Early(val key: Key, val work: FutureTask<ColorScheme>)

    @Volatile private var early: Early? = null

    /** Called as the app starts, once settings are read. [systemDark] is the phone's own dark theme. */
    fun start(settings: ThemeSettings, systemDark: Boolean) {
        val dark = when (settings.mode) {
            ThemeMode.SYSTEM -> systemDark
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
        val key = Key(Color(settings.seedColor), dark, settings.pureBlack, settings.paletteStyle)
        val work = FutureTask { make(key) }
        early = Early(key, work)
        Thread(work, "startup-theme").apply { isDaemon = true }.start()
    }

    /** The scheme for these choices: the one started early when it's the same, else made here. */
    fun of(seed: Color, dark: Boolean, black: Boolean, style: PaletteStyleOption): ColorScheme {
        val key = Key(seed, dark, black, style)
        val ready = early?.takeIf { it.key == key }?.let { runCatching { it.work.get() }.getOrNull() }
        return ready ?: make(key)
    }

    private fun make(key: Key): ColorScheme = schemeFrom(key.seed, key.dark, key.black, key.style.toPaletteStyle())
}

private val oneAtATime = Any()

/**
 * A scheme made from [seed], one at a time: the library keeps what it has worked out in caches
 * shared by every scheme and not made for threads, and two made at once came out with some of
 * each other's colours. Every scheme in the app is made here, since [EarlyScheme] has its own thread.
 */
internal fun schemeFrom(seed: Color, dark: Boolean, black: Boolean, style: PaletteStyle): ColorScheme =
    synchronized(oneAtATime) { dynamicColorScheme(seedColor = seed, isDark = dark, isAmoled = black, style = style) }

/** [schemeFrom], kept until one of the choices changes. */
@Composable
internal fun rememberScheme(seed: Color, dark: Boolean, black: Boolean, style: PaletteStyle): ColorScheme =
    remember(seed, dark, black, style) { schemeFrom(seed, dark, black, style) }
