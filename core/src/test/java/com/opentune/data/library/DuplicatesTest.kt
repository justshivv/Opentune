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
}
