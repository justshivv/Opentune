package com.opentune.data.spotify

import com.opentune.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyTest {
    @Test fun readsLinksInEveryForm() {
        val playlist = Spotify.Link(Spotify.Kind.PLAYLIST, "37i9dQZF1DXcBWIGoYBM5M")
        assertEquals(playlist, Spotify.parse("https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M?si=abc123"))
        assertEquals(playlist, Spotify.parse("Check this out https://open.spotify.com/intl-de/playlist/37i9dQZF1DXcBWIGoYBM5M"))
        assertEquals(playlist, Spotify.parse("spotify:playlist:37i9dQZF1DXcBWIGoYBM5M"))
        assertEquals(Spotify.Link(Spotify.Kind.ALBUM, "4yP0hdKOZPNshxUOjY0cZj"), Spotify.parse("https://open.spotify.com/album/4yP0hdKOZPNshxUOjY0cZj"))
        assertEquals(Spotify.Link(Spotify.Kind.TRACK, "11hcBLPtbMp4aQI6zGQLub"), Spotify.parse("https://open.spotify.com/intl-pt-BR/track/11hcBLPtbMp4aQI6zGQLub"))
        assertNull(Spotify.parse("https://music.youtube.com/watch?v=dQw4w9WgXcQ"))
        assertNull(Spotify.parse("https://open.spotify.com/artist/1Xyo4u8uXC1ZmMpatF05PJ"))
    }

    @Test fun recognisesShortLinks() {
        assertTrue(Spotify.looksLikeSpotify("https://spotify.link/AbCdEf123"))
        assertFalse(Spotify.looksLikeSpotify("https://example.com/playlist"))
    }

    @Test fun readsARealEmbedPage() {
        val html = javaClass.classLoader!!.getResource("spotify-embed-playlist.html")!!.readText()
        val c = Spotify.parseEmbed(html, Spotify.Link(Spotify.Kind.PLAYLIST, "37i9dQZF1DXcBWIGoYBM5M"))!!
        assertEquals("Today’s Top Hits", c.name)
        assertEquals("Spotify", c.subtitle)
        assertTrue(c.imageUrl!!.startsWith("https://i.scdn.co/image/"))
        assertEquals(50, c.tracks.size)
        assertEquals(Spotify.Track("Patient Zero", listOf("Taylor Swift"), null, 225_868), c.tracks.first())
        assertEquals(listOf("KAROL G", "Judeline", "rusowsky"), c.tracks[4].artists)
        assertFalse(c.maybeTruncated)
    }

    @Test fun anythingElseIsNotACollection() {
        assertNull(Spotify.parseEmbed("<html>Page not found</html>", Spotify.Link(Spotify.Kind.PLAYLIST, "x")))
    }

    @Test fun matchesTitleArtistAndLength() {
        val want = Spotify.Track("Blinding Lights", listOf("The Weeknd"), "After Hours", 200_040)
        val cover = Song("cover000001", "Blinding Lights", "Some Cover Band", null, durationText = "3:31")
        val real = Song("real0000001", "Blinding Lights", "The Weeknd", null, durationText = "3:20")
        val other = Song("other000001", "Save Your Tears", "The Weeknd", null, durationText = "3:35")
        assertEquals(real, PlaylistImport.best(want, listOf(cover, other, real)))
        assertNull(PlaylistImport.best(want, listOf(other)))
    }

    @Test fun ignoresRemasterAndFeatureTags() {
        assertEquals(PlaylistImport.key("Here Comes the Sun"), PlaylistImport.key("Here Comes The Sun - Remastered 2009"))
        assertEquals(PlaylistImport.key("Stay"), PlaylistImport.key("Stay (feat. Justin Bieber)"))
    }

    @Test fun exactLengthTurnsDownAnotherVersion() {
        val want = Spotify.Track("Blinding Lights", listOf("The Weeknd"), "After Hours", 200_040)
        val live = Song("live0000001", "Blinding Lights", "The Weeknd", null, durationText = "3:31")
        val studio = Song("real0000001", "Blinding Lights", "The Weeknd", null, durationText = "3:20")
        val unknown = Song("unkn0000001", "Blinding Lights", "The Weeknd", null)
        assertEquals(studio, PlaylistImport.best(want, listOf(live, studio), exactLength = true))
        assertNull(PlaylistImport.best(want, listOf(live, unknown), exactLength = true))
        // Without it, the title and artist are enough, as for imports.
        assertEquals(live, PlaylistImport.best(want, listOf(live), exactLength = false))
    }

    @Test fun aCoverOfTheSameTitleAndLengthIsStillAnotherAct() {
        // What the Amazon run took: a cover credited to another act, the same title
        // to the second and the same length, so only the artist says it isn't the song.
        val want = Spotify.Track("Just Give Me a Reason", listOf("P!nk", "Nate Ruess"), null, 243_000)
        val cover = Song("Duun2ozMxRw", "Just give Me a Reason", "Lunara Dara", null, durationText = "4:03")
        assertNull(PlaylistImport.best(want, listOf(cover)))
        assertNull(PlaylistImport.best(want, listOf(cover), exactLength = true))
    }

    @Test fun theSameActSpeltAnotherWayStillMatches() {
        val want = Spotify.Track("Just Give Me a Reason", listOf("P!nk", "Nate Ruess"), null, 243_000)
        val real = Song("real0000002", "Just Give Me a Reason", "Pink", null, durationText = "4:03")
        assertEquals(real, PlaylistImport.best(want, listOf(real)))
        // One of a duet's two names on the find is the same act as well.
        assertEquals("real0000002", PlaylistImport.best(want, listOf(real.copy(artist = "Nate Ruess")))?.videoId)
    }

    @Test fun aMatchKeepsEveryArtistSpotifyNames() {
        val want = Spotify.Track("I Could Be The One", listOf("Avicii", "Nicky Romero"), null, 456_000)
        val narrow = Song("narrow00001", "I Could Be The One", "Avicii", null, durationText = "7:36", artistId = "UCavicii")
        val got = PlaylistImport.best(want, listOf(narrow))
        assertEquals("Avicii, Nicky Romero", got?.artist)
        assertNull(got?.artistId)
    }

    @Test fun aVariousArtistsUploadShowsWhoSings() {
        val want = Spotify.Track("Mast Kalander", listOf("Yo Yo Honey Singh", "Mika Singh"), null, 270_000)
        val upload = Song("vaupload001", "Mast Kalander", "Various Artist", null, durationText = "4:30")
        assertEquals("Yo Yo Honey Singh, Mika Singh", PlaylistImport.best(want, listOf(upload))?.artist)
        // Someone else's song of the same name and another length is not it.
        val other = Song("other000002", "Mast Kalander", "Someone Else", null, durationText = "3:10")
        assertNull(PlaylistImport.best(want, listOf(other)))
    }
}
