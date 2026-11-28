package com.opentune.ui.library

import org.junit.Assert.assertEquals
import org.junit.Test

/** How Library's quieter shortcuts are spread over rows. */
class LibraryShortcutsTest {
    @Test fun twoAcrossOnAPhone() {
        assertEquals(listOf(2, 2, 1), evenRows(5, 2))
        assertEquals(listOf(2, 2, 2), evenRows(6, 2))
    }

    @Test fun widerRowsAreFilledEvenly() {
        // Five at up to four across is three and two, not four and one.
        assertEquals(listOf(3, 2), evenRows(5, 4))
        assertEquals(listOf(3, 3), evenRows(6, 4))
        assertEquals(listOf(4, 3), evenRows(7, 4))
        assertEquals(listOf(5), evenRows(5, 6))
    }

    @Test fun noneShown() {
        assertEquals(emptyList<Int>(), evenRows(0, 2))
    }
}
