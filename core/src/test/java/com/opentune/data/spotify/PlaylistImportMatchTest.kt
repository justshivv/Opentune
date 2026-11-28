package com.opentune.data.spotify

import com.opentune.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The names Amazon and YouTube Music give the same song: the shop's "[Explicit]"
 * label on one, none on the other, and a history row that names no artist and
 * sometimes no length either.
 */
class PlaylistImportMatchTest {
    private fun song(title: String, artist: String, duration: String) =
        Song(videoId = "v:$title:$artist", title = title, artist = artist, thumbnailUrl = null, durationText = duration)

    @Test fun theShopsLabelIsNoPartOfASongsName() {
        assertEquals(PlaylistImport.key("You're Gonna Go Far, Kid"), PlaylistImport.key("You're Gonna Go Far, Kid [Explicit]"))
        assertEquals(PlaylistImport.key("Pass the Courvoisier Part II"), PlaylistImport.key("Pass the Courvoisier Part II [Clean]"))
        assertEquals(PlaylistImport.key("Love Me"), PlaylistImport.key("Love Me (Album Version (Edited)) [feat. Drake & Future] [Clean]"))
        // A name that only looks like a label keeps every letter, accents included.
        assertEquals("sigurrós", PlaylistImport.key("Sigur Rós"))
    }

    @Test fun everythingBracketedComesOffForASecondLook() {
        assertEquals("Drop It Like It's Hot", PlaylistImport.plainTitle("Drop It Like It's Hot (Radio Edit) [feat. Pharrell Williams] [Clean]"))
        assertEquals("You're Gonna Go Far, Kid", PlaylistImport.plainTitle("You're Gonna Go Far, Kid [Explicit]"))
        assertEquals("Love Me", PlaylistImport.plainTitle("Love Me (Album Version (Edited)) [feat. Drake & Future]"))
        // A name with nothing bracketed is left as it is, so there is no second look to make.
        assertEquals("Black Hole Sun", PlaylistImport.plainTitle("Black Hole Sun"))
    }

    @Test fun aTaggedSongWithNoArtistStillFindsItselfByNameAndLength() {
        // What the run logged: Amazon's history said "[Explicit]", YouTube Music didn't.
        val track = Spotify.Track("You're Gonna Go Far, Kid [Explicit]", emptyList(), null, 178_000)
        val found = PlaylistImport.best(track, listOf(song("You're Gonna Go Far, Kid", "The Offspring", "2:58")), exactLength = true)
        assertEquals("The Offspring", found?.artist)
    }

    @Test fun aSongWithNeitherArtistNorLengthTakesTheFirstOfThatName() {
        // "Black Hole Sun" in this backup has no length and no singer to go on.
        val track = Spotify.Track("Black Hole Sun", emptyList(), null, 0)
        val found = PlaylistImport.best(
            track,
            listOf(song("Black Hole Sun", "Soundgarden", "5:19"), song("Black Hole", "Kitto", "4:03")),
            titleOnly = true,
        )
        assertEquals("Soundgarden", found?.artist)
        // A different name is a different song, however close it reads.
        assertNull(PlaylistImport.best(track, listOf(song("Black Hole", "Kitto", "4:03")), titleOnly = true))
    }
}
