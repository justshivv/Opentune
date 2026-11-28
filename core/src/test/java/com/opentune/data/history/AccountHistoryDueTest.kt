package com.opentune.data.history

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountHistoryDueTest {
    private val minute = 60_000L
    private val now = 1_800_000_000_000L

    @Test fun neverReadIsDue() {
        assertTrue(AccountHistory.due(readAtMs = 0L, nowMs = now, saving = false))
        assertTrue(AccountHistory.due(readAtMs = 0L, nowMs = now, saving = true))
    }

    @Test fun onWifiItIsReadAgainAfterAFewMinutes() {
        assertFalse(AccountHistory.due(now - 4 * minute, now, saving = false))
        assertTrue(AccountHistory.due(now - 5 * minute, now, saving = false))
    }

    /** The page is some 160 KB: on mobile data a start of the app doesn't read it again within hours of the last. */
    @Test fun onMeteredItIsReadAgainAfterAFewHours() {
        assertFalse(AccountHistory.due(now - 5 * minute, now, saving = true))
        assertFalse(AccountHistory.due(now - 179 * minute, now, saving = true))
        assertTrue(AccountHistory.due(now - 180 * minute, now, saving = true))
    }

    @Test fun aClockSetBackDoesNotHoldItOffForever() {
        assertTrue(AccountHistory.due(now + 60 * minute, now, saving = true))
    }
}
