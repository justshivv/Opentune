package com.opentune.desktop.reco

import com.opentune.data.history.PlayRecord
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.desktop.Library
import java.nio.file.Files
import java.time.ZoneOffset
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The engine's signals as the phone reads them, on the desktop's songs and plays. */
class ListenerSignalsTest {
    @Before @After fun clean() {
        ListeningSession.clear()
        PlaylistListens.clear()
        SongTraitStore.clear()
        ListeningHabits.reset()
        TasteModel.reset()
    }

    private val hour = 60 * 60_000L
    private val day = 24 * hour
    private val now = 400 * day

    private fun song(id: String, artist: String, tier: QueueTier = QueueTier.AUTOPLAY, source: String? = null) =
        Song(id, id, artist, null, durationText = "3:00", queueTier = tier, queueSource = source)
    private fun heard(id: String, artist: String, ms: Long, at: Long) =
        PlayRecord(id, id, artist, durationText = "3:00", playedAt = at, listenedMs = ms)

    @Test fun aListenIsThroughSkippedOrPartial() {
        assertEquals(ListeningSession.Outcome.SKIPPED, ListeningSession.outcome(10_000, 180_000))
        assertEquals(ListeningSession.Outcome.SKIPPED, ListeningSession.outcome(29_999, 180_000))
        assertEquals(ListeningSession.Outcome.THROUGH, ListeningSession.outcome(108_000, 180_000))
        assertEquals(ListeningSession.Outcome.PARTIAL, ListeningSession.outcome(60_000, 180_000))
        // A long song counts as heard after two minutes.
        assertEquals(ListeningSession.Outcome.THROUGH, ListeningSession.outcome(120_000, 600_000))
        assertEquals(ListeningSession.Outcome.PARTIAL, ListeningSession.outcome(60_000, null))
    }

    @Test fun aLongBreakStartsANewSession() {
        ListeningSession.record(song("a", "A"), 5_000, 180_000, familiar = true, now = now)
        assertEquals(1, ListeningSession.snapshot(now).events.size)
        assertTrue(ListeningSession.snapshot(now + ListeningSession.GAP_MS + 1).events.isEmpty())
        ListeningSession.record(song("b", "B"), 170_000, 180_000, familiar = true, now = now + ListeningSession.GAP_MS + 1)
        assertEquals(listOf("b"), ListeningSession.snapshot(now + ListeningSession.GAP_MS + 2).events.map { it.song.videoId })
        // Barely started doesn't count.
        ListeningSession.record(song("c", "C"), 500, 180_000, familiar = true, now = now + ListeningSession.GAP_MS + 3)
        assertEquals(1, ListeningSession.snapshot(now + ListeningSession.GAP_MS + 4).events.size)
    }

    @Test fun theSessionCountsSkipsAndStreaks() {
        var t = now
        ListeningSession.record(song("a", "Liked"), 170_000, 180_000, familiar = true, now = t)
        for (id in listOf("x", "y")) ListeningSession.record(song(id, "Skipped"), 4_000, 180_000, familiar = false, now = ++t)
        val s = ListeningSession.snapshot(t)
        assertEquals(2, s.skipsOf("Skipped"))
        assertTrue(s.playedThrough("Liked"))
        assertEquals(2, s.autoplaySkipStreak)
        assertEquals(listOf("a"), s.playedThrough.map { it.videoId })
        assertEquals(listOf("y", "x"), s.skipped.map { it.videoId })
    }

