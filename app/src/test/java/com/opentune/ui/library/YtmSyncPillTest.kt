package com.opentune.ui.library

import com.opentune.data.library.YtmSync
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class YtmSyncPillTest {
    private val idle = YtmSync.Status()

    @Test fun saysWhatTheCheckIsDoingThenWhatItFound() {
        assertNull(ytmSyncLine(idle.copy(running = true, checking = true), false))
        assertNull(ytmSyncLine(idle.copy(running = true), false))
        assertEquals("Updating Gym · 2 of 3", ytmSyncLine(idle.copy(running = true, current = "Gym", index = 2, count = 3), false))
        assertEquals("Updating Gym", ytmSyncLine(idle.copy(running = true, current = "Gym", index = 1, count = 1), false))
        assertNull(ytmSyncLine(idle, true))
        assertEquals("1 song updated", ytmSyncLine(idle.copy(changed = 1), true))
        assertEquals("4 songs updated", ytmSyncLine(idle.copy(changed = 4), true))
    }

    @Test fun aFailedCheckSaysWhyAndNothingShowsOtherwise() {
        assertNull(ytmSyncLine(idle, false))
        assertEquals("Couldn't reach YouTube Music", ytmSyncLine(idle.copy(error = "Couldn't reach YouTube Music"), false))
        assertEquals("Couldn't reach YouTube Music", ytmSyncLine(idle.copy(error = "Couldn't reach YouTube Music"), true))
    }
}
