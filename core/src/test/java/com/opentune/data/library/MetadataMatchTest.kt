package com.opentune.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class MetadataMatchTest {
    private val library = listOf(
        SongRef("a", "Dance Alone", "Inna", albumName = "Dance Alone"),
        SongRef("b", "Ambition", "Wale"),
    )

    @Test
    fun `artist dash title filename matches`() {
        val match = MetadataMatch.bestFor("Inna - Dance Alone (Official Audio).mp3", library)
        assertNotNull(match)
        assertEquals("a", match!!.song.videoId)
    }

    @Test
    fun `title only filename still matches`() {
        val match = MetadataMatch.bestFor("ambition.flac", library)
        assertNotNull(match)
        assertEquals("b", match!!.song.videoId)
    }

    @Test
    fun `a stranger stays unmatched`() {
        assertNull(MetadataMatch.bestFor("Unknown Artist - Never Heard.mp3", library))
    }
}
