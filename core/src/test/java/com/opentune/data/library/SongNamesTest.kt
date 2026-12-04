package com.opentune.data.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** How an import knows a song it found is one already here, and not a cover of it. */
class SongNamesTest {
    private fun liked(title: String, artist: String) = SongNames(listOf(SongRef("video", title, artist)))

    @Test
    fun bracketedAsidesAndCaseAreTakenOff() {
        val journey = liked("Separate Ways (Worlds Apart)  [2024 Remaster]", "Journey")
        assertTrue(journey.holds("Separate Ways (Worlds Apart)", "Journey"))

        val shaggy = liked("It Wasn't Me (feat. Ricardo Ducent)", "Shaggy")
        assertTrue(shaggy.holds("It wasn't me (Radio Edit)", "Shaggy"))
    }

    @Test
    fun amazonsWaysOfNamingTheSingersCountToo() {
        // Amazon hangs a featuring on the artist where YouTube Music hangs it on the title.
        assertTrue(liked("Break Free (feat. Zedd)", "Ariana Grande").holds("Break Free", "Ariana Grande [feat. Zedd]"))
        // And Amazon names everyone in a duet where YouTube Music names one of them.
        assertTrue(liked("Despacito", "Luis Fonsi").holds("Despacito", "Daddy Yankee & Luis Fonsi"))
        assertTrue(
            liked("Party Rock Anthem", "LMFAO").holds(
                "Party Rock Anthem [feat. Lauren Bennett & GoonRock]",
                "LMFAO [feat. Lauren Bennett & GoonRock]",
            ),
        )
    }

    @Test
    fun aCoverByAnotherActIsAnotherSong() {
        assertFalse(liked("Break Free (feat. Zedd)", "Ariana Grande").holds("Break Free", "NYE Party Band"))
        assertFalse(liked("Party Rock Anthem", "LMFAO").holds("Party Rock Anthem", "The True Star"))
        assertFalse(liked("In the End", "Linkin Park").holds("In the End", "Halocene"))
    }

    @Test
    fun aSongNobodyIsNamedForGoesByItsTitle() {
        val cranberries = liked("Zombie", "The Cranberries")
        assertTrue(cranberries.holds("Zombie", ""))
        assertFalse(cranberries.holds("Zombiecorn", ""))
    }
}
