package com.opentune.data.history

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * A play is a moment and a song: a saved file that holds one play twice restores
 * one row for it, whichever video or spelling each row carries, while two songs
 * that started on the same millisecond keep both their rows.
 */
class PlayDedupeTest {
    private fun play(
        videoId: String,
        title: String = "Zombie",
        artist: String = "The Cranberries",
        at: Long = 1_700_000_000_000L,
        listenedMs: Long = 200_000L,
    ) = PlayRecord(videoId, title, artist, playedAt = at, listenedMs = listenedMs)

    /** A history file, as [History.exportJson] writes one. */
    private fun saved(vararg rows: PlayRecord) =
        Json.encodeToJsonElement(ListSerializer(PlayRecord.serializer()), rows.toList())

    /** What restoring a file holding [rows] leaves in the history. */
    private fun restored(vararg rows: PlayRecord): List<PlayRecord> {
        History.clear()
        History.importJson(saved(*rows))
        return History.records.value
    }

    @Test
    fun theSameListenSavedUnderAnotherVideoIsOneRow() {
        val rows = restored(play("first"), play("second"))
        assertEquals(1, rows.size)
        assertEquals("first", rows.single().videoId)
    }

    @Test
    fun aListenSavedUnderAnotherNameOfTheSameSongIsOneRow() {
        val rows = restored(
            play("real", "It Wasn't Me", "Shaggy"),
            play("other", "It Wasn't Me (Radio Edit) (feat. Ricardo Ducent)", "Shaggy"),
        )
        assertEquals(1, rows.size)
        assertEquals("real", rows.single().videoId)
    }

    /**
     * The two halves of the key are read without the marks their letters wear:
     * one build wrote a song as the search spelled it and the file holds the
     * other spelling, and both are the same play at the same moment.
     */
    @Test
    fun oneMomentWrittenWithAndWithoutItsMarksIsOnePlay() {
        val rows = restored(
            play("first", "Halo", "Beyonce"),
            play("second", "Halo", "Beyoncé"),
            // And the title wears them the other way round.
            play("third", "Jóga", "Björk"),
            play("fourth", "Joga", "Bjork"),
        )
        assertEquals(2, rows.size)
    }

    /**
     * A history longer than the file keeps says what it dropped, so an import can't take
     * the user's own older plays away and report only what it added.
     */
    @Test
    fun theCapSaysHowManyOlderPlaysItDropped() {
        History.clear()
        // Two of the user's own plays, older than anything the import brings.
        History.addImported(listOf(play("own1", "Own 1", at = 1_000L), play("own2", "Own 2", at = 2_000L)))
        val many = (0 until History.MAX_RECORDS).map { i ->
            play("video$i", "Song $i", "An Act", at = 1_500_000_000_000L + i)
        }
        val taken = History.addImportedCounted(many)
        assertEquals(History.MAX_RECORDS, taken.added)
        assertEquals(2, taken.trimmed)
        assertEquals(History.MAX_RECORDS, History.records.value.size)
        // The newest are what the file keeps.
        assertEquals(many.last().playedAt, History.records.value.first().playedAt)
    }

    /** What an import says it added is what the file kept after the cap, not what it offered. */
    @Test
    fun anImportLongerThanTheCapCountsOnlyWhatStays() {
        History.clear()
        val many = (0 until History.MAX_RECORDS + 2).map { i ->
            play("video$i", "Song $i", "An Act", at = 1_500_000_000_000L + i)
        }
        val taken = History.addImportedCounted(many)
        assertEquals(History.MAX_RECORDS, taken.added)
        assertEquals(0, taken.trimmed)
        // The same plays again: the two that never fit are no more new than the rest.
        assertEquals(History.Imported(0, 0), History.addImportedCounted(many))
        assertEquals(History.MAX_RECORDS, History.records.value.size)
    }

    /** An import says how many plays it took; a second one of the same reads takes none. */
    @Test
    fun aSecondImportOfTheSamePlaysCountsNone() {
        History.clear()
        assertEquals(1, History.addImported(listOf(play("first"))))
        assertEquals(0, History.addImported(listOf(play("second"))))
        assertEquals(1, History.records.value.size)
    }

    @Test
    fun aSongHeardTwiceKeepsBothPlays() {
        val rows = restored(play("a", at = 1_000L), play("b", at = 2_000L))
        assertEquals(2, rows.size)
    }

    /**
     * The case this key was chosen for: Amazon's export puts two different songs
     * on one millisecond at 255 moments in a year, and keying on the moment alone
     * dropped one play of each pair.
     */
    @Test
    fun twoSongsStartingOnTheSameMillisecondKeepBothRows() {
        val rows = restored(
            play("zombie", "Zombie", "The Cranberries"),
            play("delilah", "Delilah", "Tom Jones"),
        )
        assertEquals(2, rows.size)
        assertEquals(setOf("zombie", "delilah"), rows.map { it.videoId }.toSet())
    }

    @Test
    fun twoActsWithTheSameTitleOnOneMillisecondKeepBothRows() {
        val rows = restored(play("a", "Zombie", "The Cranberries"), play("b", "Zombie", "Bad Wolves"))
        assertEquals(2, rows.size)
    }

    @Test
    fun theSameSongByAnotherActAnotherMomentIsItsOwnPlay() {
        val rows = restored(
            play("a", "Zombie", "The Cranberries", at = 1_000L),
            play("b", "Zombie", "Bad Wolves", at = 9_000L),
        )
        assertEquals(2, rows.size)
    }

    @Test
    fun oneFileHoldingTheSameMomentTwiceRestoresOneRow() {
        // One song, one moment, two rows: a repeat report of a single listen.
        val rows = restored(play("a"), play("b", "Zombie (Live)", "The Cranberries"))
        assertEquals(1, rows.size)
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
        val file = saved(
            play("a", at = 1_000L),
            play("b", "Delilah", "Tom Jones", at = 2_000L),
        )
        History.clear()
        History.importJson(file)
        val before = History.records.value
        History.clear()
        History.importJson(file)
        assertEquals(before, History.records.value)
    }
}
