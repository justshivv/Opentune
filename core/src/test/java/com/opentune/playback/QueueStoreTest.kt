package com.opentune.playback

import com.opentune.data.library.SongRef
import com.opentune.data.model.QueueTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class QueueStoreTest {

    private fun songs(n: Int) = List(n) { SongRef("id$it", "Song $it", "Artist") }

    @Test
    fun aShortQueueIsKeptWhole() {
        val saved = QueueStore.Saved(songs(50), index = 30, positionMs = 1_000)
        assertSame(saved, QueueStore.trimmed(saved, max = 200))
    }

    @Test
    fun aLongQueueKeepsTheOrderBeforeShuffleOfTheSongsItKeeps() {
        val saved = QueueStore.Saved(songs(500), index = 300, positionMs = 0, shuffle = true, mixed = true, order = List(500) { "id${499 - it}" })
        val kept = QueueStore.trimmed(saved, max = 200)
        assertEquals(kept.songs.map { it.videoId }.reversed(), kept.order)
    }

    @Test
    fun aLongQueueKeepsTheSongPlaying() {
        val saved = QueueStore.Saved(songs(500), index = 300, positionMs = 42_000)
        val kept = QueueStore.trimmed(saved, max = 200)
        assertEquals(200, kept.songs.size)
        // The same song, at the same place, reopens.
        assertEquals("id300", kept.songs[kept.index].videoId)
        assertEquals(42_000, kept.positionMs)
        // A few played songs before it, the rest to come.
        assertEquals("id280", kept.songs.first().videoId)
    }

    @Test
    fun nearTheStartTheQueueIsCutFromTheEnd() {
        val kept = QueueStore.trimmed(QueueStore.Saved(songs(500), index = 5, positionMs = 0), max = 200)
        assertEquals("id0", kept.songs.first().videoId)
        assertEquals(5, kept.index)
    }

    @Test
    fun nearTheEndTheLastSongsAreKept() {
        val kept = QueueStore.trimmed(QueueStore.Saved(songs(500), index = 495, positionMs = 0), max = 200)
        assertEquals("id499", kept.songs.last().videoId)
        assertEquals("id495", kept.songs[kept.index].videoId)
    }

    @Test
    fun eachSongKeepsItsPartOfTheQueue() {
        val tiers = List(500) { if (it == 301) QueueTier.USER else QueueTier.CONTEXT }
        val kept = QueueStore.trimmed(QueueStore.Saved(songs(500), index = 300, positionMs = 0, tiers = tiers), max = 200)
        assertEquals(200, kept.tiers!!.size)
        assertEquals(QueueTier.USER, kept.tiers!![kept.index + 1])
        assertEquals("id301", kept.songs[kept.index + 1].videoId)
    }

    /** Saves over [minutes] of a song playing on untouched, checked every [checkMs] as the service does. */
    private fun savesWhilePlaying(minutes: Int, checkMs: Long = 5_000L, touchedAt: Set<Long> = emptySet()): Int {
        var saves = 0
        var savedAt = -1_000_000L
        var touched = false
        var t = 0L
        while (t < minutes * 60_000L) {
            t += checkMs
            if (t in touchedAt) touched = true
            if (QueueStore.due(touched, playing = true, sinceSaveMs = t - savedAt)) {
                saves++
                touched = false
                savedAt = t
            }
        }
        return saves
    }

    @Test
    fun aSongPlayingOnSavesItsPlaceOnceAMinute() {
        // Before: every five-second check wrote the queue, 120 writes in ten minutes of music.
        assertEquals(10, savesWhilePlaying(minutes = 10))
    }

    @Test
    fun aChangeIsSavedAtTheNextCheck() {
        // A skip or a seek half a minute after the last save is saved then, not a minute later.
        assertEquals(1 + 1, savesWhilePlaying(minutes = 1, touchedAt = setOf(30_000L)))
        assertEquals(true, QueueStore.due(touched = true, playing = false, sinceSaveMs = 5_000L))
    }

    @Test
    fun aPausedQueueThatDoesNotChangeIsLeftAlone() {
        assertEquals(false, QueueStore.due(touched = false, playing = false, sinceSaveMs = 3_600_000L))
    }
}
