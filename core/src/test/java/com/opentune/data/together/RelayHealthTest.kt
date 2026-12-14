package com.opentune.data.together

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayHealthTest {
    @After fun tearDown() = RelayHealth.reset()

    @Test fun refusalsAreReadFromWhatRelaysSay() {
        // What relays answered a phone that played for an hour.
        assertEquals(Refusal.Banned, Refusal.of("banned: too many rate-limit violations, try again later"))
        assertEquals(Refusal.Unwelcome, Refusal.of("Policy violated and pubkey is not in our web of trust."))
        // NIP-01's prefixes.
        assertEquals(Refusal.Duplicate, Refusal.of("duplicate: already have this event"))
        // Nobody listening for an ephemeral event: no fault of this device's.
        assertEquals(Refusal.Duplicate, Refusal.of("mute: no one was listening to your ephemeral event and it wasn't handled in any way, it was ignored"))
        assertEquals(Refusal.RateLimited, Refusal.of("rate-limited: slow down there chief"))
        assertEquals(Refusal.Banned, Refusal.of("blocked: you are banned from posting here"))
        assertEquals(Refusal.AuthRequired, Refusal.of("auth-required: we only accept events from registered users"))
        assertEquals(Refusal.Unwelcome, Refusal.of("pow: difficulty 26 is less than 30"))
        assertEquals(Refusal.Unwelcome, Refusal.of("restricted: not allowed to write"))
        assertEquals(Refusal.Invalid, Refusal.of("invalid: event too large"))
        assertEquals(Refusal.Other, Refusal.of("error: could not connect to the database"))
    }

    @Test fun aRelayThatStopsPassingEventsOnIsSlowAndOldMeasurementsFade() {
        val urls = listOf("wss://a", "wss://b", "wss://c")
        val t = 1_000_000L
        RelayHealth.passedOn("wss://a", 200, t)
        RelayHealth.passedOn("wss://b", 200, t)
        // a takes events and stops passing them on: each missed echo counts as very slow.
        repeat(3) { RelayHealth.passedOn("wss://a", RelayHealth.MISSED_MS, t + 1_000) }
        assertEquals(listOf("wss://b", "wss://c", "wss://a"), RelayHealth.ranked(urls, t + 2_000))
        // Ten minutes on, that says nothing: a is as good as unmeasured again, and so is b.
        assertEquals(urls, RelayHealth.ranked(urls, t + 11 * 60_000L))
        // A fresh measurement then starts over instead of averaging in the old one.
        RelayHealth.passedOn("wss://a", 300, t + 12 * 60_000L)
        assertEquals(urls, RelayHealth.ranked(urls, t + 12 * 60_000L))
    }

    @Test fun aWaitAskedForIsRead() {
        assertEquals(30_000L, Refusal.retryAfter("rate-limited: try again in 30 seconds"))
        assertEquals(5 * 60_000L, Refusal.retryAfter("slow down, retry after 5 min"))
        assertNull(Refusal.retryAfter("banned: too many rate-limit violations, try again later"))
    }

    @Test fun aBannedRelayIsLetGoAndWaitsLongerEachTime() {
        val url = "wss://relay.example"
        val first = RelayHealth.refused(url, Refusal.Banned, now = 0)!!
        assertTrue(first.disconnect)
        assertEquals(30 * 60_000L, first.pauseMs)
        assertFalse(RelayHealth.mayPublish(url, now = 1_000))
        assertEquals(first.until, RelayHealth.connectAfter(url))
        // Refusals of events already on their way don't add to it.
        assertNull(RelayHealth.refused(url, Refusal.Banned, now = 2_000))
        val second = RelayHealth.refused(url, Refusal.Banned, now = first.until + 1)!!
        assertEquals(60 * 60_000L, second.pauseMs)
        RelayHealth.accepted(url)
        assertTrue(RelayHealth.mayPublish(url, now = first.until + 2))
        assertEquals(0L, RelayHealth.connectAfter(url))
    }

    @Test fun aRateLimitOnlyPausesSendingForAsLongAsAsked() {
        val url = "wss://relay.example"
        val m = RelayHealth.refused(url, Refusal.RateLimited, askedMs = 10_000, now = 0)!!
        assertFalse(m.disconnect)
        assertEquals(0L, RelayHealth.connectAfter(url))
        assertFalse(RelayHealth.mayPublish(url, now = 9_000))
        assertTrue(RelayHealth.mayPublish(url, now = 10_000))
    }

    @Test fun oneBadEventDoesNotStopTheNext() {
        val url = "wss://relay.example"
        RelayHealth.refused(url, Refusal.Invalid, now = 0)
        assertTrue(RelayHealth.mayPublish(url, now = 1))
    }
}
