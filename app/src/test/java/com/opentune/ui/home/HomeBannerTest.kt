package com.opentune.ui.home

import com.opentune.data.config.RemoteBanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Home shows one banner at a time, and an invitation to Discord only when nothing else waits. */
class HomeBannerTest {
    private val discord = "https://discord.gg/aqGA9ekG2H"
    private fun banner(id: String, url: String) = RemoteBanner(id, id, "", "Open", url, setOf("android"))

    @Test fun discordWaitsBehindAnyOtherBanner() {
        val invite = banner("community", discord)
        val news = banner("news", "https://example.org/news")
        assertEquals("news", homeBanner(listOf(invite, news), discord)?.id)
    }

    @Test fun otherwiseTheDashboardsOrderHolds() {
        val a = banner("a", "https://example.org/a")
        val b = banner("b", "https://example.org/b")
        assertEquals("a", homeBanner(listOf(a, b), discord)?.id)
    }

    @Test fun discordShowsOnceItIsAllThatsLeft() {
        assertEquals("community", homeBanner(listOf(banner("community", "https://discord.com/invite/x")), discord)?.id)
        assertNull(homeBanner(emptyList(), discord))
    }

    @Test fun discordIsKnownByItsAddress() {
        assertTrue(isDiscord(discord, discord))
        assertTrue(isDiscord("https://discord.gg/other", discord))
        assertTrue(isDiscord("https://www.discord.com/invite/x", discord))
        assertFalse(isDiscord("https://example.org/discord.gg", discord))
        assertFalse(isDiscord("not a url", discord))
    }
}
