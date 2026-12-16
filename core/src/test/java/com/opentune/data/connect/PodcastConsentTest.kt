package com.opentune.data.connect

import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import kotlinx.coroutines.runBlocking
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
        Podcasts.mergeShared(data.subscription(data.shows.single(), false, 105))
        assertFalse(Podcasts.isSubscribed("MPSP1"))
        assertEquals(after, Podcasts.changes.value)
    }
}