    @Test fun skippingNewArtistsLowersDiscovery() {
        var t = now
        repeat(4) { ListeningSession.record(song("n$it", "New $it"), 4_000, 180_000, familiar = false, now = ++t) }
        repeat(4) { ListeningSession.record(song("k$it", "Known $it"), 170_000, 180_000, familiar = true, now = ++t) }
        assertTrue(ListeningSession.snapshot(t).discoveryShare() < ListeningSession.Snapshot.DISCOVERY)
        ListeningSession.clear()
        repeat(4) { ListeningSession.record(song("n$it", "New $it"), 170_000, 180_000, familiar = false, now = ++t) }
        repeat(4) { ListeningSession.record(song("k$it", "Known $it"), 4_000, 180_000, familiar = true, now = ++t) }
        assertTrue(ListeningSession.snapshot(t).discoveryShare() > ListeningSession.Snapshot.DISCOVERY)
    }

    @Test fun theSessionFlowsTowardsWhatWasLetPlay() {
        val calm = SongTraits(bpm = 80f, energy = 0.2f)
        val loud = SongTraits(bpm = 128f, energy = 0.9f)
        val traits = mapOf("c1" to calm, "c2" to calm, "l1" to loud)
        var t = now
        ListeningSession.record(song("c1", "A"), 170_000, 180_000, familiar = true, now = ++t)
        ListeningSession.record(song("c2", "B"), 170_000, 180_000, familiar = true, now = ++t)
        ListeningSession.record(song("l1", "C"), 3_000, 180_000, familiar = true, now = ++t)
        val s = ListeningSession.snapshot(t)
        assertTrue(s.flow(SongTraits(bpm = 82f, energy = 0.25f), traits::get) > 0.5)
        assertTrue(s.flow(SongTraits(bpm = 130f, energy = 0.85f), traits::get) < 0)
        assertEquals(0.0, s.flow(null, traits::get), 0.0)
    }

    @Test fun theProfileKnowsSongsRepeatedAndSkipped() {
        val records = buildList {
            // Played through, and again an hour later, several days running.
            for (d in 1..4) {
                add(heard("loved", "A", 175_000, now - d * day))
                add(heard("loved", "A", 175_000, now - d * day + hour))
            }
            repeat(3) { add(heard("skipped", "B", 4_000, now - (it + 1) * day)) }
        }.sortedByDescending { it.playedAt }
        val p = ListenerProfile(records, now, ZoneOffset.UTC)
        assertTrue(p.songAffinity("loved") > 0.8)
        assertTrue(p.songAffinity("skipped") < -0.3)
        assertEquals(0.0, p.songAffinity("never"), 0.0)
        assertTrue(p.repeats("loved") > 0.8)
        assertEquals(0.0, p.repeats("skipped"), 0.0)
        assertTrue(p.artistAffinity("A") > p.artistAffinity("B"))
        assertTrue(p.knows("B"))
        assertFalse(p.knows("Nobody"))
    }

    @Test fun playsKeptBeforeHowMuchWasHeardCountAsHeard() {
        // The desktop's older plays have no heard amount: neither skipped nor finished.
        val old = List(3) { PlayRecord("o$it", "o$it", "Old Fav", durationText = "3:00", playedAt = now - (it + 1) * day) }
        val p = ListenerProfile(old, now, ZoneOffset.UTC)
        assertTrue(p.songAffinity("o0") > 0)
        assertTrue(p.artistAffinity("Old Fav") > 0)
        val taste = TasteModel.Taste(old, emptySet(), now = now, profile = p)
        assertEquals(0.6 * 3, taste.artistFinished["old fav"]!!, 1e-9)
        assertTrue(taste.songSkips.isEmpty())
    }

    @Test fun recentListensWeighMoreAndTireSoon() {
        val records = listOf(
            heard("new", "Recent", 175_000, now - hour),
            heard("old", "Old", 175_000, now - 200 * day),
        )
        val p = ListenerProfile(records, now, ZoneOffset.UTC)
        assertTrue(p.artistAffinity("Recent") > p.artistAffinity("Old"))
        assertTrue(p.fatigue("new") > 0.8)
        assertTrue(p.fatigue("old") < 0.01)
    }

