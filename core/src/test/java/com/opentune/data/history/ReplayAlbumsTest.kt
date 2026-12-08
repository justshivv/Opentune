package com.opentune.data.history

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

/** Replay's top albums: each keeps one of its songs, so the Replay page can open the album from it. */
class ReplayAlbumsTest {
    private fun play(id: String, album: String?, at: Long, listened: Long = 200_000) =
        PlayRecord(id, "Song $id", "Artist $id", "https://img.test/$id", "3:20", album, playedAt = at, listenedMs = listened, artistId = "UC_$id")

    @Test fun anAlbumKeepsASongFromIt() {
        val records = listOf(play("a", "Weatherglass", 300), play("b", "Weatherglass", 200), play("c", "Low Tide", 100))
        val albums = History.replay(records, 0).topAlbums
        assertEquals(listOf("Weatherglass", "Low Tide"), albums.map { it.title })
        assertNotNull(albums.first().song)
        assertEquals("Weatherglass", albums.first().song?.albumName)
        assertEquals("c", albums[1].song?.videoId)
    }

    @Test fun keepingTheSongChangesNothingCounted() {
        val records = listOf(play("a", "Weatherglass", 300, 60_000), play("a", "Weatherglass", 200, 120_000), play("b", null, 100))
        val s = History.replay(records, 0)
        assertEquals(1, s.topAlbums.size)
        assertEquals(2, s.topAlbums.single().plays)
        assertEquals(180_000L, s.topAlbums.single().listenedMs)
        assertEquals(3, s.totalPlays)
        assertEquals(1, s.albumCount)
    }
}
