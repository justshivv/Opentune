package com.opentune.data.history

import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WrappedTest {
    private val utc = TimeZone.getTimeZone("UTC")

    private fun at(day: Int, hour: Int): Long = Calendar.getInstance(utc).apply {
        clear(); set(2026, Calendar.MARCH, day, hour, 0, 0)
    }.timeInMillis

    private fun play(id: String, artist: String, day: Int, hour: Int, minutes: Long = 3, album: String? = null) =
        PlayRecord(id, "Song $id", artist, "https://img.invalid/$id=w60-h60", "3:00", album, at(day, hour), minutes * 60_000)

    private val records = listOf(
        play("a", "Anuv Jain", 1, 23),
        play("a", "Anuv Jain", 1, 23),
        play("a", "Anuv Jain", 1, 0),
        play("b", "Anuv Jain, Lost Stories", 2, 22, album = "Husn"),
        play("c", "Arijit Singh", 3, 21, album = "Husn"),
        play("d", "The Weeknd", 5, 9, minutes = 10),
    ).sortedByDescending { it.playedAt }

    @Test fun sumsTimeAndCountsWhatWasPlayed() {
        val s = Wrapped.summarize(records, at(1, 0), at(31, 0), utc)
        assertEquals(6, s.plays)
        assertEquals(25, s.minutes)
        assertEquals(4, s.songs)
        assertEquals(3, s.artists)
    }

    @Test fun ranksArtistsBySongsPlayedCountingFeaturesForTheLead() {
        val s = Wrapped.summarize(records, at(1, 0), at(31, 0), utc)
        assertEquals("Anuv Jain", s.topArtists.first().title)
        assertEquals(4, s.topArtists.first().plays)
        assertEquals("Song a", s.topSongs.first().title)
        assertEquals("Husn", s.topAlbum?.title)
    }

    @Test fun readsThePartOfTheDayNotJustThePeakHour() {
        val s = Wrapped.summarize(records, at(1, 0), at(31, 0), utc)
        // One long morning listen makes 9 AM the single biggest hour, but the nights add up to more.
        assertEquals(9, s.peakHour)
        assertEquals(Wrapped.Clock.NIGHT, s.clock)
        // The hour told with "Night owl" is the night's own busiest: two listens at 11 pm.
        assertEquals(23, s.clockHour)
    }

    @Test fun findsTheStreakTheBusiestDayAndTheSongOnRepeat() {
        val s = Wrapped.summarize(records, at(1, 0), at(31, 0), utc)
        assertEquals(3, s.streakDays)
        assertEquals(at(5, 0), s.busiestDayMs)
        assertEquals("Song a", s.onRepeat?.title)
        assertEquals(3, s.onRepeat?.plays)
        assertEquals("Song a", s.first?.title)
    }

    @Test fun leavesOutWhatCameBeforeThePeriod() {
        val s = Wrapped.summarize(records, at(3, 0), at(31, 0), utc)
        assertEquals(2, s.plays)
        assertNull(s.onRepeat)
        assertEquals(12, s.months.size)
        assertTrue(s.months.last().second >= 25)
    }

    @Test fun anEmptyHistoryIsEmpty() {
        val s = Wrapped.summarize(emptyList(), 0, at(31, 0), utc)
        assertTrue(s.isEmpty)
        assertEquals(0, s.streakDays)
        assertNull(s.first)
    }

    @Test fun ranksUpToFiveAlbumsWithTheCreditTheirSongsCarryMost() {
        val more = records + listOf(
            play("e", "Lost Stories", 6, 10, album = "Trips"),
            play("f", "Anuv Jain, Lost Stories", 7, 10, album = "Husn"),
        )
        val s = Wrapped.summarize(more, at(1, 0), at(31, 0), utc)
        assertEquals(listOf("Husn", "Trips"), s.topAlbums.map { it.title })
        assertEquals(3, s.topAlbums.first().plays)
        assertEquals("Anuv Jain, Lost Stories", s.topAlbums.first().subtitle)
        assertEquals(s.topAlbum?.title, s.topAlbums.first().title)
    }

    @Test fun keepsTheMinutesOfEachDayAndOneCoverPerSong() {
        val s = Wrapped.summarize(records, at(1, 0), at(31, 0), utc)
        assertEquals(mapOf(at(1, 0) to 9L, at(2, 0) to 3L, at(3, 0) to 3L, at(5, 0) to 10L), s.days)
        assertEquals(listOf("a", "b", "c", "d").map { "https://img.invalid/$it=w60-h60" }.toSet(), s.covers.toSet())
        assertEquals("https://img.invalid/a=w60-h60", s.covers.first())
        // Ranked like the top artists: plays, then time.
        assertEquals(listOf("Anuv Jain", "The Weeknd", "Arijit Singh"), s.artistNames)
    }

    @Test fun ranksGenresByMinutesOnlyWhereTheyAreKnown() {
        val genres = mapOf("Anuv Jain" to "Indie Pop", "The Weeknd" to "R&B")
        val s = Wrapped.summarize(records, at(1, 0), at(31, 0), utc, genreOf = genres::get)
        // Anuv Jain's four listens (12 minutes) beat The Weeknd's one long one; Arijit Singh has none known.
        assertEquals(listOf("Indie Pop" to 12L, "R&B" to 10L), s.genres)
        assertTrue(Wrapped.summarize(records, at(1, 0), at(31, 0), utc).genres.isEmpty())
    }

    @Test fun laysTheDaysOutAsTwelveMonthsOfDays() {
        val s = Wrapped.summarize(records, at(1, 0), at(31, 0), utc)
        val jan = Calendar.getInstance(utc).apply { clear(); set(2026, Calendar.JANUARY, 15) }.timeInMillis
        val grid = Wrapped.yearGrid(s.days, jan, utc, java.util.Locale.ENGLISH)
        assertEquals(12, grid.size)
        assertEquals(listOf(31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31), grid.map { it.minutes.size })
        assertEquals("Jan", grid.first().name)
        assertEquals("Dec", grid.last().name)
        val march = grid[2]
        assertEquals(at(1, 0), march.startMs)
        assertEquals(listOf(9L, 3L, 3L, 0L, 10L), march.minutes.take(5))
        assertEquals(25L, grid.sumOf { it.minutes.sum() })
    }

    @Test fun anEmptyHistoryHasNothingToRank() {
        val s = Wrapped.summarize(emptyList(), 0, at(31, 0), utc) { "Pop" }
        assertTrue(s.topAlbums.isEmpty() && s.days.isEmpty() && s.covers.isEmpty() && s.genres.isEmpty())
        assertEquals(0L, Wrapped.yearGrid(s.days, at(1, 0), utc).sumOf { it.minutes.sum() })
    }

    @Test fun guessesTheLengthOfAnUnmeasuredListen() {
        assertEquals(245_000, Wrapped.listenedMs(PlayRecord("x", "t", "a", durationText = "4:05", playedAt = 0)))
        assertEquals(180_000, Wrapped.listenedMs(PlayRecord("x", "t", "a", playedAt = 0)))
    }

    @Test fun theTopArtistsPagePlaysAnotherOfTheirSongsThanTheTopSong() {
        // "a" is played most and is the top artist's, who also has "b": their page plays "b".
        val records = List(5) { play("a", "Ann", 2 + it, 10) } + List(3) { play("b", "Ann", 2 + it, 12) } + play("c", "Cy", 3, 9)
        val s = Wrapped.summarize(records, at(1, 0), at(31, 0), utc)
        assertEquals("a", s.topSongs.first().song?.videoId)
        assertEquals("b", s.topArtists.first().song?.videoId)
        // An artist with only the top song keeps it.
        val only = Wrapped.summarize(List(4) { play("a", "Ann", 2 + it, 10) } + play("c", "Cy", 3, 9), at(1, 0), at(31, 0), utc)
        assertEquals("a", only.topArtists.first().song?.videoId)
    }
}