    @Test fun likedArtistsAndTheTimeOfDay() {
        val mornings = List(10) { heard("m$it", "Morning", 175_000, now - (it + 1) * day + 8 * hour) }
        val evenings = List(10) { heard("e$it", "Evening", 175_000, now - (it + 1) * day + 20 * hour) }
        val p = ListenerProfile((mornings + evenings).sortedByDescending { it.playedAt }, now, ZoneOffset.UTC,
            liked = listOf("Morning", "Morning", "Morning", "Evening"))
        assertEquals(1.0, p.likedArtist("Morning"), 1e-9)
        assertTrue(p.likedArtist("Evening") in 0.1..0.9)
        assertEquals(0.0, p.likedArtist("Nobody"), 0.0)
        assertTrue(p.timeOfDayLift("Morning", now + 8 * hour) > 0.3)
        assertTrue(p.timeOfDayLift("Morning", now + 20 * hour) < -0.3)
    }

    @Test fun theProfileLearnsHowTheListenerLikesItToSound() {
        val calm = SongTraits(bpm = 78f, camelot = 5, minor = true, energy = 0.25f)
        val records = List(12) { heard("c$it", "Artist $it", 175_000, now - it * day) }
        val p = ListenerProfile(records, now, ZoneOffset.UTC, traits = { if (it.startsWith("c")) calm else null })
        assertTrue(p.sound.fit(SongTraits(bpm = 80f, minor = true, energy = 0.3f)) > 0.5)
        assertTrue(p.sound.fit(SongTraits(bpm = 128f, minor = false, energy = 0.95f)) < 0)
        assertEquals(0.0, p.sound.fit(null), 0.0)
        // Too little heard says nothing.
        assertEquals(0.0, ListenerProfile(records.take(2), now, traits = { calm }).sound.fit(calm), 0.0)
    }

    @Test fun tempoKeyAndEnergyMakeASmoothOrRoughStep() {
        assertEquals(0.0, SongTraits.tempoGap(70f, 140f), 1e-9)
        assertEquals(0.0, SongTraits.tempoGap(120f, 120f), 1e-9)
        assertEquals(1.0, SongTraits.tempoGap(90f, 128f), 1e-9)
        assertEquals(0, SongTraits.keySteps(8, false, 8, true))
        assertEquals(1, SongTraits.keySteps(8, false, 9, false))
        assertEquals(1, SongTraits.keySteps(12, true, 1, true))
        val a = SongTraits(bpm = 120f, camelot = 8, minor = false, energy = 0.6f)
        assertEquals(0.0, SongTraits.roughness(a, a), 1e-9)
        assertTrue(SongTraits.roughness(a, SongTraits(bpm = 85f, camelot = 2, minor = true, energy = 0.1f)) > 0.8)
        assertEquals(0.0, SongTraits.roughness(a, null), 0.0)
    }

    @Test fun readingsOfASongAddUp() {
        val m = SongTraits(bpm = 120f, energy = 0.4f).merge(SongTraits(bpm = 124f, camelot = 3, minor = false, energy = 0.8f))
        assertEquals(122f, m.bpm!!, 0.01f)
        assertEquals(0.6f, m.energy, 0.001f)
        assertEquals(3, m.camelot)
        assertEquals(2, m.reads)
    }

    @Test fun theTraitStoreReadsBackWhatItWrites() {
        val t = SongTraits(bpm = 121.5f, camelot = 11, minor = true, energy = 0.734f, reads = 3)
        val (id, back, at) = SongTraitStore.parse(SongTraitStore.format("abc", t, 1234L))!!
        assertEquals("abc", id)
        assertEquals(t, back)
        assertEquals(1234L, at)
        val (_, bare) = SongTraitStore.parse(SongTraitStore.format("x", SongTraits(energy = 0.5f), 0L))!!
        assertNull(bare.bpm)
        assertNull(bare.minor)
        assertNull(SongTraitStore.parse("junk"))
    }

