package com.opentune.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** How a title reads once Amazon's brackets are taken off, however they're stacked. */
class SongTitleTest {
    @Test
    fun nestedAndRepeatedBracketsComeOff() {
        assertEquals("gangsta's paradise", songTitle("Gangsta's Paradise ((Cinematic Version))"))
        assertEquals("gangsta's paradise", songTitle("Gangsta's Paradise"))
        assertEquals("money for nothing", songTitle("Money for Nothing (Album Version (Edited))"))
        assertEquals("separate ways", songTitle("Separate Ways (Worlds Apart)  [2024 Remaster]"))
    }

    @Test
    fun aBracketLeftOpenDoesNotStayInTheName() {
        assertEquals("song live", songTitle("Song (Live"))
        assertEquals("song", songTitle("Song ["))
    }

    @Test
    fun aTitleThatIsNothingButBracketsKeepsItsOwnWords() {
        assertEquals("[explicit]", songTitle("[Explicit]"))
        assertEquals("(intro)", songTitle("(Intro)"))
        assertNotEquals(songTitle("[Explicit]"), songTitle("(Intro)"))
        assertTrue(songTitle("[Explicit]").isNotEmpty())
    }

    @Test
    fun aVersionInDoubledBracketsDedupesAgainstTheOriginal() {
        val liked = SongNames(listOf(SongRef("video", "Gangsta's Paradise (Remastered)", "Coolio & L.V.")))
        assertTrue(liked.holds("Gangsta's Paradise ((Cinematic Version))", "Coolio"))
    }
}
