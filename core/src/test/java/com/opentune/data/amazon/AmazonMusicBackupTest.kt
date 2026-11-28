package com.opentune.data.amazon

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Amazon Music's Personal Data backup, as the archive really lays it out: the
 * files under "Your Listening Activity" and "Your Music Library", headers in
 * any order, a BOM at the top, "Not Available" for what Amazon won't say, and
 * history rows that name the song but not who sings it.
 */
class AmazonMusicBackupTest {
    private val history = "\uFEFFASIN,\"Artist ASIN\",Date,\"Device Type\",\"Listen Duration in Milliseconds\",\"Music Territory\",\"Playback from Shuffle\",\"Product Name\",\"Reason for Stopped Playback\",\"Selection Source Artist ASIN\",\"Title Set ASIN\",\"Track Length in Milliseconds\"\r\n" +
        "B001,AX1,2026-11-06T21:24:23.353Z,Android,65000,Canada,No,\"Voltes V No Uta\",userPrev,\"Not Available\",B001,189000\r\n" +
        "B002,AX2,2025-11-17T01:34:19.065Z,Android,65000,Canada,No,\"Raining Tacos\",systemStop,AX2,B002,92000\r\n" +
        "B003,AX3,2026-01-02T10:00:00.000Z,Android,1000,Canada,Yes,\"Not Available\",systemStop,AX3,B003,1\r\n" +
        // Not saved, so the library has no row for it — but its artist id is the one AX1 names.
        "B009,AX1,2026-02-02T10:00:00.000Z,Android,1000,Canada,No,\"The Theme\",systemStop,AX1,B009,0\r\n"

    private val saved = "\uFEFFASIN,\"Album ASIN\",\"Album Artist Name\",\"Album Name\",\"Artist ASIN\",\"Artist Name\",Duration,Title,\"Creation Date\",Status\r\n" +
        "B001,AL1,\"VARIOUS ARTISTS\",\"Voltes V\",AX1,\"Danny Elfman\",186,\"Voltes V No Uta\",\"2024-11-10T16:41:33.658Z\",MIGRATED_LIKE\r\n" +
        "B002,AL2,\"VARIOUS ARTISTS\",\"Tacos\",AX2,\"Parry Gripp\",92,\"Raining Tacos\",\"2025-01-10T16:41:33.658Z\",MIGRATED_LIKE\r\n" +
        "B004,AL4,\"Various\",\"Not Available\",AX4,\"Not Available\",200,\"Hey, Soul Sister\",\"2023-01-10T16:41:33.658Z\",AVAILABLE\r\n" +
        // Amazon writes some names as UTF-8 read back as Latin-1.
        "B005,AL5,\"VARIOUS ARTISTS\",\"Hits\",AX5,\"BeyoncÃ©\",240,\"SeÃ±orita\",\"2025-06-10T16:41:33.658Z\",MIGRATED_LIKE\r\n"

    private val playlists = "\uFEFF\"Number of Followers\",\"Playlist Title\",\"Track Album Name\",\"Track Artist Name\",\"Track Name\"\r\n" +
        "0,\"My Likes\",\"Hits\",\"Train\",\"Hey, Soul Sister\"\r\n" +
        "0,\"My Likes\",\"Hits\",\"Train\",\"Drops of Jupiter\"\r\n" +
        "0,\"Karaoke Night\",\"Songs\",\"Queen\",\"Bohemian Rhapsody\"\r\n" +
        "0,\"Karaoke Night\",\"Songs\",\"Queen\",\"Bohemian Rhapsody\"\r\n"

    private val metadata = "\uFEFF\"Creation Date\",Editable,Following,\"Last Updated Date\",\"Number of Followers\",\"Playlist Title\",\"Playlist Version\",Removeable,Renamable,\"Total Duration\",\"Total Tracks\",\"Track Ids\"\r\n" +
        "2024-10-20T14:08:21.589Z,Yes,No,2024-10-20T14:08:21.589Z,0,\"My Likes\",2,Yes,Yes,9689,2,\"[]\"\r\n" +
        "2024-10-20T14:08:19.653Z,Yes,No,2024-10-20T14:08:19.653Z,0,\"My Likes\",1,Yes,Yes,0,0,\"[]\"\r\n"

    private val followed = "\uFEFFASIN,\"Device Type\",\"Entity Type\",\"Last Updated Date\",\"Product Name\",Rating\r\n" +
        "B000W298F4,\"Not Available\",ARTIST,2024-10-20T14:07:59Z,\"Blake Shelton\",POSITIVE\r\n" +
        "B073PDTR38,Android,TRACK,2026-07-22T01:29:22.109Z,\"Over My Head (Better Off Dead)\",POSITIVE\r\n" +
        "B07KCLL2FT,Android,ALBUM,2026-07-22T01:29:22.109Z,\"Teen Spirit\",POSITIVE\r\n"

