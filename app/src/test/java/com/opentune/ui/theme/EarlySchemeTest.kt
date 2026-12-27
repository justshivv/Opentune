package com.opentune.ui.theme

import androidx.compose.ui.graphics.Color
import com.materialkolor.PaletteStyle
import com.opentune.data.settings.PaletteStyleOption
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** The colours worked out early are the ones the theme would have made itself. */
class EarlySchemeTest {
    @Test fun theEarlySchemeIsUsedForTheSameChoices() {
        val theme = ThemeSettings(mode = ThemeMode.SYSTEM, pureBlack = true, paletteStyle = PaletteStyleOption.TonalSpot)
        EarlyScheme.start(theme, systemDark = true)
        val seed = Color(theme.seedColor)
        val early = EarlyScheme.of(seed, dark = true, black = true, style = PaletteStyleOption.TonalSpot)
        assertSame(early, EarlyScheme.of(seed, dark = true, black = true, style = PaletteStyleOption.TonalSpot))
        assertEquals(schemeFrom(seed, dark = true, black = true, style = PaletteStyle.TonalSpot).toString(), early.toString())
    }

    @Test fun anythingElseIsMadeAfresh() {
        val theme = ThemeSettings(mode = ThemeMode.LIGHT)
        EarlyScheme.start(theme, systemDark = true)
        val other = Color(0xFF2266CC)
        val made = EarlyScheme.of(other, dark = false, black = false, style = PaletteStyleOption.Vibrant)
        assertEquals(schemeFrom(other, dark = false, black = false, style = PaletteStyle.Vibrant).toString(), made.toString())
        // Light was chosen, whatever the phone's own theme is.
        val seed = Color(theme.seedColor)
        val light = EarlyScheme.of(seed, dark = false, black = theme.pureBlack, style = theme.paletteStyle)
        assertSame(light, EarlyScheme.of(seed, dark = false, black = theme.pureBlack, style = theme.paletteStyle))
    }

    /** The library's caches are shared and not made for threads: schemes made at once must not mix. */
    @Test fun schemesMadeOnSeveralThreadsKeepTheirOwnColours() {
        val seeds = listOf(0xFFCC2020, 0xFF2040CC, 0xFF20A060, 0xFFE0B020).map { Color(it) }
        fun make(i: Int) = schemeFrom(seeds[i % 4], dark = i % 2 == 0, black = false, style = PaletteStyle.TonalSpot).toString()
        val alone = (0 until 4).map(::make)
        val pool = Executors.newFixedThreadPool(4)
        try {
            pool.invokeAll((0 until 80).map { i -> Callable { i to make(i) } }).forEach { done ->
                val (i, scheme) = done.get()
                assertEquals(alone[i % 4], scheme)
            }
        } finally {
            pool.shutdown()
        }
    }
}
