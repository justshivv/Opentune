package com.opentune.data.discord

import org.junit.Assert.assertEquals
import org.junit.Test

class DiscordCardTest {
    private fun now(quality: String? = "127 kbps · 48 kHz", album: String? = "Single") =
        DiscordRpc.NowPlaying("id", "Tell Me Something", "aerluc", album, null, 140_000, 28_000, 1f, true, quality)

    @Test fun `templates fill from the song`() {
        val card = DiscordCard.DEFAULT
        assertEquals("NepTune · Tell Me Something", card.fill(card.heading, now()))
        assertEquals("aerluc · 127 kbps · 48 kHz", card.fill(card.state, now()))
    }

    @Test fun `empty tokens leave no dangling separators`() {
        val card = DiscordCard.DEFAULT
        assertEquals("aerluc", card.fill(card.state, now(quality = null)))
        assertEquals("aerluc", card.fill(card.state, now().copy(quality = "")))
    }

    @Test fun `switches empty their tokens`() {
        val card = DiscordCard(showQuality = false, showAlbum = false)
        assertEquals("aerluc", card.fill(card.state, now()))
        assertEquals("", card.fill("{album}", now()))
    }
}
