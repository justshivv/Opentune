package com.opentune.data.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.playback.toMediaItem
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DownloadCopiesTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private val top = Song("12345678901", "Lajawab 2", "Taimour Baig, Raffey Anwar", null, "4:08")
    private val single = top.copy(videoId = "abcdefghijk", artist = "Taimour Baig")
    private fun saved(song: Song) = DownloadEntry(SongRef.of(song), state = DownloadState.DONE)

    @Before fun setup() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        Downloads.init(context)
    }

    @Test fun mainArtistAndActualDurationDifferenceInEitherDirection() {
        for ((a, b) in listOf(top to single, single to top)) {
            val entries = mapOf(a.videoId to saved(a))
            for (length in listOf("4:06", "4:08", "4:10")) {
                val result = downloadSelection(listOf(b.copy(durationText = length)), entries)
                assertEquals(setOf(b.videoId), result.complete)
                assertEquals(a.videoId, result.owners[b.videoId])
            }
        }
    }

    @Test fun ambiguousOrDifferentRecordingsNeverMatch() {
        val versions = listOf("Live", "Remix", "Acoustic", "Slowed", "Sped Up", "Instrumental", "Cover", "Remaster", "Clean", "Explicit")
        val different = versions.map { single.copy(title = "Lajawab 2 ($it)") } +
            listOf(single.copy(artist = "Someone else"), single.copy(isExplicit = true), single.copy(videoId = "local:123")) +
            listOf(null, "", "0:00", "x:08", "4:11", "4:05", "3:68").map { single.copy(durationText = it) }
        for (song in different) {
            assertTrue(downloadSelection(listOf(song), mapOf(top.videoId to saved(top))).stored.isEmpty())
            assertTrue(downloadSelection(listOf(top), mapOf(song.videoId to saved(song))).stored.isEmpty())
        }
        val explicit = saved(top.copy(isExplicit = true))
        assertTrue(downloadSelection(listOf(single.copy(isExplicit = false)), mapOf(top.videoId to explicit)).stored.isEmpty())
    }

    @Test fun offlinePlaybackKeepsTheRequestedIdAndUsesTheOwnersAudioArtAndLyrics() = runBlocking {
        AppSettings.init(context)
        assertFalse(AppSettings.isOnline())
        val audio = File(context.filesDir, "song.opus").apply { writeText("audio") }
        val art = File(context.filesDir, "song.jpg").apply { writeText("cover") }
        Downloads.put(top.videoId) { saved(top).copy(path = audio.path, artPath = art.path) }
        withTimeout(5000) { Downloads.entry(single).first { it?.state == DownloadState.DONE } }
        val item = single.toMediaItem()
        assertEquals(single.videoId, item.mediaId)
        assertEquals(single.artist, item.mediaMetadata.artist.toString())
        assertEquals(audio.path, item.localConfiguration!!.uri.path)
        assertEquals(art.path, item.mediaMetadata.artworkUri!!.path)
        assertEquals(Downloads.lyricsFileFor(top.videoId), Downloads.lyricsFileFor(single.videoId))
        Downloads.enqueue(context, single)
        assertEquals(listOf(top.videoId), Downloads.ownerIds(listOf(single)))
        assertNull(Downloads.entryNow(single.videoId))
        Downloads.remove(context, single)
        assertNull(Downloads.entryNow(top.videoId))
        assertNull(Downloads.fileFor(single.videoId))
    }

    @Test fun exactCopiesStaySeparateAndOnlyTheSelectedOneIsRemoved() {
        Downloads.put(top.videoId) { saved(top) }
        Downloads.put(single.videoId) { saved(single) }
        Downloads.enqueueAll(context, listOf(top, single))
        assertEquals(listOf(top.videoId, single.videoId), Downloads.ownerIds(listOf(top, single)))
        Downloads.removeAll(context, listOf(single))
        assertNull(Downloads.entryNow(single.videoId))
        assertNotNull(Downloads.entryNow(top.videoId))
    }

    @Test fun manualSavePromotesACompletedSmartCopyWithoutSwitchingItsId() {
        Downloads.put(top.videoId) { saved(top).copy(smartDownload = true) }
        Downloads.enqueue(context, single)
        assertFalse(Downloads.entryNow(top.videoId)!!.smartDownload)
        assertNull(Downloads.entryNow(single.videoId))
        Downloads.removeAll(context, listOf(single))
        assertNull(Downloads.entryNow(top.videoId))
    }

    @Test fun aBatchWithBothIdsQueuesOneCopy() {
        Downloads.enqueueAll(context, listOf(top, single))
        assertNotNull(Downloads.entryNow(top.videoId))
        assertNull(Downloads.entryNow(single.videoId))
        assertEquals(setOf(single.videoId), Downloads.selection(listOf(single)).active)
        Downloads.cancelAll(context, listOf(single))
        assertNull(Downloads.entryNow(top.videoId))
    }
}
