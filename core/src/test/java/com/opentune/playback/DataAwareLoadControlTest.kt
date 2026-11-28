package com.opentune.playback

import com.opentune.playback.DataAwareLoadControl.Companion.NEXT_SONG_LEAD_US
import com.opentune.playback.DataAwareLoadControl.Companion.RESUME_WINDOW_US
import com.opentune.playback.DataAwareLoadControl.Companion.SAVING_AHEAD_US
import com.opentune.playback.DataAwareLoadControl.Companion.mayFetch
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DataAwareLoadControlTest {
    private val second = 1_000_000L

    @Test fun onWifiTheSongPlayingIsFetchedWhole() {
        assertTrue(mayFetch(playbackPositionUs = 20 * second, bufferedUs = 10 * 60 * second, playWhenReady = true, local = false, saving = false))
    }

    @Test fun onWifiAPausedSongStillFinishesLoading() {
        assertTrue(mayFetch(20 * second, 3 * 60 * second, playWhenReady = false, local = false, saving = false))
    }

    @Test fun onMeteredTheSongPlayingIsFetchedTwoMinutesAhead() {
        assertTrue(mayFetch(20 * second, SAVING_AHEAD_US - second, playWhenReady = true, local = false, saving = true))
        assertFalse(mayFetch(20 * second, SAVING_AHEAD_US, playWhenReady = true, local = false, saving = true))
    }

    @Test fun onMeteredAPausedSongKeepsOnlyWhatPlayNeeds() {
        assertTrue(mayFetch(20 * second, RESUME_WINDOW_US - second, playWhenReady = false, local = false, saving = true))
        assertFalse(mayFetch(20 * second, RESUME_WINDOW_US, playWhenReady = false, local = false, saving = true))
        // Two minutes were in hand when pause was pressed: nothing more is fetched.
        assertFalse(mayFetch(60 * second, 100 * second, playWhenReady = false, local = false, saving = true))
    }

    /** The position is negative while the song being loaded is still to come: the queue is not downloaded ahead. */
    @Test fun theNextSongWaitsUntilThisOneIsNearlyOut() {
        for (saving in listOf(false, true)) {
            assertFalse(mayFetch(-3 * 60 * second, 3 * 60 * second, playWhenReady = true, local = false, saving = saving))
            assertFalse(mayFetch(-3 * 60 * second, 3 * 60 * second, playWhenReady = false, local = false, saving = saving))
            // Twenty seconds of this song left and nothing of the next: it's fetched now.
            assertTrue(mayFetch(-20 * second, 20 * second, playWhenReady = true, local = false, saving = saving))
            assertFalse(mayFetch(-20 * second, NEXT_SONG_LEAD_US, playWhenReady = true, local = false, saving = saving))
        }
    }

    @Test fun songsOnThePhoneAreNeverHeldBack() {
        assertTrue(mayFetch(-3 * 60 * second, 10 * 60 * second, playWhenReady = false, local = true, saving = true))
        assertTrue(mayFetch(20 * second, 10 * 60 * second, playWhenReady = true, local = true, saving = true))
    }
}
