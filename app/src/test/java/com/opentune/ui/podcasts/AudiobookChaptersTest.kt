package com.opentune.ui.podcasts

import com.opentune.data.audiobooks.Audiobooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudiobookChaptersTest {
    @Test fun namesThatCarryTheirNumbersNeedNoneBeside() {
        assertTrue(chaptersCarryNumbers(listOf("1 Laying the Lamp - 2 Counting the Oil", "3 The Ship - 4 Gulls", "5 Salt")))
        assertTrue(chaptersCarryNumbers(listOf("Chapter 1: The Storm", "Chapter 2: Fog", "Chapter 3")))
        assertTrue(chaptersCarryNumbers(listOf("01 - Harbour", "02 - Oil", "03 - Fog")))
        assertTrue(chaptersCarryNumbers(listOf("I. The Mill", "II. The River", "III. The Ferry")))
        assertTrue(chaptersCarryNumbers(listOf("Part 1", "Part 2", "Preface")))
    }

    @Test fun plainNamesGetTheirPlace() {
        assertFalse(chaptersCarryNumbers(listOf("Preface", "The Harbour at Dawn", "Oil", "Fog")))
        assertFalse(chaptersCarryNumbers(listOf("I Was There", "In the Fog", "Ivy")))
        assertFalse(chaptersCarryNumbers(listOf("1984 Revisited", "Preface", "Oil", "Fog")))
        assertFalse(chaptersCarryNumbers(emptyList()))
    }

    private val book = Audiobooks.Book("lantern", "The Lantern Keeper's Almanac", "Edda Marrow", "1:12:14")

    @Test fun theCountAndLengthAreSaidOnce() {
        val chapters = listOf(1_800_000L, 1_800_000L, 734_000L).mapIndexed { i, d -> Audiobooks.Chapter("book:lantern/$i", i + 1, "Part ${i + 1}", d) }
        assertEquals("3 chapters • 1h 12m", bookMeta(Audiobooks.BookPage(book, null, null, chapters)))
        assertEquals("1 chapter • 30m", bookMeta(Audiobooks.BookPage(book, null, null, chapters.take(1))))
    }

    @Test fun withoutChapterLengthsTheBooksOwnRuntimeIsUsed() {
        val chapters = listOf(Audiobooks.Chapter("book:lantern/0", 1, "Part 1", 0))
        assertEquals("1 chapter • 1:12:14", bookMeta(Audiobooks.BookPage(book, null, null, chapters)))
    }
}
