package com.opentune.data.spotify

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifySyncTriggerTest {
    private val every = 6 * 60 * 60_000L
    private val backoff = 30 * 60_000L
    private val now = 100 * every

    @Test fun neverSyncedIsDue() {
        assertTrue(spotifySyncDue(now, lastSynced = 0, lastAttempt = 0, every, backoff))
    }

    @Test fun recentSyncIsNotDueHoweverOftenPagesOpen() {
        assertFalse(spotifySyncDue(now, lastSynced = now - 60_000, lastAttempt = now - 60_000, every, backoff))
        assertFalse(spotifySyncDue(now, lastSynced = now - every + 1, lastAttempt = now - every + 1, every, backoff))
        assertTrue(spotifySyncDue(now, lastSynced = now - every, lastAttempt = now - every, every, backoff))
    }

    @Test fun failureBacksOffInsteadOfRetryingOnEveryEntry() {
        val syncedLongAgo = now - 2 * every
        assertFalse(spotifySyncDue(now, syncedLongAgo, lastAttempt = now - 60_000, every, backoff))
        assertFalse(spotifySyncDue(now, syncedLongAgo, lastAttempt = now - backoff + 1, every, backoff))
        assertTrue(spotifySyncDue(now, syncedLongAgo, lastAttempt = now - backoff, every, backoff))
    }

    @Test fun reconnectRetryWaitsOnlyTheShortFloor() {
        val gap = 60_000L
        assertFalse(spotifyReconnectDue(now, lastAttempt = now - gap + 1, gap))
        assertTrue(spotifyReconnectDue(now, lastAttempt = now - gap, gap))
        // Inside the automatic backoff, a reconnect retry is still due:
        // the connection returning is what the backoff was waiting for.
        assertTrue(spotifyReconnectDue(now, lastAttempt = now - 5 * 60_000L, gap))
        assertFalse(spotifySyncDue(now, lastSynced = now - 2 * every, lastAttempt = now - 5 * 60_000L, every, backoff))
    }

    @Test fun clockBehindTheKeptTimesIsNotDue() {
        assertFalse(spotifySyncDue(now, lastSynced = now + every, lastAttempt = now + every, every, backoff))
    }
}
