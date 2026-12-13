package com.opentune.ui.wrapped

import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WrappedMusicTest {
    /** Twelve songs, the first played most; the second artist ("Beta") played most of all over four songs. */
    private val summary by lazy {
        val artistOf = mapOf("v01" to "Alpha", "v03" to "Alpha", "v02" to "Beta", "v04" to "Beta", "v05" to "Beta", "v06" to "Beta")
        val records = (1..12).flatMap { n ->
            val id = "v%02d".format(n)
            List(21 - n) { k -> com.opentune.data.history.PlayRecord(id, "Song $n", artistOf[id] ?: "Solo $n", playedAt = 1_000L + n * 100 + k, listenedMs = 180_000) }
        }
        com.opentune.data.history.Wrapped.summarize(records, sinceMs = 0, nowMs = 10_000_000)
    }

    private val pages = listOf(Slide.INTRO, Slide.MINUTES, Slide.CLOCK, Slide.TOP_ARTIST, Slide.ARTISTS, Slide.TOP_SONG, Slide.SONGS, Slide.SUMMARY)

    @Test fun eachPagePlaysItsSongAndTheRestClimbTowardTheTop() {
        val ids = WrappedTune.soundtrack(pages, summary) { true }.map { it?.videoId }
        // The artist's pages their song played most, the top song's page and the last the top song,
        // the top five the next song the artist's pages haven't played; the first pages from further down, rising.
        assertEquals(listOf("v06", "v05", "v04", "v02", "v02", "v01", "v03", "v01"), ids)
    }

    @Test fun theTopArtistsPageHasAMomentOfNumberThreeThenTwo() {
        // Beta is #1; Alpha #2 (their song v03, as v01 is the top song); the next artist, "Solo 7", #3.
        val leads = WrappedTune.teasers(pages, summary) { true }
        assertEquals(mapOf(3 to listOf("v07", "v03")), leads.mapValues { (_, l) -> l.map { it.firstOrNull()?.videoId } })
        // Not heard on the pages before it.
        val ids = WrappedTune.soundtrack(pages, summary) { true }.map { it?.videoId }
        assertTrue(ids.subList(0, 3).none { it == "v07" || it == "v03" })
        // Alpha's v03 won't play: their moment falls back to the top song, theirs too; Solo 7 has none, so carries on with it.
        assertEquals(mapOf(3 to listOf("v01", "v01")), WrappedTune.teasers(pages, summary) { it != "v07" && it != "v03" }.mapValues { (_, l) -> l.map { it.firstOrNull()?.videoId } })
        // Each moment lists what could fill it, best first: Alpha's v03, then the top song.
        assertEquals(listOf("v03", "v01"), leads.getValue(3)[1].map { it.videoId })
        // Nothing of theirs to play at all: no moments.
        assertEquals(emptyMap<Int, Any>(), WrappedTune.teasers(pages, summary) { it != "v07" && it != "v03" && it != "v01" })
    }

    @Test fun anArtistKnownOnlyForTheTopSongPlaysItRatherThanNothing() {
        // Alpha played only v01, the top song: their moment as #2 is it; #3 ("Solo 3") their own.
        val artistOf = mapOf("v01" to "Alpha", "v02" to "Beta", "v04" to "Beta", "v05" to "Beta", "v06" to "Beta")
        val records = (1..12).flatMap { n ->
            val id = "v%02d".format(n)
            List(21 - n) { k -> com.opentune.data.history.PlayRecord(id, "Song $n", artistOf[id] ?: "Solo $n", playedAt = 1_000L + n * 100 + k, listenedMs = 180_000) }
        }
        val s = com.opentune.data.history.Wrapped.summarize(records, sinceMs = 0, nowMs = 10_000_000)
        val leads = WrappedTune.teasers(pages, s) { true }
        assertEquals(mapOf(3 to listOf("v03", "v01")), leads.mapValues { (_, l) -> l.map { it.firstOrNull()?.videoId } })
    }

    @Test fun aTopArtistKnownOnlyForTheTopSongPlaysIt() {
        // Every song its own artist: the top artist is the top song's, and their pages play it.
        val records = (1..12).flatMap { n ->
            List(21 - n) { k -> com.opentune.data.history.PlayRecord("v%02d".format(n), "Song $n", "Solo $n", playedAt = 1_000L + n * 100 + k, listenedMs = 180_000) }
        }
        val s = com.opentune.data.history.Wrapped.summarize(records, sinceMs = 0, nowMs = 10_000_000)
        val ids = WrappedTune.soundtrack(pages, s) { true }.map { it?.videoId }
        assertEquals("v01", ids[3])
        assertEquals("v01", ids[4])
    }

    @Test fun theTopSongIsntHeardBeforeItsPage() {
        // Only the top song is the artist's: their pages play others.
        val ids = WrappedTune.soundtrack(pages, summary) { it != "v02" && it != "v04" && it != "v05" && it != "v06" }.map { it?.videoId }
        assertTrue(ids.subList(0, 5).none { it == "v01" })
    }

    @Test fun aSongThatCantPlayIsLeftOutAndAPageWithoutOneCarriesOn() {
        val ids = WrappedTune.soundtrack(pages, summary) { it != "v01" && it != "v05" }.map { it?.videoId }
        // The top song v02 is Beta's, so their pages play another of theirs (v04); #3 and #2's moments (v07, v03) are kept for theirs.
        assertEquals(listOf("v09", "v08", "v06", "v04", "v04", "v02", "v03", "v02"), ids)
        // Only two songs to play: the first pages carry on with what comes after them.
        val two = WrappedTune.soundtrack(pages, summary) { it == "v01" || it == "v02" }.map { it?.videoId }
        assertEquals(listOf("v02", "v02", "v02", "v02", "v02", "v01", "v02", "v01"), two)
        assertEquals(List(pages.size) { null }, WrappedTune.soundtrack(pages, summary) { false })
    }

    @Test fun aSongBeginsJustBeforeItsChorusElseAThirdIn() {
        assertEquals(58_000L, WrappedTune.startMs(200_000, listOf(90_000, 60_000)))
        // A chorus too near the end is passed over.
        assertEquals(60_000L, WrappedTune.startMs(200_000, listOf(190_000)))
        assertEquals(0L, WrappedTune.startMs(200_000, listOf(1_000)))
        assertEquals(null, WrappedTune.startMs(0, emptyList()))
    }

    @Test fun fadeRisesEvenlyFromSilenceToFull() {
        assertEquals(0f, WrappedTune.level(0f), 0f)
        assertEquals(1f, WrappedTune.level(1f), 0f)
        assertEquals(0.25f, WrappedTune.level(0.5f), 1e-6f)
        assertEquals(1f, WrappedTune.level(3f), 0f)
        assertEquals(0f, WrappedTune.level(-1f), 0f)
        var previous = -1f
        for (i in 0..20) {
            val v = WrappedTune.level(i / 20f)
            assertTrue(v > previous)
            previous = v
        }
    }

    @Test fun fadeStepsTowardItsTargetAndStopsThere() {
        assertEquals(0.5f, WrappedTune.step(0f, 1f, 1_000, 2_000), 1e-6f)
        assertEquals(1f, WrappedTune.step(0.9f, 1f, 1_000, 2_000), 0f)
        assertEquals(0.5f, WrappedTune.step(1f, 0f, 300, 600), 1e-6f)
        assertEquals(0f, WrappedTune.step(0.2f, 0f, 600, 600), 0f)
        // A fade cut short part-way carries on from where it got to.
        assertEquals(0.3f, WrappedTune.step(0.4f, 0f, 100, 1_000), 1e-6f)
        assertEquals(1f, WrappedTune.step(0f, 1f, 16, 0), 0f)
    }

    /** Forty seconds of the calm music, past every chord change and back to the first. */
    private val music: FloatArray by lazy {
        val rate = 44_100
        val out = FloatArray(rate * 40 * 2)
        CalmSynth(rate).render(out, rate * 40)
        out
    }

    @Test fun theCalmMusicStaysInRangeAndIsNeverNaN() {
        assertTrue(music.all { !it.isNaN() && it in -1f..1f })
    }

    @Test fun theCalmMusicIsSoftButHeard() {
        val rms = sqrt(music.sumOf { (it * it).toDouble() } / music.size)
        assertTrue("too quiet: $rms", rms > 0.02)
        assertTrue("too loud: $rms", rms < 0.3)
        assertTrue("peaks: ${music.maxOf { abs(it) }}", music.maxOf { abs(it) } < 0.9f)
    }

    @Test fun theCalmMusicHasNoClicks() {
        // Neighbouring samples of each channel never jump: a click is a sudden step.
        var worst = 0f
        for (i in 2 until music.size) worst = maxOf(worst, abs(music[i] - music[i - 2]))
        assertTrue("jump of $worst", worst < 0.08f)
    }

    @Test fun theCalmMusicMovesOnFromChordToChord() {
        // Each chord's stretch sounds different from the one before it.
        val rate = 44_100
        fun level(fromSec: Double) = (0 until rate).sumOf { i -> abs(music[2 * ((fromSec * rate).toInt() + i)]).toDouble() }
        val a = level(2.0)
        val b = level(11.0)
        assertTrue(abs(a - b) / maxOf(a, b) > 0.01)
    }

    @Test fun theSameStartPlaysTheSameMusic() {
        val one = FloatArray(4410 * 2).also { CalmSynth(44_100).render(it, 4410) }
        val two = FloatArray(4410 * 2).also { CalmSynth(44_100).render(it, 4410) }
        assertTrue(one.contentEquals(two))
    }
}
