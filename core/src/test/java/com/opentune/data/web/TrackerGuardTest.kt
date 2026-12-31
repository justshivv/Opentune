package com.opentune.data.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackerGuardTest {
    private class Memory : TrackerGuard.Memory {
        val off = mutableMapOf<String, Long>()
        override fun offSince(site: String) = off[site]
        override fun switchedOff(site: String, at: Long) { off[site] = at }
        override fun forget(site: String) { off.remove(site) }
    }

    private var clock = 1_000_000L
    private fun guard(memory: Memory = Memory(), site: String = "google") = TrackerGuard(site, memory, { clock })

    @Test fun trackerDomainsAndTheirSubdomainsAreCaught() {
        listOf(
            "www.googletagmanager.com", "googletagmanager.com", "region1.google-analytics.com", "ssl.google-analytics.com",
            "analytics.google.com", "stats.g.doubleclick.net", "googleads.g.doubleclick.net", "pagead2.googlesyndication.com",
            "www.googleadservices.com", "adservice.google.com", "adservice.google.cz", "www.googletagservices.com",
            "app-measurement.com", "WWW.GoogleTagManager.COM", "www.googletagmanager.com.",
        ).forEach { assertTrue(it, TrackerHosts.matches(it)) }
    }

    @Test fun whatSigningInNeedsIsNeverCaught() {
        listOf(
            "accounts.google.com", "www.google.com", "google.com", "www.gstatic.com", "music.youtube.com", "www.youtube.com",
            "lh3.googleusercontent.com", "yt3.ggpht.com", "www.recaptcha.net", "play.google.com", "apis.google.com",
        ).forEach { assertFalse(it, TrackerHosts.matches(it)) }
    }

    @Test fun lookalikesAreNotCaught() {
        listOf(
            "notgoogletagmanager.com", "googletagmanager.com.example.org", "mydoubleclick.net",
            "google-analytics.com.evil.test", "analytics.google.com.evil.test", "adservice.googlefoo.com", "", "   ",
        ).forEach { assertFalse(it, TrackerHosts.matches(it)) }
        assertFalse(TrackerHosts.matches(null))
    }

    @Test fun onlyTrackersAreBlockedAndCounted() {
        val g = guard()
        assertFalse(g.shouldBlock("accounts.google.com"))
        assertEquals(0, g.blockedCount)
        assertTrue(g.shouldBlock("www.googletagmanager.com"))
        assertTrue(g.shouldBlock("stats.g.doubleclick.net"))
        assertEquals(2, g.blockedCount)
    }

    @Test fun aFailureWithNothingBlockedIsLeftAlone() {
        val memory = Memory()
        val g = guard(memory)
        assertFalse(g.broke("page blank"))
        assertTrue(g.blocking)
        assertTrue(memory.off.isEmpty())
    }

    @Test fun aFailureAfterBlockingSwitchesItOffOnceAndRemembersIt() {
        val memory = Memory()
        val g = guard(memory)
        g.shouldBlock("www.googletagmanager.com")
        assertTrue(g.broke("page blank"))
        assertFalse(g.blocking)
        assertEquals(clock, memory.off["google"])
        // Loaded again without blocking: nothing is blocked now, and a second failure doesn't loop.
        assertFalse(g.shouldBlock("www.googletagmanager.com"))
        assertFalse(g.broke("page blank"))
    }

    @Test fun aFailureThatMayBeTheConnectionsIsntRemembered() {
        val memory = Memory()
        val g = guard(memory)
        g.shouldBlock("www.googletagmanager.com")
        assertTrue(g.broke("load error -2", remember = false))
        assertFalse(g.blocking)
        assertTrue(memory.off.isEmpty())
        assertTrue(guard(memory).blocking)
    }

    @Test fun theNextSignInStartsWithoutBlockingWhileTheMemoryHolds() {
        val memory = Memory()
        guard(memory).apply { shouldBlock("www.googletagmanager.com"); broke("page blank") }
        clock += TrackerGuard.REMEMBER_MS - 1
        val later = guard(memory)
        assertFalse(later.blocking)
        assertFalse(later.shouldBlock("www.googletagmanager.com"))
    }

    @Test fun blockingIsTriedAgainOnceTheMemoryHasRunOut() {
        val memory = Memory()
        guard(memory).apply { shouldBlock("www.googletagmanager.com"); broke("page blank") }
        clock += TrackerGuard.REMEMBER_MS + 1
        val later = guard(memory)
        assertTrue(later.blocking)
        assertNull(memory.off["google"])
    }

    @Test fun eachSiteKeepsItsOwnMemory() {
        val memory = Memory()
        guard(memory, "discord").apply { shouldBlock("www.googletagmanager.com"); broke("page blank") }
        assertTrue(guard(memory, "google").blocking)
        assertFalse(guard(memory, "discord").blocking)
    }
}