    @Test fun aSongsSoundIsKeptForThirtyDaysAfterItWasLastSeen() {
        assertEquals(30L * day, SongTraitStore.KEEP_MS)
        val t = SongTraits(bpm = 100f, energy = 0.5f)
        SongTraitStore.add("a", t, now = now)
        assertEquals(t, SongTraitStore.get("a", now + SongTraitStore.KEEP_MS - 1))
        assertNull(SongTraitStore.get("a", now + SongTraitStore.KEEP_MS))
        // Played again, it's kept longer.
        SongTraitStore.add("b", t, now = now)
        SongTraitStore.touch("b", now + SongTraitStore.KEEP_MS / 2)
        assertEquals(t, SongTraitStore.get("b", now + SongTraitStore.KEEP_MS + 1))
        // A run-out reading isn't merged into a new one.
        SongTraitStore.add("c", SongTraits(bpm = 80f, energy = 0.1f), now = now)
        SongTraitStore.add("c", t, now = now + SongTraitStore.KEEP_MS)
        assertEquals(t, SongTraitStore.get("c", now + SongTraitStore.KEEP_MS))
        // Touching a song never read keeps nothing.
        SongTraitStore.touch("never", now)
        assertNull(SongTraitStore.get("never", now))
    }

    @Test fun theTraitStoreDropsRunOutReadingsFromItsFile() {
        val folder = Files.createTempDirectory("traits").toFile()
        val fresh = System.currentTimeMillis()
        val file = java.io.File(folder, "song_traits.tsv")
        file.writeText(listOf(
            SongTraitStore.format("kept", SongTraits(bpm = 100f, energy = 0.5f), fresh - SongTraitStore.KEEP_MS / 2),
            SongTraitStore.format("gone", SongTraits(bpm = 90f, energy = 0.4f), fresh - SongTraitStore.KEEP_MS - day),
        ).joinToString("\n"))
        SongTraitStore.init(folder)
        val until = System.currentTimeMillis() + 5_000
        while (SongTraitStore.get("kept") == null && System.currentTimeMillis() < until) Thread.sleep(20)
        assertNotNull(SongTraitStore.get("kept"))
        assertNull(SongTraitStore.get("gone"))
        while (file.readText().contains("gone") && System.currentTimeMillis() < until) Thread.sleep(20)
        assertFalse(file.readText().contains("gone"))
    }

    @Test fun habitsMoveHowMuchNewMusicComes() {
        val start = ListeningHabits.discovery()
        assertEquals(ListeningSession.Snapshot.DISCOVERY, start, 1e-9)
        repeat(100) { ListeningHabits.observe(familiar = false, through = false); ListeningHabits.observe(familiar = true, through = true) }
        assertTrue(ListeningHabits.discovery() < start)
        ListeningHabits.reset()
        repeat(100) { ListeningHabits.observe(familiar = false, through = true) }
        assertTrue(ListeningHabits.discovery() > start)
        // The session starts from the habit.
        assertEquals(ListeningHabits.discovery(), ListeningSession.Snapshot(emptyList()).discoveryShare(), 1e-9)
    }

    @Test fun smoothnessFollowsWhatTheModelLearns() {
        assertEquals(1.0, TasteModel.smoothness(), 1e-9)
        val calm = SongTraits(bpm = 80f, energy = 0.2f)
        val loud = SongTraits(bpm = 140f, energy = 0.95f)
        val traits = mapOf("c" to calm, "c2" to calm, "l" to loud)
        var t = now
        ListeningSession.record(song("c", "A"), 170_000, 180_000, familiar = true, now = ++t)
        val profile = ListenerProfile(emptyList(), now, ZoneOffset.UTC, traits = traits::get)
        val taste = TasteModel.Taste(emptyList(), emptySet(), ListeningSession.snapshot(t), now, profile = profile)
        // Songs that flowed are let play, songs that jarred are skipped: flowing counts for more.
        repeat(60) {
            TasteModel.learn(song("c2", "B"), playedThrough = true, taste = taste)
            TasteModel.learn(song("l", "C"), playedThrough = false, taste = taste)
        }
        assertTrue(TasteModel.smoothness() > 1.0)
    }

