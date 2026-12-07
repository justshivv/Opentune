package com.opentune.data.reco

import com.opentune.data.history.PlayRecord
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset

class ListenerPortraitTest {
    @After fun clean() {
        ListeningSession.clear()
        TasteModel.reset()
        ListeningHabits.reset()
    }

    private val hour = 60 * 60_000L
    private val day = 24 * hour
    // A Wednesday, midnight UTC.
    private val now = java.time.LocalDate.of(2026, 12, 2).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

    private fun play(id: String, artist: String, at: Long, ms: Long = 180_000) =
        PlayRecord(id, id, artist, durationText = "3:00", playedAt = at, listenedMs = ms)

    @Test fun countsHowTheyListen() {
        // Newest first, as History keeps them: three songs at 23:00 on three days, one skipped.
        val records = listOf(
            play("a", "Low", now - 1 * day + 23 * hour),
            play("b", "Low", now - 2 * day + 23 * hour, ms = 10_000),
            play("a", "Low", now - 3 * day + 23 * hour),
            play("c", "Daughter, Low", now - 3 * day + 23 * hour + 5 * 60_000),
        ).sortedByDescending { it.playedAt }
        val l = ListenerPortrait.listening(records, now, ZoneOffset.UTC)
        assertEquals(4, l.plays)
        assertEquals(3, l.activeDays)
        assertEquals(3, l.songs)
        assertEquals(2, l.artists)
        assertEquals(0.25, l.skipShare!!, 1e-9)
        assertEquals(0.75, l.finishShare!!, 1e-9)
        // Three of the four plays were a song's first.
        assertEquals(0.75, l.firstListenShare!!, 1e-9)
        assertEquals(1.0, l.byPart[3], 1e-9)
        assertEquals(4, l.byHour[23])
        // The two on day three run together: three sessions.
        assertEquals(3, l.sessions)
        assertEquals("Low", l.topArtists.first().name)
        assertEquals(3, l.topArtists.first().plays)
        // The history starts inside the window: no count of new artists.
        assertNull(l.newArtists)
    }

    @Test fun newArtistsOnlyWhenTheHistoryGoesBackFurther() {
        val records = listOf(
            play("x", "Low", now - day),
            play("y", "Mitski", now - 2 * day),
            play("z", "Low", now - 200 * day),
        )
        assertEquals(1, ListenerPortrait.listening(records, now, ZoneOffset.UTC).newArtists)
    }

    @Test fun namesWhatStandsOut() {
        // Forty nights of the same song by the same artist, every one played through.
        val records = (1..40).map { play("same", "Low", now - it * day + 2 * hour) }
        val traits = ListenerPortrait.traits(
            ListenerPortrait.listening(records, now, ZoneOffset.UTC),
            ListenerPortrait.Sound(energy = 0.2, bpm = 90.0, minorShare = 0.8),
        )
        for (t in listOf(ListenerPortrait.Trait.NIGHT_OWL, ListenerPortrait.Trait.COMFORT, ListenerPortrait.Trait.DEVOTED,
            ListenerPortrait.Trait.ON_REPEAT, ListenerPortrait.Trait.FINISHER, ListenerPortrait.Trait.CALM, ListenerPortrait.Trait.MINOR_KEYS)) {
            assertTrue("$t in $traits", t in traits)
        }
        assertTrue(ListenerPortrait.Trait.SKIPPER !in traits)
        assertTrue(ListenerPortrait.Trait.EXPLORER !in traits)
    }

    @Test fun saysNothingWithTooLittleListening() {
        val records = (1..5).map { play("s$it", "Low", now - it * hour) }
        assertTrue(ListenerPortrait.traits(ListenerPortrait.listening(records, now, ZoneOffset.UTC), null).isEmpty())
    }

    @Test fun reportsWhereTheEngineIs() {
        val records = listOf(play("a", "Low", now - day), play("b", "Mitski", now - 2 * day))
        val start = TasteModel.state()
        assertEquals(0, start.learned)
        val taste = TasteModel.Taste(records, emptySet(), now = now)
        val song = Song("n", "n", "Someone New", null, durationText = "3:00")
        repeat(30) { TasteModel.learn(song, playedThrough = false, taste = taste) }
        val state = TasteModel.state()
        assertEquals(30, state.learned)

        ListeningSession.record(Song("a", "a", "Low", null, queueTier = QueueTier.AUTOPLAY), 180_000, 180_000, familiar = true, now = now - 60_000)
        ListeningSession.record(Song("q", "q", "Mitski", null, queueTier = QueueTier.AUTOPLAY), 5_000, 180_000, familiar = true, now = now)
        val engine = ListenerPortrait.engine(
            records, state, TasteModel.featureNames, 0.3, 0.5, 0.7, 1.0, songsRead = 12, soundReady = false, liked = 4,
            session = ListeningSession.snapshot(now),
        )
        assertTrue(engine.moved > 0)
        assertTrue(engine.shifts.isNotEmpty())
        // Skipping songs never played makes "never played" count for less.
        val never = engine.shifts.firstOrNull { it.feature == TasteModel.featureNames[8] }
        assertTrue(never == null || never.now < never.start)
        assertEquals(2, engine.artistsKnown)
        assertEquals(2, engine.session!!.songs)
        assertEquals(1, engine.session!!.skipped)
        assertEquals(1, engine.session!!.autoplaySkipStreak)
        assertEquals(TasteModel.featureNames.size, start.start.size)
    }

    @Test fun anUntouchedModelHasNotMoved() {
        val engine = ListenerPortrait.engine(
            emptyList(), TasteModel.state(), TasteModel.featureNames, 0.3, 0.5, 0.7, 1.0, 0, false, 0, ListeningSession.snapshot(now),
        )
        assertEquals(0.0, engine.moved, 1e-12)
        assertTrue(engine.shifts.isEmpty())
        assertNull(engine.session)
    }
}
