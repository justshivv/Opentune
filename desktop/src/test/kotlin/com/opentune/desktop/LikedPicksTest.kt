package com.opentune.desktop

import com.opentune.data.model.Song
import org.junit.Assert.assertEquals
import org.junit.Test

class LikedPicksTest {
    @Test fun countsCreditsAndFeatures() {
        fun song(title: String, artist: String) = Song(videoId = title, title = title, artist = artist, thumbnailUrl = null)
        val liked = listOf(song("a (feat. Kid Cudi)", "Travis Scott"), song("b", "Travis Scott & Kid Cudi"), song("c", "Joji, Travis Scott"))
        assertEquals(listOf("Travis Scott", "Kid Cudi", "Joji"), LikedPicks.artists(liked))
    }
}
