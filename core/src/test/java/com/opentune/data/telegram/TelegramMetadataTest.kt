package com.opentune.data.telegram

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * How a Telegram song is named and grouped: Telegram's word first, the file's tags for the rest,
 * the file name when there's nothing else; albums by album artist in disc and track order. And
 * which files count as music the player can play.
 */
class TelegramMetadataTest {
    private val tags = TrackInfo(
        title = "First Light (Remastered)", artist = "Ada Example & Friends", album = "Dawn Tapes", albumArtist = "Ada Example",
        trackNumber = 3, discNumber = 2, year = 2019, genre = "Ambient", durationMs = 241_000,
    )

    @Test fun telegramsWordComesFirstAndTagsFillTheRest() {
        val telegram = TrackInfo(title = "First Light", artist = "Ada Example", durationMs = 240_000)
        val merged = TelegramMetadata.merge(telegram, tags, "track03.flac")
        assertEquals("First Light", merged.title)
        assertEquals("Ada Example", merged.artist)
        assertEquals(240_000, merged.durationMs)
        assertEquals("Dawn Tapes", merged.album)
        assertEquals("Ada Example", merged.albumArtist)
        assertEquals(3, merged.trackNumber)
        assertEquals(2, merged.discNumber)
        assertEquals(2019, merged.year)
        assertEquals("Ambient", merged.genre)
    }

    @Test fun tagsNameAFileTelegramSaysNothingAbout() {
        val merged = TelegramMetadata.merge(TrackInfo(title = "  ", artist = ""), tags, "track03.flac")
        assertEquals("First Light (Remastered)", merged.title)
        assertEquals("Ada Example & Friends", merged.artist)
        assertEquals(241_000, merged.durationMs)
        // No artist anywhere but the album artist: that's the artist.
        assertEquals("Ada Example", TelegramMetadata.merge(TrackInfo(), tags.copy(artist = null), "x.flac").artist)
    }

    @Test fun withNeitherTheFileNameNamesIt() {
        val named = TelegramMetadata.merge(TrackInfo(), null, "07. Ada Example - Night Bus - Live.mp3")
        assertEquals("Night Bus - Live", named.title)
        assertEquals("Ada Example", named.artist)
        assertEquals(7, named.trackNumber)
        val plain = TelegramMetadata.merge(TrackInfo(), null, "untitled_demo.ogg")
        assertEquals("untitled demo", plain.title)
        assertEquals(TelegramMetadata.UNKNOWN_ARTIST, plain.artist)
        assertNull(plain.album)
        // A number that is the whole name stays the name.
        assertEquals("1999", TelegramMetadata.merge(TrackInfo(), null, "1999.mp3").title)
    }

    @Test fun pictureInTheFileWinsOverTelegramsThumbnail() {
        assertEquals("file:///p", TelegramMetadata.art("file:///p", "file:///t"))
        assertEquals("file:///t", TelegramMetadata.art(null, "file:///t"))
        assertNull(TelegramMetadata.art(null, null))
        val track = TgTrack("u1", listOf(TgRef(1, 1)), "a.mp3", thumbArt = "file:///t", tagArt = "file:///p")
        assertEquals("file:///p", track.toSong().thumbnailUrl)
    }

    @Test fun tagNumbersAndYearsAreRead() {
        assertEquals(3, TelegramMetadata.numberOf("3/12"))
        assertEquals(1, TelegramMetadata.numberOf(" 01 "))
        assertNull(TelegramMetadata.numberOf("0"))
        assertNull(TelegramMetadata.numberOf("x"))
        assertEquals(2019, TelegramMetadata.yearOf("2019-05-01T00:00:00Z"))
        assertNull(TelegramMetadata.yearOf("someday"))
    }

    @Test fun albumsAndArtistsAreGroupedFromTheTags() {
        fun track(id: String, title: String, album: String?, disc: Int?, number: Int?, albumArtist: String? = "Ada Example", artist: String = "Ada Example") =
            TgTrack(id, listOf(TgRef(1, id.hashCode().toLong())), "$id.flac", telegram = TrackInfo(title = title, artist = artist),
                tags = TrackInfo(album = album, albumArtist = albumArtist, discNumber = disc, trackNumber = number, year = 2019), tagsRead = true)
        val tracks = listOf(
            track("a", "Dusk", "Dawn Tapes", 2, 1),
            track("b", "Morning", "Dawn Tapes", 1, 2),
            track("c", "Opening", "Dawn Tapes", 1, 1, artist = "Ada Example feat. Bo Sample"),
            track("d", "Single", null, null, null),
            track("e", "Other", "Field Notes", null, 1, albumArtist = null, artist = "Bo Sample"),
        )
        val albums = TelegramLibraryView.albums(tracks)
        assertEquals(listOf("Dawn Tapes", "Field Notes"), albums.map { it.title })
        assertEquals(listOf("Opening", "Morning", "Dusk"), albums[0].songs.map { it.title })
        assertEquals("Ada Example", albums[0].artist)
        assertEquals(2019, albums[0].year)
        val artists = TelegramLibraryView.artists(tracks)
        assertEquals(listOf("Ada Example", "Bo Sample"), artists.map { it.name })
        assertEquals(4, artists[0].songs.size)
        assertEquals(listOf("Dawn Tapes"), artists[0].albums.map { it.title })
        assertEquals(listOf("Dusk", "Morning"), TelegramLibraryView.search(tracks, "dawn").map { it.title }.sorted().take(2))
        assertEquals(listOf("Other"), TelegramLibraryView.search(tracks, "bo sample").filter { it.title == "Other" }.map { it.title })
    }

    @Test fun musicIsToldFromOtherFilesAndUnplayableFormatsAreSkipped() {
        val v = TelegramFormats.Verdict.entries.associateBy { it.name }
        fun judge(name: String, mime: String, audio: Boolean = false) = TelegramFormats.judge(name, mime, audio)
        assertEquals(v["PLAYABLE"], judge("a.flac", "application/octet-stream"))
        assertEquals(v["PLAYABLE"], judge("a.opus", "audio/ogg"))
        assertEquals(v["PLAYABLE"], judge("a.m4a", "audio/mp4"))
        assertEquals(v["PLAYABLE"], judge("noname", "audio/mpeg"))
        assertEquals(v["PLAYABLE"], judge("voice-free", "", audio = true))
        assertEquals(v["UNSUPPORTED"], judge("a.wv", "application/octet-stream"))
        assertEquals(v["UNSUPPORTED"], judge("a.ape", "audio/x-ape"))
        assertEquals(v["UNSUPPORTED"], judge("a.dsf", "audio/dsf"))
        assertEquals(v["UNSUPPORTED"], judge("a.bin", "audio/x-unknown-codec"))
        assertEquals(v["NOT_AUDIO"], judge("clip.mp4", "video/mp4"))
        assertEquals(v["NOT_AUDIO"], judge("notes.pdf", "application/pdf"))
        assertEquals(v["NOT_AUDIO"], judge("list.m3u8", "audio/x-mpegurl"))
        assertEquals(v["PLAYABLE"], judge("song.mp4", "audio/mp4"))
    }
}
