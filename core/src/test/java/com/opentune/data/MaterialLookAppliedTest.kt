package com.opentune.data

import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.ListBackground
import com.opentune.data.settings.PageButtons
import com.opentune.data.settings.SettingsState
import com.opentune.data.settings.SheetStyle
import com.opentune.data.settings.ThemeSettings
import com.opentune.data.settings.materialLookApplied
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Material look sets a flat, blur-free look in one go, and gives back the user's own when turned off. */
class MaterialLookAppliedTest {
    @Test fun turningItOnSetsTheFlatLook() {
        val on = materialLookApplied(SettingsState(), true)
        assertTrue(on.ui.materialLook)
        assertTrue(on.ui.reduceBlur)
        assertFalse(on.ui.frostedTopEdge)
        assertFalse(on.ui.coverGlow)
        assertTrue(on.ui.solidSystemBars)
        assertEquals(SheetStyle.THEME, on.ui.sheetStyle)
        assertEquals(ListBackground.PLAIN, on.ui.listBackground)
        assertEquals(PageButtons.ACCENT, on.ui.pageButtons)
        assertTrue(on.ui.wavySeekbar)
        assertFalse(on.theme.pureBlack)
        assertTrue(on.theme.dynamicColor)
        assertFalse(on.theme.colorFromArtwork)
    }

    @Test fun turningItOffGivesBackTheUsersLook() {
        val mine = SettingsState(
            ui = InterfaceSettings().copy(sheetStyle = SheetStyle.SOLID, listBackground = ListBackground.COVER, coverGlow = false),
        )
        val off = materialLookApplied(materialLookApplied(mine, true), false)
        assertFalse(off.ui.materialLook)
        assertNull(off.ui.materialSnapshot)
        assertEquals(mine.ui, off.ui)
        assertEquals(mine.theme, off.theme)
    }

    @Test fun theWavySeekBarComesBackAsItWas() {
        val wavy = SettingsState(ui = InterfaceSettings().copy(wavySeekbar = true))
        assertTrue(materialLookApplied(materialLookApplied(wavy, true), false).ui.wavySeekbar)
        val flat = SettingsState(ui = InterfaceSettings().copy(wavySeekbar = false))
        assertFalse(materialLookApplied(materialLookApplied(flat, true), false).ui.wavySeekbar)
    }

    @Test fun pureBlackComesBackAsItWas() {
        val black = SettingsState(theme = ThemeSettings(pureBlack = true))
        assertTrue(materialLookApplied(materialLookApplied(black, true), false).theme.pureBlack)
        val tinted = SettingsState(theme = ThemeSettings(pureBlack = false))
        assertFalse(materialLookApplied(materialLookApplied(tinted, true), false).theme.pureBlack)
    }

    @Test fun liteModeKeepsTheSeekBarStill() {
        val lite = SettingsState(ui = InterfaceSettings().copy(liteMode = true, wavySeekbar = false))
        assertFalse(materialLookApplied(lite, true).ui.wavySeekbar)
    }

    @Test fun turningItOnTwiceKeepsTheFirstSnapshot() {
        val mine = SettingsState(ui = InterfaceSettings().copy(listBackground = ListBackground.COVER))
        val twice = materialLookApplied(materialLookApplied(mine, true), true)
        assertEquals(ListBackground.COVER, materialLookApplied(twice, false).ui.listBackground)
    }

    @Test fun turningItOffWhenItWasNeverOnChangesNothing() {
        val mine = SettingsState(ui = InterfaceSettings().copy(reduceBlur = true))
        assertEquals(mine, materialLookApplied(mine, false))
    }
}