    @Test fun theListenersOwnChoicesTeachLessThanTheQueues() {
        val taste = TasteModel.Taste(emptyList(), emptySet(), now = now, profile = ListenerProfile(emptyList(), now, ZoneOffset.UTC))
        val before = TasteModel.current()
        TasteModel.learn(song("a", "A"), playedThrough = false, taste = taste, weight = 1.0)
        val full = TasteModel.current().zip(before.toList()) { a, b -> kotlin.math.abs(a - b) }.sum()
        TasteModel.reset()
        TasteModel.learn(song("a", "A"), playedThrough = false, taste = taste, weight = Recommender.OWN_CHOICE_WEIGHT)
        val own = TasteModel.current().zip(before.toList()) { a, b -> kotlin.math.abs(a - b) }.sum()
        assertTrue(own > 0)
        assertTrue(own < full)
        assertEquals(Recommender.OWN_CHOICE_WEIGHT, own / full, 0.02)
    }

    @Test fun playlistsPlayedMostLiftTheirArtists() {
        repeat(10) { PlaylistListens.record(song("g$it", "Gym Artist", QueueTier.CONTEXT, "Gym"), ListeningSession.Outcome.THROUGH, now) }
        PlaylistListens.record(song("o", "Once", QueueTier.CONTEXT, "Rare"), ListeningSession.Outcome.THROUGH, now)
        repeat(3) { PlaylistListens.record(song("s$it", "Skipped Artist", QueueTier.CONTEXT, "Gym"), ListeningSession.Outcome.SKIPPED, now) }
        // AutoPlay's songs aren't a playlist the listener chose.
        PlaylistListens.record(song("a", "Auto", QueueTier.AUTOPLAY, "Gym"), ListeningSession.Outcome.THROUGH, now)
        assertTrue(PlaylistListens.lift("Gym Artist", now) > 0.9)
        assertTrue(PlaylistListens.lift("Once", now) < 0.3)
        assertEquals(0.0, PlaylistListens.lift("Skipped Artist", now), 0.0)
        assertEquals(0.0, PlaylistListens.lift("Auto", now), 0.0)
        // Months later it has faded relative to a playlist played since.
        val later = now + 4 * PlaylistListens.HALF_LIFE_MS
        PlaylistListens.record(song("n", "New Love", QueueTier.CONTEXT, "Fresh"), ListeningSession.Outcome.THROUGH, later)
        assertTrue(PlaylistListens.lift("New Love", later) > PlaylistListens.lift("Gym Artist", later))
        val copy = PlaylistListens.decode(PlaylistListens.encode(PlaylistListens.snapshot()))
        assertEquals(PlaylistListens.lift("Gym Artist", later), PlaylistListens.liftIn(copy, "Gym Artist", later), 1e-3)
    }

    @Test fun aPlaylistIsKnownByItsIdOrName() {
        assertEquals("id:PL1", PlaylistListens.keyOf(song("a", "A").copy(playbackSourceId = "PL1", queueSource = "Mine")))
        assertEquals("name:mine", PlaylistListens.keyOf(song("a", "A", source = " Mine ")))
        assertNull(PlaylistListens.keyOf(song("a", "A")))
    }

    @Test fun savedWeightsCarryOverToMoreFeatures() {
        val nine = List(9) { it.toDouble() }
        val fourteen = List(14) { it.toDouble() }
        assertEquals(TasteModel.FEATURES, TasteModel.migrate(nine)!!.size)
        assertEquals(8.0, TasteModel.migrate(nine)!![8], 0.0)
        assertEquals(13.0, TasteModel.migrate(fourteen)!![13], 0.0)
        assertEquals(TasteModel.FEATURES, TasteModel.migrate(fourteen)!!.size)
        assertNotNull(TasteModel.migrate(List(TasteModel.FEATURES) { 0.0 }))
        assertNull(TasteModel.migrate(List(5) { 0.0 }))
        assertNull(TasteModel.migrate(null))
    }

