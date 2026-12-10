package com.opentune.desktop

import com.opentune.data.model.Song
import org.junit.Test
import org.junit.Assert.assertEquals

class SongVersionTest {
    private val song = Song(videoId = "official001", title = "through the late night (feat. Kid Cudi)", artist = "Travis Scott", thumbnailUrl = null)
    private fun match(title: String, artist: String) = SongVersion.match(Song(videoId = "video000001", title = title, artist = artist, thumbnailUrl = null, isVideo = true), listOf(song))

    @Test fun onlyTheSameRecording() {
        assertEquals("official001", match("Travis Scott - Through The Late Night (Official Video) ft Kid Cudi", "PMA2"))
        assertEquals("official001", match("through the late night", "Travis Scott"))
        assertEquals(null, match("through the late night (slowed + reverb)", "Travis Scott"))
        assertEquals(null, match("Travis Scott - Through The Late Night (Official Live Video)", "Travis Scott"))
        assertEquals(null, match("through the late night", "Someone Else"))
    }
}
