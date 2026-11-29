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
    fun anotherSongAtTheSameMomentIsItsOwnPlay() {
        History.clear()
        History.addImported(listOf(play("a", "Zombie", "The Cranberries")))
        assertEquals(1, History.addImported(listOf(play("b", "Delilah", "Tom Jones"))))
    }

    @Test
    fun theSameSongByAnotherActIsAnotherPlay() {
        History.clear()
        History.addImported(listOf(play("a", "Zombie", "The Cranberries")))
        assertEquals(1, History.addImported(listOf(play("b", "Zombie", "Bad Wolves"))))
    }
}