    @Test fun repeatsLikesAndSoundRaiseTheChanceOfPlayingThrough() {
        val records = buildList {
            for (d in 1..3) {
                add(heard("loved", "A", 175_000, now - d * day))
                add(heard("loved", "A", 175_000, now - d * day + hour))
            }
            add(heard("meh", "A", 175_000, now - 10 * day))
        }.sortedByDescending { it.playedAt }
        val taste = TasteModel.Taste(records, emptySet(), now = now, profile = ListenerProfile(records, now, ZoneOffset.UTC))
        assertTrue(TasteModel.score(song("loved", "A"), 0.5, taste) > TasteModel.score(song("meh", "A"), 0.5, taste))
        val lifted = TasteModel.Taste(records, emptySet(), now = now, profile = ListenerProfile(records, now, ZoneOffset.UTC), playlistLiftOf = { 1.0 })
        assertTrue(TasteModel.score(song("n", "Z"), 0.5, lifted) > TasteModel.score(song("n", "Z"), 0.5, taste))
    }

    @Test fun aVersionIsKnownByItsAside() {
        assertTrue(TasteModel.isVersion(Song("a", "Song (Live)", "A", null)))
        assertTrue(TasteModel.isVersion(Song("a", "Song - Slowed + Reverb", "A", null)))
        assertFalse(TasteModel.isVersion(Song("a", "Live Forever", "A", null)))
    }

    @Test fun theClockCountsOnlyTimeHeard() {
        val clock = ListenClock()
        val ms = 1_000_000L
        assertNull(clock.start(song("a", "A"), playedAt = 10, now = 0))
        assertTrue(clock.isOn("a"))
        clock.tick(true, 0, nanos = 0, now = 0)
        clock.tick(true, 200_000, nanos = 250 * ms, now = 250)
        // Paused for a minute: not heard.
        clock.tick(false, 200_000, nanos = 500 * ms, now = 500)
        clock.tick(false, 200_000, nanos = 60_500 * ms, now = 60_500)
        clock.tick(true, 200_000, nanos = 60_750 * ms, now = 60_750)
        clock.tick(true, 200_000, nanos = 61_000 * ms, now = 61_000)
        // The computer asleep for an hour counts as a moment only.
        clock.tick(true, 200_000, nanos = 3_661_000 * ms, now = 3_661_000)
        val first = clock.start(song("b", "B"), playedAt = 20, now = 3_661_000)!!
        assertEquals("a", first.song.videoId)
        assertEquals(250 + 250 + ListenClock.MAX_STEP_MS, first.heardMs)
        assertEquals(200_000L, first.lengthMs)
        assertEquals(10L, first.playedAt)
        assertEquals(3_661_000L, first.endedAt)
        // A song's listed length stands until the player knows better.
        val second = clock.end()!!
        assertEquals(180_000L, second.lengthMs)
        assertEquals(0L, second.heardMs)
        assertNull(clock.end())
        assertFalse(clock.isOn("b"))
    }

    @Test fun howMuchWasHeardIsSavedWithThePlay() {
        Library.useFile(Files.createTempDirectory("heard").resolve("desktop.json").toFile())
        val s = Song("hhhhhhhhhhh", "Heard", "Someone", null, "3:00")
        val at = Library.played(s)
        Library.heard(s.videoId, at, 42_000)
        Library.played(Song("iiiiiiiiiii", "Next", "Someone", null, "3:00"))
        val history = Library.history()
        assertEquals(listOf("iiiiiiiiiii", "hhhhhhhhhhh"), history.map { it.videoId })
        assertEquals(42_000L, history.last().listenedMs)
        assertEquals(0L, history.first().listenedMs)
    }
}
