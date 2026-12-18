package com.opentune.playback

import com.opentune.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoplayTest {

    private fun song(id: String) = Song(videoId = id, title = id, artist = "", thumbnailUrl = null)
    private fun by(id: String, artist: String) = Song(videoId = id, title = id, artist = artist, thumbnailUrl = null)

    @Test
    fun emptyQueueNeverExtends() {
        assertFalse(Autoplay.shouldExtend(remaining = 0, queueSize = 0))
    }

    @Test
    fun singleTrackExtendsSoTappingASongStartsRadio() {
        assertTrue(Autoplay.shouldExtend(remaining = 0, queueSize = 1))
    }

    @Test
    fun startsFetchingWithTenTracksLeftInPlayOrder() {
        assertFalse(Autoplay.shouldExtend(remaining = 11, queueSize = 20))
        assertTrue(Autoplay.shouldExtend(remaining = 10, queueSize = 20))
        assertTrue(Autoplay.shouldExtend(remaining = 3, queueSize = 5))
        assertTrue(Autoplay.shouldExtend(remaining = 0, queueSize = 5))
    }

    @Test
    fun fillsUpToTwentyAheadButAddsAFewAtLeast() {
        assertEquals(Autoplay.MAX_AHEAD, Autoplay.batchSize(0))
        assertEquals(10, Autoplay.batchSize(10))
        assertEquals(5, Autoplay.batchSize(18))
    }

    private fun hindi(id: String) = Song(videoId = id, title = "तुम ही हो $id", artist = "", thumbnailUrl = null)
    private fun english(id: String, title: String = "Perfect $id") = Song(videoId = id, title = title, artist = "", thumbnailUrl = null)

    @Test
    fun aMoveToAnotherLanguageReplacesWhatsLinedUp() {
        val ahead = (1..6).map { hindi("h$it") }
        assertTrue(Autoplay.shouldRestyle(listOf(english("e1"), english("e2")), ahead, skipStreak = 0))
        // One song isn't a move yet, and two in the same language as the queue aren't one.
        assertFalse(Autoplay.shouldRestyle(listOf(english("e1"), hindi("x")), ahead, skipStreak = 0))
        assertFalse(Autoplay.shouldRestyle(listOf(hindi("x"), hindi("y")), ahead, skipStreak = 0))
    }

    @Test
    fun aMoveToAStyleTheQueueDoesNotCarryReplacesItToo() {
        val ahead = (1..6).map { english("e$it") }
        val slowed = listOf(english("s1", "Perfect (Slowed + Reverb)"), english("s2", "Photograph (Slowed)"))
        assertTrue(Autoplay.shouldRestyle(slowed, ahead, skipStreak = 0))
        assertFalse(Autoplay.shouldRestyle(slowed, ahead.map { english(it.videoId, it.title + " (Slowed)") }, skipStreak = 0))
    }

    @Test
    fun aRunOfSkipsReplacesItButAShortQueueIsLeft() {
        val ahead = (1..6).map { english("e$it") }
        assertTrue(Autoplay.shouldRestyle(emptyList(), ahead, skipStreak = Autoplay.SKIPS_TO_RESTYLE))
        assertFalse(Autoplay.shouldRestyle(emptyList(), ahead, skipStreak = Autoplay.SKIPS_TO_RESTYLE - 1))
        assertFalse(Autoplay.shouldRestyle(emptyList(), ahead.take(Autoplay.MIN_RESTYLE - 1), skipStreak = 5))
    }

    @Test fun readySecondaryRadioDoesNotWaitForStalledPrimary() = kotlinx.coroutines.runBlocking {
        val stalled = kotlinx.coroutines.CompletableDeferred<List<Song>>()
        val ready = kotlinx.coroutines.CompletableDeferred(listOf(song("next")))
        val result = kotlinx.coroutines.withTimeout(1_000) {
            Autoplay.readyRadios(listOf(stalled, ready), { true }, graceMs = 5)
        }
        assertEquals(listOf(emptyList(), listOf(song("next"))), result)
        assertTrue(stalled.isCancelled)
    }

    @Test fun duplicateOnlyResultDoesNotDisplaceUsableRecommendation() = kotlinx.coroutines.runBlocking {
        val duplicate = kotlinx.coroutines.CompletableDeferred(listOf(song("queued")))
        val ready = kotlinx.coroutines.CompletableDeferred(listOf(song("new")))
        val result = Autoplay.readyRadios(listOf(duplicate, ready), { it.videoId != "queued" }, graceMs = 5)
        assertEquals(listOf("new"), Autoplay.newTracks(setOf("queued"), Autoplay.blend(result, emptyList())).map { it.videoId })
    }

    @Test
    fun newTracksDropsQueuedAndRepeatedIds() {
        val radio = listOf(song("seed"), song("a"), song("b"), song("a"), song("c"))
        val added = Autoplay.newTracks(queuedIds = setOf("seed", "b"), radio = radio)
        assertEquals(listOf("a", "c"), added.map { it.videoId })
    }

    @Test
    fun seedsTakeTheLastSongThenEarlierOnesByOtherArtists() {
        val queue = listOf(by("a1", "A"), by("b1", "B"), by("c1", "C"), by("c2", "C"), by("a2", "A"))
        assertEquals(listOf("a2", "c2", "b1"), Autoplay.seeds(queue) { true }.map { it.videoId })
    }

    @Test
    fun noSeedsWhenTheLastSongHasNoRadio() {
        val queue = listOf(by("a1", "A"), by("local", "B"))
        assertTrue(Autoplay.seeds(queue) { it.videoId != "local" }.isEmpty())
    }

    @Test
    fun blendPutsSongsSeveralRadiosAgreeOnFirst() {
        val lead = listOf(by("x", "X"), by("y", "Y"), by("z", "Z"))
        val other = listOf(by("z", "Z"), by("w", "W"))
        assertEquals("z", Autoplay.blend(listOf(lead, other), emptyList()).first().videoId)
    }

    @Test
    fun blendKeepsOneRadioAsItIs() {
        val lead = listOf(by("x", "X"), by("y", "X"))
        assertEquals(lead, Autoplay.blend(listOf(lead), emptyList()))
    }

    @Test
    fun noArtistTwiceInARowWhenAnotherCanGoBetween() {
        val ranked = listOf(by("a1", "A"), by("a2", "A"), by("b1", "B"), by("a3", "A"))
        assertEquals(listOf("a1", "b1", "a2", "a3"), Autoplay.spreadArtists(ranked).map { it.videoId })
    }

    /** The asking never stops while it's needed: quick at first, then once a minute. */
    @Test fun radioKeepsBeingAskedFor() {
        assertEquals(0L, Autoplay.radioPause(0))
        assertEquals(listOf(10_000L, 20_000L, 30_000L), (1..3).map(Autoplay::radioPause))
        assertTrue((4..200).all { Autoplay.radioPause(it) == 60_000L })
    }

    /** Every radio song already queued: your own most played carry on, the queue's artists first. */
    @Test fun aSpentRadioCarriesOnFromHistory() {
        fun rec(id: String, artist: String, n: Int) = (1..n).map { com.opentune.data.history.PlayRecord(id, "t", artist, null, null, null, it.toLong()) }
        val records = rec("q1", "Arijit Singh", 9) + rec("x1", "Other", 8) + rec("a2", "Arijit Singh", 3) + rec("y1", "Someone", 5) + rec("hid", "Arijit Singh", 7)
        val queue = listOf(com.opentune.data.model.Song("q1", "t", "Arijit Singh", null))
        val out = Autoplay.fromHistory(records, queue) { it.videoId == "q1" || it.videoId == "hid" }
        assertEquals("a2", out.first().videoId)
        assertTrue(out.none { it.videoId == "q1" || it.videoId == "hid" })
        assertEquals(setOf("a2", "x1", "y1"), out.map { it.videoId }.toSet())
    }
}
