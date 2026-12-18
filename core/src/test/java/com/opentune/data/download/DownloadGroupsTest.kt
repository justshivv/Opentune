package com.opentune.data.download

import com.opentune.data.library.SongRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadGroupsTest {
    private fun entry(id: String, artist: String, album: String? = null, state: DownloadState = DownloadState.DONE) =
        DownloadEntry(SongRef(id, "Song $id", artist, albumName = album), state = state)

    @Test fun songsGoUnderTheFirstArtistTheyCredit() {
        val groups = DownloadGroups.byArtist(listOf(
            entry("1", "Arijit Singh"), entry("2", "Arijit Singh, Shreya Ghoshal"), entry("3", "The Weeknd"),
            entry("4", "Weeknd & Daft Punk"), entry("5", "Arijit Singh feat. Someone"),
        ))
        assertEquals(listOf("Arijit Singh", "The Weeknd"), groups.map { it.title })
        assertEquals(listOf(3, 2), groups.map { it.entries.size })
    }

    @Test fun aSoundtrackSungByManyStaysOneAlbum() {
        val groups = DownloadGroups.byAlbum(listOf(
            entry("1", "Arijit Singh", "Kabir Singh"), entry("2", "Sachet Tandon", "Kabir Singh"),
            entry("3", "Taylor Swift", "1989"), entry("4", "Taylor Swift", "1989"), entry("5", "Nobody", null),
        ))
        assertEquals(listOf("1989", "Kabir Singh"), groups.map { it.title })
        assertEquals("Taylor Swift", groups[0].artist)
        assertNull(groups[1].artist)
        assertEquals(4, groups.sumOf { it.entries.size })
    }

    @Test fun onlyDownloadedSongsCountAsDone() {
        val g = DownloadGroups.byArtist(listOf(entry("1", "A"), entry("2", "A", state = DownloadState.QUEUED))).single()
        assertEquals(1, g.done)
        assertEquals(g, DownloadGroups.find(listOf(g), g.key))
    }
}
