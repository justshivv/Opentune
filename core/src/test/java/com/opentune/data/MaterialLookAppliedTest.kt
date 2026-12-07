package com.opentune.data

import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.ListBackground
import com.opentune.data.settings.PageButtons
import com.opentune.data.settings.SettingsState
import com.opentune.data.settings.SheetStyle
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
