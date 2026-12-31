package com.opentune.playback

import com.opentune.data.history.PlayRecord
import com.opentune.data.library.HiddenList
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.reco.ListenerProfile
import com.opentune.data.reco.ListeningSession
import com.opentune.data.reco.SongTraits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneOffset
import kotlin.random.Random

class QueueEngineTest {
    private fun song(id: String, artist: String, album: String? = null, tier: QueueTier = QueueTier.AUTOPLAY) =
        Song(id, id, artist, null, durationText = "3:00", albumName = album, queueTier = tier)

    private fun noAdjacentArtists(list: List<Song>) = list.zipWithNext().none { (a, b) -> a.artist == b.artist }

    @Test fun aShuffleUsesTheProfileKeptReadyWhileItIsFresh() {
        val hour = 60 * 60_000L
        val now = 500_000 * hour
        val kept = ListenerProfile.current(listOf(PlayRecord("a", "a", "A", durationText = "3:00", playedAt = now - hour, listenedMs = 180_000)), now = now)
        assertTrue(kept === ListenerProfile.gathered(now + hour))
        assertNull(ListenerProfile.gathered(now + 3 * hour))
    }

    @Test fun theLikeliestComeFirstButArtistsAreSpread() {
        val scored = listOf(
            song("a1", "A") to 0.9, song("a2", "A") to 0.85, song("a3", "A") to 0.8,
            song("b1", "B") to 0.5, song("c1", "C") to 0.4, song("d1", "D") to 0.3,
        )
        val out = QueueEngine.sequence(scored, emptyList(), known = { true }, discovery = 0.0)
        assertEquals("a1", out.first().videoId)
        // Not the same artist within three songs while others are there.
        assertEquals(listOf("a1", "b1", "c1", "a2", "d1", "a3"), out.map { it.videoId })
    }

    @Test fun theQueueBeforeCountsForTheSpacingAndAlbums() {
        val before = listOf(song("x", "A", album = "Album"))
        val scored = listOf(song("a2", "A") to 0.9, song("b2", "B", album = "Album") to 0.8, song("c", "C") to 0.5)
        assertEquals("c", QueueEngine.sequence(scored, before, known = { true }, discovery = 0.0).first().videoId)
    }

    @Test fun aFamiliarArtistLeadsAndNewOnesComeInAtTheShareAsked() {
        val scored = listOf(
            song("n1", "New1") to 0.9, song("n2", "New2") to 0.88, song("k1", "Known1") to 0.85,
            song("k2", "Known2") to 0.84, song("n3", "New3") to 0.83, song("k3", "Known3") to 0.82,
        )
        val known = { a: String -> a.startsWith("Known") }
        val out = QueueEngine.sequence(scored, emptyList(), known, discovery = 0.5)
        assertEquals("k1", out.first().videoId)
        assertEquals(3, out.take(6).count { it.artist.startsWith("New") })
        // A song far below the best isn't brought up for being new.
        val far = listOf(song("k", "Known") to 0.9, song("n", "New") to 0.2, song("k2", "Known2") to 0.85)
        assertEquals(listOf("k", "k2", "n"), QueueEngine.sequence(far, emptyList(), known, discovery = 0.9).map { it.videoId })
    }

    @Test fun aSmootherNextSongWinsWhenTheScoresAreClose() {
        val calm = SongTraits(bpm = 80f, camelot = 5, minor = true, energy = 0.2f)
        val loud = SongTraits(bpm = 140f, camelot = 11, minor = false, energy = 0.95f)
        val traits = mapOf("prev" to calm, "loud" to loud, "calm" to calm.copy(bpm = 82f))
        val scored = listOf(song("loud", "L") to 0.8, song("calm", "C") to 0.75)
        val out = QueueEngine.sequence(scored, listOf(song("prev", "P")), known = { true }, discovery = 0.0, traits = { traits[it.videoId] })
        assertEquals("calm", out.first().videoId)
        // Without knowing how they sound, the score decides.
        assertEquals("loud", QueueEngine.sequence(scored, listOf(song("prev", "P")), known = { true }, discovery = 0.0).first().videoId)
        // A much likelier song still wins over a smoother one.
        val apart = listOf(song("loud", "L") to 0.95, song("calm", "C") to 0.5)
        assertEquals("loud", QueueEngine.sequence(apart, listOf(song("prev", "P")), known = { true }, discovery = 0.0, traits = { traits[it.videoId] }).first().videoId)
    }

