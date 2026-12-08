package com.opentune.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WindowLayoutTest {
    @Test fun widthClassesFollowMaterialsBreakpoints() {
        assertEquals(WidthClass.COMPACT, WidthClass.of(320))
        assertEquals(WidthClass.COMPACT, WidthClass.of(599))
        assertEquals(WidthClass.MEDIUM, WidthClass.of(600))
        assertEquals(WidthClass.MEDIUM, WidthClass.of(839))
        assertEquals(WidthClass.EXPANDED, WidthClass.of(840))
        assertEquals(WidthClass.EXPANDED, WidthClass.of(1280))
    }

    @Test fun pageBleedIsTheRoomBesideThePageBox() {
        val ltr = androidx.compose.ui.unit.LayoutDirection.Ltr
        val rtl = androidx.compose.ui.unit.LayoutDirection.Rtl
        // A phone on its side: the rail's gutter only, the page out to the end edge.
        assertEquals(96 to 0, PageBleed.around(891, 96, 0, 840, ltr))
        // A tablet on its side: the column centred in what the rail leaves, room either side of it.
        assertEquals(268 to 172, PageBleed.around(1280, 96, 0, 840, ltr))
        // With the docked player at the end.
        assertEquals(96 to 404, PageBleed.around(1280, 96, 404, 840, ltr))
        // Right to left the rail is on the right, and so is the start.
        assertEquals(268 to 172, PageBleed.around(1280, 96, 0, 840, rtl))
        // Every pixel of the window is the page's or its bleed's.
        for (w in listOf(700, 891, 1001, 1280, 1281)) for (end in listOf(0, 96, 404)) {
            val (s, e) = PageBleed.around(w, 96, end, 840, ltr)
            assertEquals(w, s + e + minOf(w - 96 - end, 840))
        }
    }

    @Test fun phonesKeepTheDock() {
        val playing = appLayout(411, 891, hasSong = true)
        assertEquals(NavChrome.DOCK, playing.nav)
        assertEquals(NowPlaying.DOCK, playing.nowPlaying)
        assertNull(playing.contentMaxWidthDp)
        assertFalse(playing.sidePlayer)
        assertEquals(NowPlaying.NONE, appLayout(411, 891, hasSong = false).nowPlaying)
        // Just short of medium, still a phone.
        assertEquals(NavChrome.DOCK, appLayout(599, 900, hasSong = true).nav)
    }

    @Test fun mediumGetsTheRailAndAMiniPlayerUnderThePage() {
        val l = appLayout(700, 900, hasSong = true)
        assertEquals(WidthClass.MEDIUM, l.width)
        assertEquals(NavChrome.RAIL, l.nav)
        assertEquals(NowPlaying.BAR, l.nowPlaying)
        assertEquals(720, l.contentMaxWidthDp)
        assertFalse("a medium window never docks the player", l.sidePlayer)
        assertEquals(NowPlaying.NONE, appLayout(700, 900, hasSong = false).nowPlaying)
    }

    @Test fun expandedDocksThePlayerWhileASongIsLoaded() {
        val l = appLayout(1280, 800, hasSong = true)
        assertEquals(WidthClass.EXPANDED, l.width)
        assertEquals(NavChrome.RAIL, l.nav)
        assertEquals(NowPlaying.PANE, l.nowPlaying)
        assertTrue(l.sidePlayer)

        val idle = appLayout(1280, 800, hasSong = false)
        assertEquals(NavChrome.RAIL, idle.nav)
        assertEquals(NowPlaying.NONE, idle.nowPlaying)
        assertFalse(idle.sidePlayer)
    }

    @Test fun theFoldedPaneIsAStripAndStillDocked() {
        val l = appLayout(1280, 800, hasSong = true, paneCollapsed = true)
        assertEquals(NowPlaying.STRIP, l.nowPlaying)
        assertTrue("the strip opens the pane, not the full-screen player", l.sidePlayer)
        // Folding means nothing where there's no pane.
        assertEquals(NowPlaying.BAR, appLayout(700, 900, hasSong = true, paneCollapsed = true).nowPlaying)
        assertEquals(NowPlaying.DOCK, appLayout(411, 891, hasSong = true, paneCollapsed = true).nowPlaying)
    }

    @Test fun aPhoneOnItsSideIsTooShortForThePane() {
        val l = appLayout(891, 411, hasSong = true)
        assertEquals(WidthClass.EXPANDED, l.width)
        assertEquals(NavChrome.RAIL, l.nav)
        assertEquals(NowPlaying.BAR, l.nowPlaying)
        assertFalse(l.sidePlayer)
        assertEquals(NowPlaying.PANE, appLayout(891, SIDE_PLAYER_MIN_HEIGHT_DP, hasSong = true).nowPlaying)
    }

    @Test fun settingsTurnEachPartOff() {
        val noSide = appLayout(1280, 800, hasSong = true, sidePlayer = false)
        assertEquals(NavChrome.RAIL, noSide.nav)
        assertEquals(NowPlaying.BAR, noSide.nowPlaying)
        assertFalse(noSide.sidePlayer)

        val phoneLike = appLayout(1280, 800, hasSong = true, wideLayout = false)
        assertEquals(NavChrome.DOCK, phoneLike.nav)
        assertEquals(NowPlaying.DOCK, phoneLike.nowPlaying)
        assertNull(phoneLike.contentMaxWidthDp)
    }

    @Test fun gridsKeepTwoColumnsOnPhonesAndGrowWider() {
        // Explore's grid inside its 12dp margins.
        assertEquals(2, gridColumns(320f - 24))
        assertEquals(2, gridColumns(411f - 24))
        assertEquals(2, gridColumns(599f - 24))
        assertEquals(3, gridColumns(720f - 24))
        assertEquals(4, gridColumns(1000f))
        assertEquals(2, gridColumns(0f))
    }

    @Test fun phonesKeepThePhonesPagesEitherWayUp() {
        assertEquals(PageSpread.PHONE, appLayout(411, 891, hasSong = true).spread)
        assertEquals(PageSpread.PHONE, appLayout(411, 891, hasSong = false).spread)
        // On its side a phone is wide (expanded, with the rail) but short: still a phone's pages.
        assertEquals(PageSpread.PHONE, appLayout(891, 411, hasSong = true).spread)
        assertEquals(PageSpread.PHONE, appLayout(891, 411, hasSong = false).spread)
        assertEquals(PageSpread.PHONE, appLayout(1280, 800, hasSong = true, wideLayout = false).spread)
        assertEquals(PageSpread.PHONE, appLayout(0, 0, hasSong = false).spread)
    }

    @Test fun aTabletOnItsSideSetsListsBesideTheirHeaders() {
        // Beside the docked player the page has 780dp; without a song, its 840dp column.
        assertEquals(PageSpread.SIDE_BY_SIDE, appLayout(1280, 880, hasSong = true).spread)
        assertEquals(PageSpread.SIDE_BY_SIDE, appLayout(1280, 880, hasSong = false).spread)
        assertEquals(PageSpread.SIDE_BY_SIDE, appLayout(1280, 880, hasSong = true, paneCollapsed = true).spread)
        // An unfolded foldable on its side: room for both with nothing playing; beside the
        // docked player the page is a phone's width and keeps a phone's layout.
        assertEquals(PageSpread.SIDE_BY_SIDE, appLayout(841, 673, hasSong = false).spread)
        assertEquals(PageSpread.PHONE, appLayout(841, 673, hasSong = true).spread)
    }

    @Test fun uprightLargeScreensGetTheRoomyPage() {
        assertEquals(PageSpread.ROOMY, appLayout(673, 841, hasSong = true).spread)
        assertEquals(PageSpread.ROOMY, appLayout(800, 1280, hasSong = true).spread)
        assertEquals(PageSpread.ROOMY, appLayout(880, 1280, hasSong = false).spread)
        // Upright beside the docked player the page is a phone's width, so it keeps a phone's layout.
        assertEquals(NowPlaying.PANE, appLayout(880, 1280, hasSong = true).nowPlaying)
        assertEquals(PageSpread.PHONE, appLayout(880, 1280, hasSong = true).spread)
    }

}
