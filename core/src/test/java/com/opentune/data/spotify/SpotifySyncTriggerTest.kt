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

    @Test fun clockBehindTheKeptTimesIsNotDue() {
        assertFalse(spotifySyncDue(now, lastSynced = now + every, lastAttempt = now + every, every, backoff))
    }
}
