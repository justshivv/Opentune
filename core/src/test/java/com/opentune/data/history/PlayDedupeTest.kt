package com.opentune.data.history

import org.junit.Assert.assertEquals
import org.junit.Test

/** A backup read twice adds no play it already has, whichever video it found it on. */
class PlayDedupeTest {
    private fun play(
        videoId: String,
        title: String = "Zombie",
        artist: String = "The Cranberries",
        at: Long = 1_700_000_000_000L,
    ) = PlayRecord(videoId, title, artist, playedAt = at)

    @Test
    fun theSameListenFoundOnAnotherVideoIsNotAddedAgain() {
        History.clear()
        assertEquals(1, History.addImported(listOf(play("first"))))
        assertEquals(0, History.addImported(listOf(play("second"))))
        assertEquals(1, History.records.value.size)
    }

    @Test
    fun aListenIsItsMomentEvenWhenTheFoundVideoNamesItDifferently() {
        History.clear()
        History.addImported(listOf(play("real", "Zombie", "The Cranberries")))
        // A later run matching the same listen to a cover's upload: another name,
        // another act, the same moment — and so the same play.
        val again = play("cover", "Zombie (Re-Recorded)", "Zombie Party Band")
        assertEquals(0, History.addImported(listOf(again)))
        assertEquals(1, History.records.value.size)
        assertEquals("real", History.records.value.single().videoId)
    }

    @Test
    fun aBracketedAsideOnTheTitleDoesNotMakeANewPlay() {
        History.clear()
        History.addImported(listOf(play("a", "It Wasn't Me", "Shaggy")))
        val again = play("b", "It Wasn't Me (Radio Edit) (feat. Ricardo Ducent)", "Shaggy")
        assertEquals(0, History.addImported(listOf(again)))
    }

    @Test
    fun aSongHeardTwiceKeepsBothPlays() {
        History.clear()
        assertEquals(1, History.addImported(listOf(play("a", at = 1_000L))))
        assertEquals(1, History.addImported(listOf(play("b", at = 2_000L))))
        assertEquals(2, History.records.value.size)
    }

    @Test
    fun aSecondSongAtTheSameMomentIsTheSameListen() {
        History.clear()
        History.addImported(listOf(play("a", "Zombie", "The Cranberries")))
        assertEquals(0, History.addImported(listOf(play("b", "Delilah", "Tom Jones"))))
        assertEquals(1, History.records.value.size)
    }

    @Test
    fun theSameSongByAnotherActAnotherMomentIsItsOwnPlay() {
        History.clear()
        History.addImported(listOf(play("a", "Zombie", "The Cranberries", at = 1_000L)))
        assertEquals(1, History.addImported(listOf(play("b", "Zombie", "Bad Wolves", at = 9_000L))))
        assertEquals(2, History.records.value.size)
    }

    @Test
    fun oneBackupHoldingTheSameMomentTwiceAddsItOnce() {
        History.clear()
        val twice = listOf(play("a"), play("b", "Zombie (Live)", "The Cranberries"))
        assertEquals(1, History.addImported(twice))
        assertEquals(1, History.records.value.size)
    }
}
