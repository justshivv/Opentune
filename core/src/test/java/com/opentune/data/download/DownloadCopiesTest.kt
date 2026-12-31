package com.opentune.data.download

import android.content.Context
import android.media.MediaMetadataRetriever
import com.opentune.data.library.LocalPlaylist
import org.robolectric.shadows.ShadowMediaMetadataRetriever
import org.robolectric.shadows.util.DataSource
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.playback.toMediaItem
import com.opentune.playback.offlineCopy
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
        // Compared as files: on Windows an address puts a slash before the drive.
        assertEquals(audio, File(item.localConfiguration!!.uri.path!!))
        assertEquals(art, File(item.mediaMetadata.artworkUri!!.path!!))
        assertEquals(Downloads.lyricsFileFor(top.videoId), Downloads.lyricsFileFor(single.videoId))
        Downloads.enqueue(context, single)
        assertEquals(mapOf(single.videoId to top.videoId), Downloads.copiesOf(listOf(single)))
        assertNull(Downloads.entryNow(single.videoId))
        Downloads.remove(context, single)
        assertNull(Downloads.entryNow(top.videoId))
        assertNull(Downloads.fileFor(single.videoId))
    }

    @Test fun exactCopiesStaySeparateAndOnlyTheSelectedOneIsRemoved() {
        Downloads.put(top.videoId) { saved(top) }
        Downloads.put(single.videoId) { saved(single) }
        Downloads.enqueueAll(context, listOf(top, single))
        assertEquals(emptyMap<String, String>(), Downloads.copiesOf(listOf(top, single)))
        Downloads.removeAll(context, listOf(single))
        assertNull(Downloads.entryNow(single.videoId))
        assertNotNull(Downloads.entryNow(top.videoId))
    }

    @Test fun albumsTellCommonTitlesAndVersionsApart() {
        fun matches(a: Song, b: Song) = downloadSelection(listOf(a), mapOf(b.videoId to saved(b))).stored.isNotEmpty()
        // The same song on a single and on its album, or with the album not known.
        assertTrue(matches(single.copy(albumName = "Lajawab 2"), top.copy(albumName = "The Album")))
        assertTrue(matches(single, top.copy(albumName = "The Album")))
        assertFalse(matches(single, top.copy(albumName = "The Album (Instrumental)")))
        assertFalse(matches(single.copy(albumName = "The Album"), top.copy(albumName = "Live at Home")))
        assertTrue(matches(single.copy(albumName = "Lajawab 2 (Remix)"), top.copy(albumName = "Lajawab 2 (Remixes)")))
        assertTrue(matches(single.copy(albumName = "Nine Lives"), top.copy(albumName = "Greatest Hits")))
        val intro = single.copy(title = "Intro")
        assertFalse(matches(intro.copy(albumName = "One"), top.copy(title = "Intro", albumName = "Two")))
        assertFalse(matches(intro, top.copy(title = "Intro")))
        assertTrue(matches(intro.copy(albumName = "One"), top.copy(title = "Intro", albumName = "One")))
    }

    // Both were asked for before they were known to be one recording.
    @Test fun removingAListTakesItsOwnUnfinishedDownloadToo() {
        Downloads.put(top.videoId) { saved(top) }
        Downloads.put(single.videoId) { saved(single).copy(state = DownloadState.QUEUED) }
        Downloads.cancelAll(context, listOf(single))
        assertNull(Downloads.entryNow(single.videoId))
        assertNotNull(Downloads.entryNow(top.videoId))
    }

    @Test fun aDownloadNotFinishedDoesNotHideAFinishedCopy() {
        for (state in listOf(DownloadState.FAILED, DownloadState.QUEUED)) {
            val entries = mapOf(single.videoId to saved(single).copy(state = state), top.videoId to saved(top))
            assertEquals(mapOf(single.videoId to top.videoId), downloadSelection(listOf(single), entries).owners)
            // With no finished copy, its own row is the one shown.
            assertEquals(setOf(single.videoId), downloadSelection(listOf(single), entries - top.videoId).owners.values.toSet())
        }
    }

    // The song the copy was made for has left the mixes; the same recording is still wanted.
    @Test fun aSmartCopyStillWantedUnderItsOtherIdIsKept() {
        val smart = saved(top).copy(smartDownload = true)
        assertEquals(listOf(top.videoId), smartDownloadSelection(listOf(single), mapOf(top.videoId to smart), 10).map { it.videoId })
        // Saved by hand under the other ID, it needs no place among the smart ones.
        assertTrue(smartDownloadSelection(listOf(single), mapOf(top.videoId to saved(top)), 10).isEmpty())
    }

    @Test fun aFailedLosslessSearchIsNotedOnTheCopyThatPlays() = runBlocking {
        val file = File(context.filesDir, "lossy.opus").apply { writeText("audio") }
        Downloads.put(top.videoId) { saved(top).copy(path = file.path) }
        withTimeout(5000) { Downloads.entry(single).first { it != null } }
        single.toMediaItem()
        Downloads.noteLosslessLookup(single.videoId, found = false)
        assertNotNull(Downloads.entryNow(top.videoId)!!.losslessMiss)
    }

    @Test fun aListKeepsItsOwnSongsAndFindsTheirCopies() {
        DownloadedLists.init(context)
        DownloadedLists.save("list", "List", "", null, listOf(single.videoId, "other-song1"), mapOf(single.videoId to top.videoId))
        DownloadedLists.noteSongs("list", "List", "", null, listOf("third-song1"))
        DownloadedLists.init(context)
        val list = DownloadedLists.get("list")!!
        assertEquals(listOf(single.videoId, "other-song1", "third-song1"), list.songIds)
        val copy = saved(top)
        assertEquals(copy, list.entryOf(single.videoId, mapOf(top.videoId to copy)))
        // Found from the song too, where what it says of itself doesn't match.
        Downloads.put(top.videoId) { copy }
        assertEquals(top.videoId, Downloads.copyOf(single.copy(title = "Another title"))?.song?.videoId)
        Downloads.put(top.videoId) { copy.copy(state = DownloadState.FAILED) }
        // Its copy removed, the song is still in the list, to download again.
        assertNull(list.entryOf(single.videoId, emptyMap()))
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

    private fun audio(name: String, ms: Long): File =
        File(context.filesDir, name).apply {
            writeText("audio")
            ShadowMediaMetadataRetriever.addMetadata(DataSource.toDataSource(path),
                MediaMetadataRetriever.METADATA_KEY_DURATION, ms.toString())
        }

    @Test fun topSongsWithoutALengthMatchesOnlyOnceTheFileSuppliesIt() = runBlocking {
        val listing = top.copy(artist = "Taimour Baig & Raffey Anwar", durationText = null)
        val file = audio("top.opus", 248_000)
        val row = saved(listing).copy(path = file.path)
        Downloads.put(listing.videoId) { row.copy(state = DownloadState.DOWNLOADING) }
        assertNull(Downloads.copyOf(single))
        val ms = Downloads.fileDuration(row.song, file)
        assertEquals(248_000L, ms)
        Downloads.put(listing.videoId) { row.copy(fileDurationMs = ms) }
        withTimeout(5000) { Downloads.entry(single).first { it?.state == DownloadState.DONE } }
        assertEquals(listing.videoId, Downloads.copyOf(single)?.song?.videoId)
        assertNull(Downloads.copyOf(single.copy(durationText = null)))
        assertNull(Downloads.copyOf(single.copy(durationText = "4:11")))
        Downloads.enqueue(context, single)
        assertNull(Downloads.entryNow(single.videoId))
        val list = LocalPlaylist("list", "Playlist", listOf(row.song, SongRef.of(single),
            SongRef.of(single.copy(videoId = "another", title = "Lajawab 2 (Live)"))))
        assertEquals(2, Downloads.playlistCounts(listOf(list)).first()["list"])
    }

    @Test fun queuedBeforeCompletionFindsAndReplacesItsOwnerWithoutRequeueing() = runBlocking {
        AppSettings.init(context)
        val queued = single.toMediaItem()
        assertNull(queued.offlineCopy())
        assertNull(Downloads.fileFor(single.videoId))
        val first = audio("first.opus", 248_000)
        Downloads.put(top.videoId) { saved(top).copy(path = first.path) }
        withTimeout(5000) { Downloads.entry(single).first { it != null } }
        assertEquals(first, Downloads.playableFile(single.videoId))
        Downloads.remove(context, top.videoId)
        assertNull(Downloads.fileFor(single.videoId))
        val replacement = top.copy(videoId = "new-owner")
        val second = audio("second.opus", 248_000)
        Downloads.put(replacement.videoId) { saved(replacement).copy(path = second.path) }
        withTimeout(5000) { Downloads.entry(single).first { it?.song?.videoId == replacement.videoId } }
        assertEquals(second, Downloads.playableFile(single.videoId))
        assertEquals(second, queued.offlineCopy()?.localConfiguration?.uri?.path?.let(::File))
    }

    @Test fun restoreBeforeIndexLoadFindsALegacyFileOnceMeasured() = runBlocking {
        AppSettings.init(context)
        single.toMediaItem()
        val file = audio("legacy.opus", 248_000)
        val old = saved(top.copy(durationText = null)).copy(path = file.path)
        File(context.filesDir, "downloads/index.json").writeText(Json.encodeToString(mapOf(top.videoId to old)))
        Downloads.init(context)
        withTimeout(5000) { Downloads.entry(single).first { it?.fileDurationMs == 248_000L } }
        assertEquals(file, Downloads.playableFile(single.videoId))
        val loaded = Downloads.entryNow(top.videoId)!!
        audio("legacy.opus", 120_000)
        Downloads.fillMissingDurations(listOf(loaded))
        assertEquals(248_000L, Downloads.entryNow(top.videoId)?.fileDurationMs)
    }

    @Test fun anUnreadableDurationAndAReplacedFileNeverBecomeFalseMatches() = runBlocking {
        val file = audio("unknown.opus", 0)
        val old = saved(top.copy(durationText = null)).copy(path = file.path)
        Downloads.put(top.videoId) { old }
        Downloads.fillMissingDurations(listOf(old))
        assertEquals(0L, Downloads.entryNow(top.videoId)?.fileDurationMs)
        assertNull(Downloads.copyOf(single))
        audio("unknown.opus", 248_000)
        Downloads.put(top.videoId) { old.copy(workId = "replacement") }
        Downloads.fillMissingDurations(listOf(old))
        assertNull(Downloads.entryNow(top.videoId)?.fileDurationMs)
    }
}
