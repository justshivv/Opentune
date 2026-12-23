package com.opentune.data.spotify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test fun reconnectInsideTheGapWaitsTheRemainderInsteadOfBeingLost() {
        val gap = 60_000L
        // Arriving 10s after the failed attempt waits the other 50s, then runs.
        assertEquals(50_000L, spotifyReconnectWaitMs(now, lastAttempt = now - 10_000, gap))
        assertEquals(1L, spotifyReconnectWaitMs(now, lastAttempt = now - gap + 1, gap))
        assertNull(spotifyReconnectWaitMs(now, lastAttempt = now - gap, gap))
        assertNull(spotifyReconnectWaitMs(now, lastAttempt = 0, gap))
        // A stamp ahead of the clock waits one real gap, never forever.
        assertEquals(gap, spotifyReconnectWaitMs(now, lastAttempt = now + 10 * gap, gap))
    }

    @Test fun repeatedManualTapAfterSuccessIsFlooredButErrorAndForceAlwaysRun() {
        val floor = 60_000L
        fun blocks(lastSuccess: Long, force: Boolean = false, hasError: Boolean = false, queued: Boolean = false) =
            spotifyManualFloorBlocks(now, lastSuccess, force, hasError, queued, floor)
        assertTrue(blocks(lastSuccess = now - 1_000))
        assertTrue(blocks(lastSuccess = now - floor + 1))
        assertFalse(blocks(lastSuccess = now - floor))
        // No manual success yet, or only an automatic one: manual always runs.
        assertFalse(blocks(lastSuccess = 0))
        // After an error the listener's ask always runs, however soon.
        assertFalse(blocks(lastSuccess = now - 1_000, hasError = true))
        // Signing in (force) always runs.
        assertFalse(blocks(lastSuccess = now - 1_000, force = true))
        // An ask queued behind a running sync for what that sync would not
        // do is still owed, even though that sync just succeeded manually.
        assertFalse(blocks(lastSuccess = now - 1_000, queued = true))
        // A success stamp ahead of the clock does not floor the ask.
        assertFalse(blocks(lastSuccess = now + floor))
    }

    private fun decision(
        activeTrigger: SpotifySync.Trigger = SpotifySync.Trigger.AUTOMATIC,
        activeForce: Boolean = false,
        activeWithMixes: Boolean = true,
        activeGatePassed: Boolean? = true,
        sameCookie: Boolean = true,
        trigger: SpotifySync.Trigger = SpotifySync.Trigger.MANUAL,
        force: Boolean = false,
        withMixes: Boolean = true,
    ) = spotifyArrivalDecision(
        activeTrigger, activeForce, activeWithMixes, activeGatePassed,
        sameCookie, trigger, force, withMixes,
    )

    @Test fun manualAskCoveredByAutomaticCheckPromotesIt() {
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.PROMOTE, promote = true),
            decision(),
        )
        // Already the listener's own sync: the ask is that sync, no second scan.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.DROP, promote = false),
            decision(activeTrigger = SpotifySync.Trigger.MANUAL),
        )
    }

    @Test fun forceAndMixesTheRunningSyncWillNotDoAreQueuedNotDiscarded() {
        // Signing in (force) during an automatic check: queued, and the
        // check becomes visible meanwhile.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.QUEUE, promote = true),
            decision(force = true),
        )
        // Mixes the running sync is not bringing are still owed.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.QUEUE, promote = true),
            decision(activeWithMixes = false),
        )
        // Mixes the running sync is already bringing are covered by that
        // attempt, so they are not queued for a second try in the same sync.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.PROMOTE, promote = true),
            decision(activeWithMixes = true, withMixes = true),
        )
        // A forced running sync covers a plain manual ask.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.PROMOTE, promote = true),
            decision(activeForce = true, force = false),
        )
    }

    @Test fun anotherAccountCancelsAndQueuesBehindTheUnwinding() {
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.CANCEL_AND_QUEUE, promote = false),
            decision(sameCookie = false, force = true),
        )
        // A silent look for the new account waits its turn without
        // cancelling or promoting the old account's sync.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.QUEUE, promote = false),
            decision(sameCookie = false, trigger = SpotifySync.Trigger.AUTOMATIC),
        )
    }

    @Test fun syncThatDecidedNotToReadCoversNothing() {
        // The automatic check found itself not due and is leaving: a manual
        // ask landing then queues and runs on its own, never promoted into
        // a sync that is already on its way out.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.QUEUE, promote = false),
            decision(activeGatePassed = false),
        )
        // Still deciding: promotion is what lets the manual ask through.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.PROMOTE, promote = true),
            decision(activeGatePassed = null),
        )
    }

    @Test fun silentAsksCoveredByTheRunningSyncDoNotQueue() {
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.DROP, promote = false),
            decision(trigger = SpotifySync.Trigger.AUTOMATIC),
        )
        // A reconnect during another sync queues: if that sync then
        // fails, no second connection-returned event is coming to retry.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.QUEUE, promote = false),
            decision(trigger = SpotifySync.Trigger.RECONNECT),
        )
        // Unless the running sync already is the reconnect retry.
        assertEquals(
            SpotifyArrivalDecision(SpotifyArrival.DROP, promote = false),
            decision(
                activeTrigger = SpotifySync.Trigger.RECONNECT,
                trigger = SpotifySync.Trigger.RECONNECT,
            ),
        )
    }
}
