package com.opentune.data.podcasts

import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PodcastRestoreTest {
    @Test fun existingFileAndImportedEpisodesSurviveRestart() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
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
}
