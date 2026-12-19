package com.opentune.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockSlidesAwayTest {
    @Test fun dockPagesKeepTheDock() {
        listOf("home", "explore", "podcasts", "library", "search").forEach {
            assertFalse(it, dockSlidesAwayOn(it))
        }
    }

    @Test fun everyOtherPageSlidesItAway() {
        listOf("liked", "downloads", "playlist/{id}", "settings?page={page}", "history", "wrapped").forEach {
            assertTrue(it, dockSlidesAwayOn(it))
        }
    }

    @Test fun noRouteKeepsTheDock() {
        assertFalse(dockSlidesAwayOn(null))
    }
}
