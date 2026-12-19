package com.opentune.data.library

import org.junit.Assert.assertEquals
import org.junit.Test

class AiShieldTest {
    @Test fun youtubeMarkIsGenerated() {
        assertEquals(AiVerdict.GENERATED, AiShield.judge("Song", "Artist", markedByYouTube = true))
    }

    @Test fun slopPatternsAreSuspect() {
        assertEquals(AiVerdict.SUSPECT, AiShield.judge("Love Song (AI Generated)", "Someone"))
        assertEquals(AiVerdict.SUSPECT, AiShield.judge("Track", "Suno Music"))
    }

    @Test fun hiddenChannelIsGeneratedAndAllowedWins() {
        assertEquals(AiVerdict.GENERATED, AiShield.judge("Song", "Farm", hiddenChannels = setOf("farm")))
        assertEquals(AiVerdict.CLEAN, AiShield.judge("AI Song", "Farm", allowed = setOf("x1"), videoId = "x1"))
    }

    @Test fun namesContainingPatternLettersStayClean() {
        assertEquals(AiVerdict.CLEAN, AiShield.judge("Studio Sessions", "The Suntones"))
    }

    @Test fun ordinarySongIsClean() {
        assertEquals(AiVerdict.CLEAN, AiShield.judge("Kifak Inta", "Fairuz"))
    }
}
