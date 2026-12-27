package com.opentune.data.connect

import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import kotlinx.coroutines.runBlocking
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
class PodcastConsentTest {
    // Podcasts is shared by every test in the run: it's let go of after each one.
    @After fun clear() {
        Podcasts.reset()
        java.io.File(RuntimeEnvironment.getApplication().filesDir, "podcasts.json").delete()
    }

    @Test fun incomingSyncLeavesRoomForLocalQueueAndSavedProgress() {
        Podcasts.init(RuntimeEnvironment.getApplication())
        val history = (1..Podcasts.MAX_PROGRESS).map {
            Podcasts.Progress(PodcastEpisode("past$it", "Earlier", "Show"), 40_000, 180_000, it.toLong())
        }
        Podcasts.mergeShared(PodcastBackup(progress = history))
        val first = PodcastEpisode("up-next", "Next", "Show")
        val second = first.copy(videoId = "later")
        val revision = Podcasts.changes.value
        Podcasts.starting(first)
        Podcasts.starting(second)
        Podcasts.pickedTopic("News")
        assertEquals(revision, Podcasts.changes.value)
        Podcasts.mergeShared(PodcastBackup(shows = listOf(PodcastShow("MPSP1", "Series"))))

        assertTrue(Podcasts.isEpisode(first.videoId))
        assertEquals(Podcasts.MAX_PROGRESS, Podcasts.snapshot().progress.count { it.hasProgress })
        Podcasts.savePosition(first.videoId, 50_000, 180_000)
        assertEquals(50_000L, Podcasts.resumeAt(first.videoId))
        assertTrue(Podcasts.changes.value > revision)
        assertTrue(Podcasts.isEpisode(second.videoId))
        val shared = PodcastMail.parts("phone", Podcasts.snapshot()).flatMap { it.data.progress }
        assertEquals(Podcasts.MAX_PROGRESS, shared.size)
        assertTrue(shared.any { it.episode.videoId == first.videoId })
        assertFalse(shared.any { it.episode.videoId == second.videoId })
        Podcasts.markPlayed(second.videoId, true)
        assertEquals(Podcasts.MAX_PROGRESS, Podcasts.snapshot().progress.count { it.hasProgress })
        assertTrue(Podcasts.progress.value.getValue(second.videoId).finished)
    }

    @Test fun consentIsLocalToOneConnectGroup() {
        val context = RuntimeEnvironment.getApplication()
        Connect.init(context)
        Connect.setSyncPodcasts(true)
        assertFalse(Connect.syncPodcasts.value)
        val group = Connect.ensureGroup()
        assertFalse(Connect.syncPodcasts.value)
        Connect.setSyncPodcasts(true)
        Connect.init(context)
        assertTrue(Connect.syncPodcasts.value)
        Connect.join(group)
        assertTrue(Connect.syncPodcasts.value)
        Connect.join(ConnectGroup.generate())
        assertFalse(Connect.syncPodcasts.value)
        Connect.setSyncPodcasts(true)
        Connect.leave()
        Connect.init(context)
        assertFalse(Connect.syncPodcasts.value)
    }

    @Test fun importsTriggerSharingButIncomingEventsDoNotEcho() = runBlocking {
        Podcasts.init(RuntimeEnvironment.getApplication())
        val data = PodcastBackup().subscription(PodcastShow("MPSP1", "Series"), true, 100)
        val before = Podcasts.changes.value
        Podcasts.restore(data)
        assertTrue(Podcasts.changes.value > before)
        val after = Podcasts.changes.value
        // A replay from before the import cannot undo it, but a later unfollow can.
        Podcasts.mergeShared(data.subscription(data.shows.single(), false, 105))
        assertTrue(Podcasts.isSubscribed("MPSP1"))
        assertEquals(after, Podcasts.changes.value)
        val imported = Podcasts.snapshot()
        val later = imported.followedAt.getValue("MPSP1") + 1
        Podcasts.mergeShared(imported.subscription(data.shows.single(), false, later))
        assertFalse(Podcasts.isSubscribed("MPSP1"))
        assertEquals(after, Podcasts.changes.value)
    }
}
