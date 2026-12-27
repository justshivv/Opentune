package com.opentune.playback

import android.os.SystemClock
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SongFirstTest {
    private var clock = 1_000L

    @Before fun setUp() { SongFirst.now = { clock }; SongFirst.waiting(false) }
    @After fun tearDown() { SongFirst.waiting(false); SongFirst.now = SystemClock::elapsedRealtime }

    @Test fun holdsOnlyWhileASongIsWaitedFor() {
        assertFalse(SongFirst.holds)
        SongFirst.waiting(true)
        assertTrue(SongFirst.holds)
        SongFirst.waiting(false)
        assertFalse(SongFirst.holds)
    }

    @Test fun aSongThatNeverLoadsDoesNotStopDownloadsForGood() {
        SongFirst.waiting(true)
        clock += SongFirst.MAX_HOLD_MS - 1
        // Told again while still waiting: the same wait, not a new one.
        SongFirst.waiting(true)
        assertTrue(SongFirst.holds)
        clock += 1
        SongFirst.waiting(true)
        assertFalse(SongFirst.holds)
        // The next song's wait counts on its own.
        SongFirst.waiting(false)
        SongFirst.waiting(true)
        assertTrue(SongFirst.holds)
    }

    @Test fun aDownloadGoesOnOnceTheSongIsIn() = runBlocking {
        SongFirst.waiting(true)
        val step = async { SongFirst.await(); true }
        delay(150)
        assertFalse(step.isCompleted)
        SongFirst.waiting(false)
        assertTrue(step.await())
    }
}
