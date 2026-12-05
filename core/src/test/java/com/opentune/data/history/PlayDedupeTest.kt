package com.opentune.data.history

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A play is a moment and a song: a backup read twice adds no play it already
 * has, whichever video it found it on, while two songs that started on the same
 * millisecond keep both their plays.
 */
class PlayDedupeTest {
    private fun play(
        videoId: String,
        title: String = "Zombie",
        artist: String = "The Cranberries",
        at: Long = 1_700_000_000_000L,
        listenedMs: Long = 200_000L,
    ) = PlayRecord(videoId, title, artist, playedAt = at, listenedMs = listenedMs)

    @Test
    fun theSameListenFoundOnAnotherVideoIsNotAddedAgain() {
        History.clear()
        assertEquals(1, History.addImported(listOf(play("first"))))
        assertEquals(0, History.addImported(listOf(play("second"))))
        assertEquals(1, History.records.value.size)
    }

    @Test
    fun aListenFoundUnderAnotherVideoIsNotAddedAgainWhicheverSpellingItHas() {
        History.clear()
        History.addImported(listOf(play("real", "It Wasn't Me", "Shaggy")))
        val again = play("other", "It Wasn't Me (Radio Edit) (feat. Ricardo Ducent)", "Shaggy")
        assertEquals(0, History.addImported(listOf(again)))
        assertEquals(1, History.records.value.size)
        assertEquals("real", History.records.value.single().videoId)
    }

    /**
     * The two halves of the key are read without the marks their letters wear:
     * one import writes a song as the search spelled it and the next writes the
     * other spelling, and both are the same play at the same moment.
     */
    @Test
    fun oneMomentWrittenWithAndWithoutItsMarksIsOnePlay() {
        History.clear()
        assertEquals(1, History.addImported(listOf(play("first", "Halo", "Beyonce"))))
        assertEquals(0, History.addImported(listOf(play("second", "Halo", "Beyoncé"))))
        // And the title wears them the other way round.
        assertEquals(1, History.addImported(listOf(play("third", "Jóga", "Björk"))))
        assertEquals(0, History.addImported(listOf(play("fourth", "Joga", "Bjork"))))
        assertEquals(2, History.records.value.size)
    }

    /**
     * A history longer than the file keeps says what it dropped, so an import can't take
     * the user's own older plays away and report only what it added.
     */
    @Test
    fun theCapSaysHowManyOlderPlaysItDropped() {
        History.clear()
        val many = (0 until History.MAX_RECORDS + 2).map { i ->
            play("video$i", "Song $i", "An Act", at = 1_500_000_000_000L + i)
        }
        val taken = History.addImportedCounted(many)
        assertEquals(History.MAX_RECORDS + 2, taken.added)
        assertEquals(2, taken.trimmed)
        assertEquals(History.MAX_RECORDS, History.records.value.size)
        // The newest are what the file keeps.
        assertEquals(many.last().playedAt, History.records.value.first().playedAt)
    }

    @Test
    fun aSongHeardTwiceKeepsBothPlays() {
        History.clear()
        assertEquals(1, History.addImported(listOf(play("a", at = 1_000L))))
        assertEquals(1, History.addImported(listOf(play("b", at = 2_000L))))
        assertEquals(2, History.records.value.size)
    }

    /**
     * The case this key was chosen for: Amazon's export puts two different songs
     * on one millisecond at 255 moments in a year, and keying on the moment alone
     * dropped one play of each pair.
     */
    @Test
    fun twoSongsStartingOnTheSameMillisecondKeepBothPlays() {
        History.clear()
        val together = listOf(play("zombie", "Zombie", "The Cranberries"), play("delilah", "Delilah", "Tom Jones"))
        assertEquals(2, History.addImported(together))
        assertEquals(2, History.records.value.size)
        assertEquals(setOf("zombie", "delilah"), History.records.value.map { it.videoId }.toSet())
        // And reading that same backup again still changes nothing.
        assertEquals(0, History.addImported(together.reversed()))
        assertEquals(2, History.records.value.size)
    }

    @Test
    fun twoActsWithTheSameTitleOnOneMillisecondKeepBothPlays() {
        History.clear()
        val two = listOf(play("a", "Zombie", "The Cranberries"), play("b", "Zombie", "Bad Wolves"))
        assertEquals(2, History.addImported(two))
        assertEquals(2, History.records.value.size)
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
        // One song, one moment, two rows: a repeat report of a single listen.
        val twice = listOf(play("a"), play("b", "Zombie (Live)", "The Cranberries"))
        assertEquals(1, History.addImported(twice))
        assertEquals(1, History.records.value.size)
    }

    /**
     * A saved file can hold one play twice — an older build wrote history that
     * way, 385 duplicated timestamps in all — so restoring it takes each play once.
     */
    @Test
    fun aFileHoldingOnePlayTwiceRestoresOneRowForIt() {
        History.clear()
        val file = Json.parseToJsonElement(
            """
            [
              {"videoId":"a","title":"Zombie","artist":"The Cranberries","playedAt":1000,"listenedMs":120},
              {"videoId":"b","title":"Delilah","artist":"Tom Jones","playedAt":1000,"listenedMs":180},
              {"videoId":"c","title":"Zombie","artist":"The Cranberries","playedAt":1000,"listenedMs":215},
              {"videoId":"d","title":"Zombie","artist":"The Cranberries","playedAt":2000,"listenedMs":210}
            ]
            """.trimIndent(),
        )
        History.importJson(file)
        val rows = History.records.value
        assertEquals(3, rows.size)
        assertEquals(2_000L, rows.first().playedAt)
        // Different songs at one moment are both keeps; the repeated one keeps the
        // row that knows the most of the listen.
        assertEquals(setOf("c", "b"), rows.filter { it.playedAt == 1_000L }.map { it.videoId }.toSet())
        assertEquals(215L, rows.first { it.videoId == "c" }.listenedMs)
    }

    @Test
    fun aFileAlreadyWholeRestoresAsItIs() {
        History.clear()
        History.addImported(listOf(play("a", at = 1_000L), play("b", "Delilah", "Tom Jones", at = 2_000L)))
        val saved = History.exportJson()
        val before = History.records.value
        History.clear()
        History.importJson(saved)
        assertEquals(before, History.records.value)
    }
}