    private val onDemand = "\uFEFFEligibility,\"Last Updated Date\",\"Music Territory\",Title\r\n" +
        "\"Not Applicable\",\"Not Applicable\",\"Not Applicable\",NO_TITLE_FOUND\r\n" +
        "\"Not Applicable\",\"Not Applicable\",\"Not Applicable\",\"My Discovery Mix\"\r\n"

    private fun backup() = AmazonMusicBackup.build(
        mapOf(
            "listening history.csv" to history,
            "saved music.csv" to saved,
            "playlists.csv" to playlists,
            "playlist metadata.csv" to metadata,
            "followed artists and accounts.csv" to followed,
            "on-demand playlists.csv" to onDemand,
        ),
    )

    @Test fun historyKeepsItsTimesAndLengths() {
        val plays = backup().history
        assertEquals(3, plays.size) // the "Not Available" row is not a song
        val first = plays.first()
        assertEquals(Instant.parse("2026-11-06T21:24:23.353Z").toEpochMilli(), first.playedAt)
        assertEquals(65_000, first.listenedMs)
        assertEquals(189_000, first.track.durationMs)
        assertEquals("Voltes V No Uta", first.track.title)
    }

    @Test fun historyRowTakesItsSingerFromTheLibrary() {
        // Amazon's history names no artist, so Saved Music says who it is.
        assertEquals("Danny Elfman", backup().history.first().track.artist)
        assertEquals("Tacos", backup().history[1].track.album)
    }

    @Test fun historyRowTakesItsSingerFromTheArtistIdWhenTheLibraryHasNoSuchSong() {
        // "The Theme" isn't saved, but AX1 is Danny Elfman everywhere else.
        assertEquals("Danny Elfman", backup().history.last().track.artist)
        // And a row Amazon gives no length for keeps none, so it can be matched on its name alone.
        assertEquals(0, backup().history.last().track.durationMs)
    }

    @Test fun namesWrittenAsLatin1ArePutBack() {
        val beyonce = backup().saved.first { it.title == "Señorita" }
        assertEquals("Beyoncé", beyonce.artist)
        assertEquals("Señorita", AmazonMusicBackup.run { "SeÃ±orita".repaired() })
        assertEquals("Sigur Rós", AmazonMusicBackup.run { "Sigur Rós".repaired() }) // already right, left alone
    }

    @Test fun savedMusicIsOldestFirstSoLikingLeavesTheNewestOnTop() {
        assertEquals(listOf("Hey, Soul Sister", "Voltes V No Uta", "Raining Tacos", "Señorita"), backup().saved.map { it.title })
        val soul = backup().saved.first()
        assertEquals(200_000, soul.durationMs) // whole seconds in this file
        // Amazon's "Not Available" is nothing, whoever the playlist says it is.
        assertNull(soul.artist)
        assertNull(soul.album)
        assertEquals("Train", backup().playlists.first().tracks.first().artist)
    }

    @Test fun playlistsKeepAmazonOrderAndDropRepeats() {
        val lists = backup().playlists
        assertEquals(listOf("My Likes", "Karaoke Night"), lists.map { it.name })
        assertEquals(listOf("Hey, Soul Sister", "Drops of Jupiter"), lists.first().tracks.map { it.title })
        assertEquals(1, lists[1].tracks.size)
        // Versions of one playlist share its first creation date.
        assertEquals(Instant.parse("2024-10-20T14:08:19.653Z").toEpochMilli(), lists.first().createdAt)
    }

    @Test fun followsAreArtistsAndAlbumsByName() {
        val b = backup()
        assertEquals(listOf("Blake Shelton"), b.artists)
        assertEquals(listOf("Teen Spirit"), b.albums)
        assertEquals(listOf("My Discovery Mix"), b.onDemand)
    }

    @Test fun readsTheFilesWhereverTheArchivePutsThem() {
        val bytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                listOf(
                    "Your Listening Activity/Listening History.csv" to history,
                    "Your Music Library/Saved Music.csv" to saved,
                    "Additional Data/Digital.Content.Ownership/Digital.Content.Ownership.1.json" to "[{}]",
                ).forEach { (path, text) ->
                    zip.putNextEntry(ZipEntry(path))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()
        val b = AmazonMusicBackup.read(ByteArrayInputStream(bytes))
        assertEquals(3, b.history.size)
        assertEquals(4, b.saved.size)
        assertTrue(b.playlists.isEmpty())
        // Nothing personal is read, and a backup with a library isn't empty.
        assertTrue(!b.isEmpty)
    }
}
