package com.opentune.data.spotify

import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaylistImportCountsTest {
    private fun song(id: String) = Song(id, "Same title", "Artist", null)
    private fun playlist(name: String, vararg titles: String) = name to suspend {
        titles.map { Spotify.Track(it, listOf("Artist"), null, 0L) }
    }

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

    @Test fun exhaustedSearchesAreSeparateFromMissesAndDuplicates() = runBlocking {
        PlaylistImport.startAll(listOf(playlist("Mine", "A", "A", "Missing", "Offline", "Recovered"))) { track ->
            var attempts = 0
            PlaylistImport.retrying(listOf(0L, 0L)) {
                attempts++
                when {
                    track.title == "Missing" -> null
                    track.title == "Offline" || (track.title == "Recovered" && attempts == 1) -> throw IOException()
                    else -> song(track.title)
                }
            }
        }!!.join()
        val p = PlaylistImport.progress.value!!
        assertNull(p.error)
        assertEquals(5, p.done)
        assertEquals(2, p.saved)
        assertEquals(1, p.duplicates)
        assertEquals(listOf("Artist – Missing"), p.missed)
        assertEquals(listOf("Artist – Offline"), p.failed)
    }

    @Test fun failedSearchInOnePlaylistDoesNotExplainMissesInAnother() = runBlocking {
        PlaylistImport.startAll(listOf(playlist("First", "Offline"), playlist("Second", "Missing"))) {
            if (it.title == "Offline") throw IOException("timeout")
            null
        }!!.join()
        val p = PlaylistImport.progress.value!!
        assertTrue(p.error.orEmpty().contains("Couldn't search YouTube Music for the songs of First: timeout"))
        assertTrue(p.error.orEmpty().contains("None of the songs of Second were found"))
        assertEquals(1, p.failed.size)
        assertEquals(1, p.missed.size)
        assertEquals(0, p.saved)
    }

    @Test fun cancellationIsNeitherAFailedSearchNorAMiss() = runBlocking {
        PlaylistImport.startAll(listOf(playlist("Mine", "A"))) { throw CancellationException() }!!.join()
        val p = PlaylistImport.progress.value!!
        assertEquals("Cancelled", p.error)
        assertTrue(p.failed.isEmpty())
        assertTrue(p.missed.isEmpty())
    }
}
