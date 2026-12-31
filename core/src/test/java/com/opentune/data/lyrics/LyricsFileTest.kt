package com.opentune.data.lyrics

import com.opentune.data.settings.LyricsSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** LRCLIB's word timing. The song is invented. */
class LyricsFileTest {
    private val file = """
version: '1.0'
metadata:
  title: Paper Lanterns
  duration_ms: 180000
lines:
- text: 'Don''t fold: the evening'
  start_ms: 12000
  end_ms: 14000
  words:
  - text: 'Don''t '
    start_ms: 12100
  - text: 'fold: '
    start_ms: 12500
  - text: 'the '
    start_ms: 12900
  - text: evening
    start_ms: 13100
    end_ms: 13800
- text: "Sails, \"\u017Elut\u00E9\""
  start_ms: 15600
  words:
  - text: Sails,
    start_ms: 15700
  - text: žluté
    start_ms: 16200
- text: harbour
  start_ms: 19000
  end_ms: 20000
plain: |-
  Don't fold: the evening
""".trimStart()

    @Test fun wordsAreReadWithTheirSpacesAndEnds() {
        val lines = LyricsFile.parse(file)!!
        assertEquals(listOf("Don't fold: the evening", "Sails, \"žluté\"", "harbour"), lines.map { it.text })
        assertEquals(listOf(true, true, false), lines.map { it.wordSynced })
        val (first, second) = lines
        assertEquals(listOf("Don't ", "fold: ", "the ", "evening"), first.words.map { it.text })
        assertEquals(listOf(12_100L, 12_500L, 12_900L, 13_100L), first.words.map { it.startMs })
        // A word with no end lasts until the next; the last has its own.
        assertEquals(listOf(12_500L, 12_900L, 13_100L, 13_800L), first.words.map { it.endMs })
        // Words given without spaces take them, and the marks, from the line.
        assertEquals("Sails, \"žluté\"", second.words.joinToString("") { it.text })
        assertEquals("a line with no end runs to the next", 19_000L, second.endMs)
        assertEquals("a last word is held two seconds at most", 18_200L, second.words.last().endMs)
    }

    @Test fun whatCannotBeReadIsLeftToTheSyncedLyrics() {
        assertNull(LyricsFile.parse(""))
        assertNull(LyricsFile.parse("lines: []"))
        assertNull(LyricsFile.parse("lines:\n- {text: harbour, start_ms: 1}"))
        assertNull(LyricsFile.parse("lines:\n- text: |-\n    harbour\n  start_ms: 1"))
        // Most lines without words: not a word-by-word song.
        val sparse = "lines:\n- text: a\n  start_ms: 1\n  words:\n  - text: a\n    start_ms: 1\n" + (2..5).joinToString("") { "- text: b\n  start_ms: ${it}000\n" }
        assertNull(LyricsFile.parse(sparse))
    }

    @Test fun aLineWhoseWordsAreNotItsOwnIsNotLitByThem() {
        fun one(vararg words: String) = "lines:\n- text: let the harbour go\n  start_ms: 1000\n  words:\n" + words.withIndex().joinToString("") { (i, w) -> "  - text: $w\n    start_ms: ${1000 + i * 300}\n" }
        assertTrue(LyricsFile.parse(one("let", "the", "harbour", "go"))!!.single().wordSynced)
        assertNull("one missing", LyricsFile.parse(one("let", "harbour", "go")))
        assertNull("the last missing", LyricsFile.parse(one("let", "the", "harbour")))
        assertNull("another word", LyricsFile.parse(one("let", "the", "evening", "go")))
    }

    private fun record(id: Int, duration: Double, words: Boolean, artist: String = "The Quiet Harbour", title: String = "Paper Lanterns", lyricsfile: String = file) = JsonObject(mapOf(
        "id" to JsonPrimitive(id), "duration" to JsonPrimitive(duration), "hasWordSync" to JsonPrimitive(words), "artistName" to JsonPrimitive(artist),
        "trackName" to JsonPrimitive(title), "syncedLyrics" to JsonPrimitive("[00:12.00]Don't fold: the evening"), "lyricsfile" to JsonPrimitive(lyricsfile),
    ))

    @Test fun aRecordGivesItsWordsOrElseItsLines() {
        val words = LyricsRepository.toLyrics(record(1, 180.0, true), 180_000) as Lyrics.Synced
        assertEquals(LyricsRepository.WORD_SYNCED, LyricsRepository.rank(words))
        assertEquals(180_000L, words.recordingMs)
        assertEquals(LyricsRepository.LINE_SYNCED, LyricsRepository.rank(LyricsRepository.toLyrics(record(1, 180.0, true, lyricsfile = "?"), 180_000)))
        assertEquals(LyricsRepository.LINE_SYNCED, LyricsRepository.rank(LyricsRepository.toLyrics(record(1, 180.0, false), 180_000)))
    }

    @Test fun onlyTheSameRecordingsWordsStandInForTheExactMatch() {
        val hits = Json.parseToJsonElement(listOf(
            record(1, 180.0, false), record(2, 181.5, true), record(3, 186.0, true), record(4, 180.0, true, artist = "A Cover Band"),
            record(5, 180.0, true, title = "Another Song"), record(6, 180.4, true),
        ).toString())
        assertEquals(listOf("6", "2"), LyricsRepository.worded(hits, 180.0, "Paper Lanterns", "The Quiet Harbour").map { it["id"].toString() })
        assertTrue(LyricsRepository.worded(hits, 0.0, "Paper Lanterns", "The Quiet Harbour").isEmpty())
    }

    @Test fun communityWordsComeAfterTheOtherSourcesButBeforeLines() {
        val words = LyricsRepository.toLyrics(record(1, 180.0, true), 180_000)!!
        val lines = LyricsRepository.toLyrics(record(1, 180.0, false), 180_000)!!
        fun candidate(order: Int, source: LyricsSource, l: Lyrics, target: Int = LyricsRepository.WORD_SYNCED) =
            LyricsQuality.Candidate(LyricsRepository.placeOf(order, source, l, target), source, l)
        fun chosen(vararg all: LyricsQuality.Candidate) = LyricsQuality.choose(all.toList(), LyricsRepository.WORD_SYNCED)?.source
        assertEquals(LyricsSource.UNISON, chosen(candidate(2, LyricsSource.LRCLIB, words), candidate(9, LyricsSource.UNISON, words)))
        assertEquals(LyricsSource.LRCLIB, chosen(candidate(2, LyricsSource.LRCLIB, words), candidate(9, LyricsSource.UNISON, lines)))
        assertEquals("put first by the listener", LyricsSource.LRCLIB, chosen(candidate(0, LyricsSource.LRCLIB, words), candidate(9, LyricsSource.UNISON, words)))
        assertEquals("its lines keep their place", 2, LyricsRepository.placeOf(2, LyricsSource.LRCLIB, lines, LyricsRepository.WORD_SYNCED))
        assertEquals("so do words nobody asked for", 2, LyricsRepository.placeOf(2, LyricsSource.LRCLIB, words, LyricsRepository.LINE_SYNCED))
        assertFalse(words == lines)
    }
}
