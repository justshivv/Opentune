package com.opentune.data.spotify

import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistImportCountsTest {
    private fun song(id: String) = Song(id, "Same title", "Artist", null)

    @After fun clear() {
        PlaylistImport.dismiss()
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
    }

    @Test fun repeatedIdsAreCountedOnlyOnceEvenWhenTitlesAreIdentical() {
        PlaylistImport.saveSongs("Mine", listOf(song("a"), song("b"), song("a"), song("a")))
        val progress = PlaylistImport.progress.value!!
        assertEquals(4, progress.total)
        assertEquals(4, progress.done)
        assertEquals(2, progress.saved)
        assertEquals(2, progress.duplicates)
        assertEquals(listOf("a", "b"), LibraryStore.playlist(progress.playlistId!!)!!.songs.map { it.videoId })
    }

    @Test fun sameTitleWithDifferentIdsIsNotADuplicate() {
        PlaylistImport.saveSongs("Mine", listOf(song("a"), song("b")))
        val progress = PlaylistImport.progress.value!!
        assertEquals(2, progress.saved)
        assertEquals(0, progress.duplicates)
    }

    @Test fun batchCountsAccumulateWithoutCountingMissingSongsAsDuplicates() {
        val progress = PlaylistImport.Progress("Batch", total = 6, done = 6, missed = listOf("Missing"))
            .afterSave(found = 3, added = 2)
            .afterSave(found = 2, added = 1)
        assertEquals(3, progress.saved)
        assertEquals(2, progress.duplicates)
        assertEquals(listOf("Missing"), progress.missed)
    }
}
