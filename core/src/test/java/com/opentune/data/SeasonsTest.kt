package com.opentune.data

import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.OpeningSeason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeasonsTest {
    private fun year(country: String?) = (1..12).map { Seasons.at(it, country) }

    @Test fun indiaHasAMonsoon() {
        assertEquals(
            listOf(
                Season.WINTER, Season.SPRING, Season.SPRING, Season.SUMMER, Season.SUMMER,
                Season.RAINY, Season.RAINY, Season.RAINY, Season.RAINY, Season.AUTUMN, Season.AUTUMN, Season.WINTER,
            ),
            year("IN"),
        )
        assertEquals(year("IN"), year("in"))
    }

    @Test fun theSouthIsHalfAYearRound() {
        assertEquals(Season.SUMMER, Seasons.at(1, "AU"))
        assertEquals(Season.WINTER, Seasons.at(7, "NZ"))
        (1..12).forEach { m -> assertEquals("$m", Seasons.at(m, "DE"), Seasons.at((m + 5) % 12 + 1, "AR")) }
    }

    @Test fun anUnknownCountryIsTemperateNorth() {
        assertEquals(year("GB"), year(null))
        assertEquals(Season.WINTER, Seasons.at(12, null))
        assertEquals(Season.AUTUMN, Seasons.at(9, "US"))
    }

    @Test fun nearTheEquatorItIsWetOrDry() {
        assertEquals(setOf(Season.RAINY, Season.SUMMER), year("ID").toSet())
        assertEquals(Season.RAINY, Seasons.at(1, "ID"))
        assertEquals(Season.RAINY, Seasons.at(7, "TH"))
    }

    @Test fun santaComesInDecemberAndLeavesAfterTheFirstWeek() {
        assertTrue(Seasons.christmas(12, 1))
        assertTrue(Seasons.christmas(12, 31))
        assertTrue(Seasons.christmas(1, 6))
        assertFalse(Seasons.christmas(1, 7))
        assertFalse(Seasons.christmas(11, 30))
    }

    @Test fun everySeasonCanBeChosen() {
        assertEquals(Season.entries.toSet(), OpeningSeason.entries.mapNotNull { it.season }.toSet())
        assertEquals(OpeningSeason.AUTO, InterfaceSettings().openingSeason)
    }
}