    @Test fun radioFollowsWhatWasLetPlayAfterSkips() {
        ListeningSession.clear()
        val liked = song("liked", "Liked", tier = QueueTier.CONTEXT)
        var t = 1_000_000L
        ListeningSession.record(liked, 170_000, 180_000, familiar = true, now = ++t)
        val s1 = song("s1", "S1"); val s2 = song("s2", "S2")
        ListeningSession.record(s1, 3_000, 180_000, familiar = false, now = ++t)
        ListeningSession.record(s2, 3_000, 180_000, familiar = false, now = ++t)
        val queue = listOf(liked, s1, s2, song("last", "Last"))
        val seeds = QueueEngine.seeds(queue, ListeningSession.snapshot(t)) { true }
        assertEquals("liked", seeds.first().videoId)
        assertTrue(seeds.any { it.videoId == "last" })
        assertTrue(seeds.none { it.videoId == "s1" || it.videoId == "s2" })
        assertTrue(seeds.size <= Autoplay.MAX_SEEDS)
        ListeningSession.clear()
        // With nothing this session, the queue's own seeds.
        assertEquals(Autoplay.seeds(queue) { true }, QueueEngine.seeds(queue, ListeningSession.snapshot(t)) { true })
    }

    @Test fun steeringMovesOnlyAutoplaysSongs() {
        val records = List(10) { PlayRecord("f$it", "f$it", "Fav", durationText = "3:00", playedAt = 1_000L * it, listenedMs = 175_000) } +
            List(5) { PlayRecord("x$it", "x$it", "Skipper", durationText = "3:00", playedAt = 1_000L * it, listenedMs = 3_000) }
        val profile = ListenerProfile(records.sortedByDescending { it.playedAt }, 100_000L, ZoneOffset.UTC)
        val taste = com.opentune.data.reco.TasteModel.Taste(records, emptySet(), profile = profile)
        com.opentune.data.reco.TasteModel.reset()
        val upcoming = listOf(
            song("u1", "Skipper"), song("mine", "Mine", tier = QueueTier.USER), song("u2", "Fav"), song("u3", "Other"),
        )
        val out = QueueEngine.steer(upcoming, taste, emptyList())!!
        assertEquals("mine", out[1].videoId)
        assertEquals(upcoming.map { it.videoId }.toSet(), out.map { it.videoId }.toSet())
        assertTrue(out.indexOfFirst { it.videoId == "u2" } < out.indexOfFirst { it.videoId == "u1" })
        // Nothing to move.
        assertNull(QueueEngine.steer(listOf(song("only", "A"), song("mine", "M", tier = QueueTier.USER)), taste, emptyList()))
    }

    @Test fun shuffleSpreadsArtistsAndIsDifferentEachTime() {
        val songs = (0 until 30).map { song("s$it", "Artist ${it % 5}") }
        val a = QueueEngine.shuffle(songs, Random(1), null) { it }
        val b = QueueEngine.shuffle(songs, Random(2), null) { it }
        assertEquals(songs.toSet(), a.toSet())
        assertTrue(a != b)
        assertTrue(noAdjacentArtists(a))
        assertTrue(noAdjacentArtists(b))
        // One artist with most of the list still never bunches more than it must.
        val lopsided = (0 until 8).map { song("m$it", "Main") } + (0 until 4).map { song("o$it", "Other $it") }
        val c = QueueEngine.shuffle(lopsided, Random(3), null) { it }
        assertEquals(12, c.size)
        assertTrue(c.zipWithNext().count { (x, y) -> x.artist == y.artist } <= 4)
    }

    @Test fun shuffleSendsBackWhatWasJustHeardAndWhatIsAlwaysSkipped() {
        val now = 100 * 24 * 60 * 60_000L
        val records = listOf(
            PlayRecord("heard", "heard", "A0", durationText = "3:00", playedAt = now - 60_000, listenedMs = 175_000),
        ) + List(4) { PlayRecord("skip", "skip", "A1", durationText = "3:00", playedAt = now - (it + 2) * 86_400_000L, listenedMs = 3_000) }
        val profile = ListenerProfile(records, now, ZoneOffset.UTC)
        val songs = (0 until 20).map { song(if (it == 0) "heard" else if (it == 1) "skip" else "s$it", "A$it") }
        var heardPlace = 0; var skipPlace = 0
        repeat(40) { seed ->
            val out = QueueEngine.shuffle(songs, Random(seed), profile) { it }
            heardPlace += out.indexOfFirst { it.videoId == "heard" }
            skipPlace += out.indexOfFirst { it.videoId == "skip" }
        }
        // On average in the back half of the list.
        assertTrue(heardPlace / 40.0 > 11)
        assertTrue(skipPlace / 40.0 > 10)
    }

