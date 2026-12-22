package com.opentune.data.podcasts

import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PodcastRestoreTest {
    private val context get() = RuntimeEnvironment.getApplication()

    // Podcasts is shared by every test in the run (CarLibraryTest uses it too): it's let go of here.
    @After fun clear() {
        runBlocking { Podcasts.settled() }
        Podcasts.reset()
        File(context.filesDir, "podcasts.json").delete()
        // The empty folder a failed-write test leaves; a save may be renaming the file of that name meanwhile.
        File(context.filesDir, "podcasts.json.tmp").takeIf { it.isDirectory }?.delete()
    }

    private fun fresh() {
        runBlocking { Podcasts.settled() }
        File(context.filesDir, "podcasts.json").delete()
        Podcasts.reset()
        Podcasts.init(context)
    }

    @Test fun aFailedWriteLeavesEverythingAsItWas() = runBlocking {
        fresh()
        Podcasts.setSubscribed(PodcastShow("MPSPkept", "Kept"), true)
        // The subscription's own save goes first; then the write is made to fail.
        Podcasts.settled()
        assertTrue(File(context.filesDir, "podcasts.json.tmp").mkdirs())
        val incoming = PodcastShow(PodcastFeeds.showId("https://example.org/feed"), "Incoming")
        val failed = runCatching { Podcasts.restore(PodcastBackup(listOf(incoming))) }.isFailure
        assertTrue(failed)
        assertFalse(Podcasts.isSubscribed(incoming.browseId))
        assertTrue(Podcasts.isSubscribed("MPSPkept"))
    }

    @Test fun whatChangesDuringARestoreIsKept() = runBlocking {
        fresh()
        repeat(20) { i ->
            val restored = PodcastShow("MPSPrestored$i", "Restored $i")
            val added = PodcastShow("MPSPadded$i", "Added $i")
            coroutineScope {
                launch(Dispatchers.IO) { Podcasts.restore(PodcastBackup(listOf(restored))) }
                launch(Dispatchers.IO) { Podcasts.setSubscribed(added, true) }
            }
            assertTrue(Podcasts.isSubscribed(restored.browseId))
            assertTrue(Podcasts.isSubscribed(added.browseId))
        }
        // Once the saves settle, the file holds both too.
        Podcasts.settled()
        val onDisk = PodcastBackup.decode(Json.parseToJsonElement(File(context.filesDir, "podcasts.json").readText()))
        assertEquals(40, onDisk.shows.size)
    }

    @Test fun playingAfterMarkingUnplayedBeatsAnOlderBackup() = runBlocking {
        fresh()
        val ep = PodcastEpisode("episode-u", "One", "Show")
        Podcasts.starting(ep)
        Podcasts.savePosition(ep.videoId, 90_000, 600_000)
        Podcasts.markPlayed(ep.videoId, false)
        Thread.sleep(2)
        Podcasts.savePosition(ep.videoId, 45_000, 600_000)
        // A backup taken before the reset, with the old position.
        Podcasts.restore(PodcastBackup(progress = listOf(Podcasts.Progress(ep, 90_000, 600_000, 1))))
        assertEquals(45_000L, Podcasts.resumeAt(ep.videoId))
        assertFalse(Podcasts.progress.value.getValue(ep.videoId).markedUnplayed)
    }

    // A full history used to push out the episodes a queue had just registered, which then kept no position.
    @Test fun aFullHistoryLeavesTheQueueItsEpisodes() = runBlocking {
        fresh()
        val queued = (1..10).map { PodcastEpisode("queued$it", "Queued", "Show") }
        queued.forEach(Podcasts::starting)
        val history = (1..Podcasts.MAX_PROGRESS).map { Podcasts.Progress(PodcastEpisode("past$it", "Earlier", "Show"), 40_000, 180_000, it.toLong()) }
        Podcasts.restore(PodcastBackup(progress = history))
        queued.forEach { assertTrue(it.videoId, it.videoId in Podcasts.progress.value) }
        Podcasts.savePosition("queued1", 60_000, 600_000)
        assertEquals(60_000L, Podcasts.resumeAt("queued1"))
        // Saving a position keeps to the same caps: a full history (now with queued1 in it) and the
        // nine episodes still queued. Counted as one cap, the queue used to push out history.
        val rows = Podcasts.progress.value.values
        assertEquals(Podcasts.MAX_PROGRESS, rows.count { it.hasProgress })
        assertEquals(9, rows.count { !it.hasProgress })
    }

    @Test fun existingFileAndImportedEpisodesSurviveRestart() = runBlocking {
        Podcasts.reset()
        val file = File(context.filesDir, "podcasts.json")
        file.writeText("""{"shows":[{"browseId":"MPSP1","title":"Original"}]}""")
        Podcasts.init(context)
        val show = PodcastShow(PodcastFeeds.showId("https://example.org/feed"), "Added")
        val ep = PodcastEpisode("episode", "One", show.title)
        val backup = PodcastBackup(listOf(show), listOf(Podcasts.Progress(ep, 75_000, 240_000, 101)))
        Podcasts.restore(backup)
        val onDisk = PodcastBackup.decode(Json.parseToJsonElement(file.readText()))
        assertEquals(2, onDisk.shows.size)
        assertEquals(onDisk, PodcastBackup.decode(Podcasts.exportJson()))
        Podcasts.init(context)
        assertTrue(Podcasts.isSubscribed("MPSP1"))
        assertTrue(Podcasts.isSubscribed(show.browseId))
        assertEquals(75_000L, Podcasts.resumeAt(ep.videoId))
    }

    // As an episode plays, a moved position waits to be shared; its first and its finish don't.
    @Test fun aPlayingEpisodesFirstPositionAndFinishAreSharedAtOnce() = runBlocking {
        fresh()
        val ep = PodcastEpisode("playing", "One", "Show")
        Podcasts.starting(ep)
        fun counts() = Podcasts.changes.value to Podcasts.playingChanges.value
        var (changes, playing) = counts()
        Podcasts.savePosition(ep.videoId, 60_000, 600_000, playing = true)
        assertEquals(changes + 1 to playing, counts())
        // A plain move waits; crossing the point it would resume from (back, then on) doesn't.
        changes = counts().first
        Podcasts.savePosition(ep.videoId, 90_000, 600_000, playing = true)
        assertEquals(changes to playing + 1, counts())
        playing = counts().second
        Podcasts.savePosition(ep.videoId, 20_000, 600_000, playing = true)
        assertEquals(changes + 1 to playing, counts())
        Podcasts.savePosition(ep.videoId, 40_000, 600_000, playing = true)
        assertEquals(changes + 2 to playing, counts())
        changes = counts().first
        Podcasts.savePosition(ep.videoId, 120_000, 600_000, playing = true)
        assertEquals(changes to playing + 1, counts())
        playing = counts().second
        Podcasts.savePosition(ep.videoId, 599_000, 600_000, playing = true)
        assertEquals(changes + 1 to playing, counts())
    }

    // A stop long after a pause says the same place again; a pause while still loading says
    // nothing. Neither is a newer change, nor unmarks a finished episode.
    @Test fun samePlaceOrNothingHeardChangesNothing() = runBlocking {
        fresh()
        val ep = PodcastEpisode("paused", "One", "Show")
        Podcasts.starting(ep)
        Podcasts.savePosition(ep.videoId, 600_000, 600_000)
        val row = Podcasts.progress.value.getValue(ep.videoId)
        assertTrue(row.finished)
        val changes = Podcasts.changes.value
        Podcasts.savePosition(ep.videoId, 600_000, 600_000)
        Podcasts.savePosition(ep.videoId, 0, 0)
        assertEquals(row, Podcasts.progress.value.getValue(ep.videoId))
        assertEquals(changes, Podcasts.changes.value)
    }

    // A stall saves the place as playing (shared within a minute); a pause in it says the same
    // place as a stop, and it's shared now.
    @Test fun aPauseInAStallSharesTheWaitingPlaceNow() = runBlocking {
        fresh()
        val ep = PodcastEpisode("stalled", "One", "Show")
        Podcasts.starting(ep)
        Podcasts.savePosition(ep.videoId, 60_000, 600_000)
        Podcasts.savePosition(ep.videoId, 120_000, 600_000, playing = true)
        val changes = Podcasts.changes.value
        val row = Podcasts.progress.value.getValue(ep.videoId)
        Podcasts.savePosition(ep.videoId, 120_000, 600_000)
        assertEquals(changes + 1, Podcasts.changes.value)
        assertEquals(row, Podcasts.progress.value.getValue(ep.videoId))
        Podcasts.savePosition(ep.videoId, 120_000, 600_000)
        assertEquals(changes + 1, Podcasts.changes.value)
        // Paused at 0 while loading, its length known: nothing heard, nothing saved.
        Podcasts.savePosition(ep.videoId, 0, 700_000)
        assertEquals(row, Podcasts.progress.value.getValue(ep.videoId))
        // Tapped by mistake once finished, the same: still finished.
        Podcasts.savePosition(ep.videoId, 600_000, 600_000)
        Podcasts.savePosition(ep.videoId, 0, 600_000)
        assertTrue(Podcasts.progress.value.getValue(ep.videoId).finished)
    }
}
