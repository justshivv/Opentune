package com.opentune.playback

import android.content.Context
import androidx.media3.common.DeviceInfo
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Turning smart shuffle off on a long list: every change to the queue sends Android all of it again, so there are few. */
@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class SmartShuffleOffTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val list = (1..400).map { Song("listsong%03d".format(it), "Song $it", "Artist", null) }
    private val picks = (1..80).map { Song("pickedso%03d".format(it), "Pick $it", "Other", null, smartShuffle = true) }

    /** The ids after smart shuffle goes off, and how often the queue changed. [before] is the order from before shuffle. */
    private fun off(before: List<Song>?, on: (Player) -> Player = { it }): Pair<List<String>, Int> {
        AppSettings.init(context)
        LibraryStore.init(context)
        val player = ExoPlayer.Builder(context).build()
        try {
            SmartShuffle.startList(list)
            SmartShuffle.setOn(true)
            // The song playing, the next one, then a pick after every fifth.
            val rest = list.drop(1).chunked(5).flatMapIndexed { i, five -> five + listOfNotNull(picks.getOrNull(i)) }
            player.setMediaItems((listOf(list[0]) + rest).map { it.toMediaItem() })
            ShuffleMemory.beforeSmart = before?.map { it.toMediaItem() }
            ShadowLooper.idleMainLooper()
            assertTrue(CarQueue.smart(player))
            var changes = 0
            player.addListener(object : Player.Listener {
                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) changes++
                }
            })
            PlayerConnection(context).toggleShuffle(on(player))
            ShadowLooper.idleMainLooper()
            assertFalse(SmartShuffle.on.value)
            assertEquals(0, player.currentMediaItemIndex)
            return (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId } to changes
        } finally {
            SingleSongPlayback.reset(null, null)
            player.release()
        }
    }

    @Test fun theAddedSongsGoTogetherAndTheRestKeepTheirOrder() {
        val (ids, changes) = off(before = null)
        assertEquals(list.map { it.videoId }, ids)
        assertTrue("the queue changed $changes times", changes <= 2)
    }

    @Test fun theOrderFromBeforeShuffleComesBackInTheSameGo() {
        val order = list.drop(1).reversed()
        val (ids, changes) = off(before = order)
        assertEquals((listOf(list[0]) + order).map { it.videoId }, ids)
        assertTrue("the queue changed $changes times", changes <= 2)
    }

    @Test fun aSpeakerIsOnlyToldOfTheSongsTakenOut() {
        val sent = mutableListOf<MediaItem>()
        val (ids, _) = off(before = null) { player ->
            object : ForwardingPlayer(player) {
                override fun getDeviceInfo() = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).build()
                override fun addMediaItems(mediaItems: List<MediaItem>) { sent += mediaItems; super.addMediaItems(mediaItems) }
            }
        }
        assertEquals(list.map { it.videoId }, ids)
        assertTrue("sent again: ${sent.size}", sent.isEmpty())
    }
}
