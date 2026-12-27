package com.opentune.data.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DuplicatesTest {
    private fun song(id: String, title: String, artist: String, duration: String? = "3:30") =
        SongRef(id, title, artist, durationText = duration)

    @Test
    fun `single and remaster group together`() {
        val groups = Duplicates.find(listOf(
            song("a", "Dance Alone", "Inna"),
            song("b", "Dance Alone (Remastered 2024)", "Inna"),
            song("c", "Other Song", "Inna"),
        ))
        assertEquals(1, groups.size)
        assertEquals(2, groups[0].songs.size)
    }

    @Test
    fun `feat credits do not split a song`() {
        val groups = Duplicates.find(listOf(
            song("a", "Ambition", "Wale feat. Meek Mill"),
            song("b", "Ambition", "Wale"),
        ))
        assertEquals(1, groups.size)
    }

    @Test
    fun `different durations stay apart`() {
        val groups = Duplicates.find(listOf(
            song("a", "Song", "Artist", "3:30"),
            song("b", "Song", "Artist", "6:10"),
        ))
        assertTrue(groups.isEmpty())
    }

    @Test
    fun `a tap changes what is kept and one copy always stays`() {
        val group = Duplicates.Group("k", listOf(
            song("bare", "Song", "Artist"),
            song("album", "Song", "Artist").copy(albumName = "Album"),
            song("none", "Song", "Artist", duration = null),
        ))
        assertEquals("album", group.keep.videoId)
        assertEquals(setOf("album", "bare"), group.toggled(setOf("album"), "bare"))
        assertEquals(setOf("bare"), group.toggled(setOf("album", "bare"), "album"))
        // The last one let go: the best of the others is kept instead.
        assertEquals(setOf("bare"), group.toggled(setOf("album"), "album"))
        assertEquals(setOf("album"), group.toggled(setOf("bare"), "bare"))
    }
}