    /** A long playlist, twenty of its songs played to the end on each of ten days, none of them today. */
    private val longList = (0 until 1_400).map { song("s$it", "A$it") }
    private fun favourites(size: Int): ListenerProfile {
        val now = 100 * 24 * 60 * 60_000L
        val records = List(size * 10) {
            PlayRecord("s${it % size}", "t", "A${it % size}", durationText = "3:00", playedAt = now - (2 + it / size) * 86_400_000L, listenedMs = 178_000)
        }
        return ListenerProfile(records, now, ZoneOffset.UTC)
    }

    /** #213, #264: the songs played most kept opening every shuffle, so they were played more still. */
    @Test fun plainShuffleGivesAFavouriteNoBetterPlaceAndSmartShuffleDoes() {
        val list = longList.take(200)
        val profile = favourites(20)
        assertTrue(profile.songAffinity("s0") > 0)
        fun early(smart: Boolean) = (0 until 400).sumOf { seed ->
            QueueEngine.shuffle(list, Random(seed), profile, smart) { it }.take(20).count { it.videoId.drop(1).toInt() < 20 }
        } / 400.0
        // Two of the first twenty by chance alone.
        val plain = early(smart = false)
        assertTrue("$plain", plain in 1.7..2.3)
        val smart = early(smart = true)
        assertTrue("$smart", smart > 2.6)
    }

    @Test fun plainShuffleDoesntPairSongsByHowTheySound() {
        val calm = SongTraits(bpm = 80f, energy = 0.2f)
        val loud = SongTraits(bpm = 140f, energy = 0.95f)
        val profile = ListenerProfile(emptyList(), 0L, ZoneOffset.UTC) { if (it.drop(1).toInt() % 2 == 0) calm else loud }
        val list = longList.take(60)
        val unknown = QueueEngine.shuffle(list, Random(7), null) { it }
        assertEquals(unknown, QueueEngine.shuffle(list, Random(7), profile) { it })
        assertTrue(unknown != QueueEngine.shuffle(list, Random(7), profile, smart = true) { it })
    }

    @Test fun aLongPlaylistIsShuffledWholeAndOpensDifferently() {
        val a = QueueEngine.shuffle(longList, Random(1), favourites(20)) { it }
        val b = QueueEngine.shuffle(longList, Random(2), favourites(20)) { it }
        assertEquals(longList.toSet(), a.toSet())
        assertEquals(longList.size, a.size)
        assertTrue(a.take(20).intersect(b.take(20).toSet()).size <= 3)
    }

    @Test fun aJarringStepIsEasedBySwappingNeighbours() {
        val calm = SongTraits(bpm = 80f, energy = 0.2f)
        val loud = SongTraits(bpm = 140f, energy = 0.95f)
        val t = mapOf("c1" to calm, "l1" to loud, "c2" to calm, "l2" to loud)
        val ordered = listOf(song("c1", "A"), song("l1", "B"), song("c2", "C"), song("l2", "D"))
        val out = QueueEngine.smoothed(ordered, { it.artist }) { t[it.videoId] }
        assertEquals(listOf("c1", "c2", "l1", "l2"), out.map { it.videoId })
        // Unknown songs stay as they are.
        assertEquals(ordered, QueueEngine.smoothed(ordered, { it.artist }) { null })
    }

    @Test fun smartShufflePicksGoAfterTheirSeedWithListSongsBetween() {
        val list = (1..10).map { song("l$it", "L$it", tier = QueueTier.CONTEXT) }
        val picks = listOf(song("p1", "P1") to "l3", song("p2", "P2") to "l1", song("l5", "L5") to "l2")
        val out = SmartShuffle.place(list, picks, HiddenList.EMPTY, every = 4)
        val ids = out.map { it.videoId }
        assertEquals(list.size + 2, out.size)
        // p2's seed is first, but two list songs come before any pick.
        assertTrue(ids.indexOf("p2") >= 2)
        assertTrue(ids.indexOf("p1") > ids.indexOf("l3"))
        assertTrue(out.filter { it.smartShuffle }.map { it.videoId }.toSet() == setOf("p1", "p2"))
        val gaps = out.indices.filter { out[it].smartShuffle }.zipWithNext { a, b -> b - a - 1 }
        assertTrue(gaps.all { it >= SmartShuffle.MIN_BETWEEN })
    }

    @Test fun aSongInAnotherLanguageOrStyleScoresLower() {
        val target = com.opentune.data.reco.SongStyle.target(listOf(Song("h1", "तुम ही हो", "", null), Song("h2", "केसरिया", "", null)))
        val hindi = Song("h3", "चन्ना मेरेया", "", null)
        val english = Song("e1", "Perfect", "", null)
        assertEquals(0.5, QueueEngine.styled(english, 0.5, null), 1e-9)
        assertEquals(0.5, QueueEngine.styled(hindi, 0.5, target), 1e-9)
        assertTrue(QueueEngine.styled(english, 0.5, target) < 0.4)
    }
}
