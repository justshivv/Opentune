package com.opentune.data.spotify

import com.opentune.data.model.SearchFilter
import com.opentune.data.model.Song
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Songs of a Spotify playlist that one search under Spotify's own title left as not found. */
class PlaylistImportFindTest {
    private fun song(title: String, artist: String, length: String, video: Boolean = false, id: String = title + artist) =
        Song(id, title, artist, null, durationText = length, isVideo = video)

    private fun track(title: String, ms: Long, vararg artists: String) = Spotify.Track(title, artists.toList(), null, ms)

    private val longTitle = track(
        "Flower In A Hurricane (feat. Tame Impala, SZA, King Gizzard & the Lizard Wizard) [From GTAVI: Original Score]", 224_877,
        "Justice", "Tame Impala", "SZA",
    )

    @Test fun whatSpotifyHangsOnATitleComesOffForTheNextSearch() = runBlocking {
        val real = song("Flower In A Hurricane", "Justice & Tame Impala", "3:45")
        val asked = mutableListOf<String>()
        val found = PlaylistImport.findWith(longTitle) { q, _ -> asked += q; if (q == "flower in a hurricane Justice") listOf(real) else emptyList() }
        assertEquals(real.videoId, found?.videoId)
        assertEquals(2, asked.size)
    }

    @Test fun theFirstSearchIsStillEnoughWhenItFindsTheSong() = runBlocking {
        var asks = 0
        val real = song("Loser", "Tame Impala", "3:43")
        assertEquals(real, PlaylistImport.findWith(track("Loser", 223_069, "Tame Impala")) { _, _ -> asks++; listOf(real) })
        assertEquals(1, asks)
    }

    @Test fun anotherSingerIsTriedToo() = runBlocking {
        val real = song("Kesariya", "Arijit Singh", "4:28")
        val found = PlaylistImport.findWith(track("Kesariya (From \"Brahmastra\")", 268_000, "Pritam", "Arijit Singh")) { q, _ ->
            if (q.endsWith("Arijit Singh")) listOf(real) else emptyList()
        }
        assertEquals(real.videoId, found?.videoId)
    }

    @Test fun accentsAndPartNumbersAreSpeltEitherWay() {
        assertEquals("a", PlaylistImport.best(track("Déjà Vu", 215_000, "Beyoncé"), listOf(song("Deja Vu", "Beyonce", "3:35", id = "a")))?.videoId)
        assertEquals("b", PlaylistImport.best(track("Hello, Pt. 2", 200_000, "Someone"), listOf(song("Hello Part 2", "Someone", "3:20", id = "b")))?.videoId)
    }

    @Test fun aTitleInAnotherScriptNeedsTheSameSingerAndLength() {
        val want = track("A Cruel Angel's Thesis", 245_000, "Yoko Takahashi")
        val real = song("残酷な天使のテーゼ", "Yoko Takahashi", "4:06")
        assertEquals(real, PlaylistImport.closest(want, listOf(real)))
        assertNull(PlaylistImport.closest(want, listOf(real.copy(artist = "Someone Else"))))
        assertNull(PlaylistImport.closest(want, listOf(real.copy(durationText = "4:30"))))
        // Two that could be it is a guess.
        assertNull(PlaylistImport.closest(want, listOf(real, real.copy(videoId = "x", title = "魂のルフラン"))))
        // The same script and another title is simply another song.
        assertNull(PlaylistImport.closest(want, listOf(song("Soul's Refrain", "Yoko Takahashi", "4:05"))))
    }

    @Test fun aSongOnlyThereAsAVideoIsFoundUnderItsOwnName() = runBlocking {
        val want = track("Brown Munde", 267_000, "AP Dhillon", "Gurinder Gill")
        val upload = song("BROWN MUNDE - AP DHILLON | GURINDER GILL (Official Music Video)", "Run-Up Records", "4:33", video = true, id = "vid")
        var catalogue = -1
        val found = PlaylistImport.findWith(want, answered = { catalogue = it }) { _, filter -> if (filter == SearchFilter.VIDEOS) listOf(upload) else emptyList() }!!
        assertEquals("vid", found.videoId)
        assertEquals("Brown Munde", found.title)
        assertEquals("AP Dhillon, Gurinder Gill", found.artist)
        assertEquals(0, catalogue)
    }

    @Test fun otherPeoplesVideosAreTurnedDown() {
        val want = track("Brown Munde", 267_000, "AP Dhillon")
        fun v(title: String, by: String = "AP Dhillon", length: String = "4:27") = song(title, by, length, video = true)
        assertNull(PlaylistImport.bestVideo(want, listOf(v("Brown Munde (Live) - AP Dhillon"))))
        assertNull(PlaylistImport.bestVideo(want, listOf(v("AP Dhillon - Brown Munde (Karaoke)"))))
        assertNull(PlaylistImport.bestVideo(want, listOf(v("AP Dhillon Brown Munde Reaction", by = "Two Guys"))))
        assertNull(PlaylistImport.bestVideo(want, listOf(v("Brown Munde", by = "Someone Else"))))
        assertNull(PlaylistImport.bestVideo(want, listOf(v("AP Dhillon - Excuses"))))
        assertNull(PlaylistImport.bestVideo(want, listOf(v("AP Dhillon - Brown Munde (1 hour)", length = "1:00:00"))))
    }

    @Test fun aLongerTitleOfAnotherLengthOnlyStandsWhenNothingBetterComes() = runBlocking {
        val want = track("Stay", 141_000, "The Kid LAROI", "Justin Bieber")
        val other = song("Stay With Me", "The Kid LAROI", "3:20")
        val real = song("STAY", "The Kid LAROI, Justin Bieber", "2:22", id = "real")
        val found = PlaylistImport.findWith(want) { q, _ -> if (q.endsWith("Justin Bieber")) listOf(real) else listOf(other) }
        assertEquals("real", found?.videoId)
    }

    @Test fun searchesAreFewAndNeverTheSameTwice() {
        val plain = PlaylistImport.queries(track("Loser", 223_069, "Tame Impala"))
        assertEquals(listOf("Loser Tame Impala", "loser"), plain)
        assertTrue(PlaylistImport.queries(longTitle).size <= 5)
    }
}
