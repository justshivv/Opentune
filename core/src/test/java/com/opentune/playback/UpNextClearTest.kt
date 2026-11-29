package com.opentune.playback

import android.app.Application
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ShuffleOrder
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Clear Up next and its Undo on a real player's queue: only the songs to come go, in play order,
 * the songs played stay for Previous, and Undo puts the same songs back where they were to play,
 * shuffled or not, keeping songs queued since.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpNextClearTest {
    private val player: ExoPlayer = ExoPlayer.Builder(RuntimeEnvironment.getApplication()).build()

    @After fun release() = player.release()

    private fun item(id: String, tier: QueueTier = QueueTier.CONTEXT) =
        Song(videoId = id, title = "Tune $id", artist = "The Placeholders", thumbnailUrl = null, queueTier = tier).toMediaItem()

    private fun queue(vararg ids: String, at: Int) {
        player.setMediaItems(ids.map { item(it) })
        player.seekTo(at, 0)
    }

    /** The whole queue's ids in the order it plays, from the first song played to the last to come. */
    private fun playOrder(): List<String> {
        val current = player.currentMediaItemIndex
        return (UpNextClear.playedBefore(player, current) + player.upcomingPlayOrder()).map { player.getMediaItemAt(it).mediaId }
    }

    private fun current() = player.currentMediaItem?.mediaId

    @Test fun inOrderOnlyTheSongsAfterTheCurrentOneGo() {
        queue("a", "b", "c", "d", "e", at = 2)
        val cleared = UpNextClear.clear(player, 2)!!
        assertEquals(listOf("d", "e"), cleared.items.map { it.mediaId })
        assertEquals(listOf("a", "b", "c"), playOrder())
        assertEquals("c", current())
        assertTrue(player.hasPreviousMediaItem())
        assertFalse(player.hasNextMediaItem())
    }

    @Test fun nothingToComeIsNothingCleared() {
        queue("a", "b", at = 1)
        assertNull(UpNextClear.clear(player, 1))
        assertEquals(listOf("a", "b"), playOrder())
    }

    @Test fun undoPutsTheSameSongsBackInTheirPlaces() {
        queue("a", "b", "c", "d", "e", at = 1)
        val cleared = UpNextClear.clear(player, 1)!!
        UpNextClear.restore(player, cleared, player.currentMediaItemIndex)
        assertEquals(listOf("a", "b", "c", "d", "e"), playOrder())
        assertEquals("b", current())
    }

    @Test fun undoKeepsSongsQueuedSinceTheClear() {
        queue("a", "b", "c", "d", at = 1)
        val cleared = UpNextClear.clear(player, 1)!!
        // Queued by hand after the clear (Play next), then AutoPlay's continuation.
        player.addMediaItem(item("mine", QueueTier.USER))
        player.addMediaItem(item("radio", QueueTier.AUTOPLAY))
        UpNextClear.restore(player, cleared, player.currentMediaItemIndex)
        assertEquals(listOf("a", "b", "mine", "c", "d", "radio"), playOrder())
    }

    @Test fun duringAMixTheSongComingInStays() {
        queue("a", "b", "c", "d", at = 0)
        // "b" is fading in: it's the song shown as playing.
        val cleared = UpNextClear.clear(player, 1)!!
        assertEquals(listOf("c", "d"), cleared.items.map { it.mediaId })
        assertEquals(listOf("a", "b"), playOrder())
        UpNextClear.restore(player, cleared, 1)
        assertEquals(listOf("a", "b", "c", "d"), playOrder())
    }

    @Test fun shuffledTheSongsAlreadyPlayedStayInTheOrderTheyPlayed() {
        queue("a", "b", "c", "d", "e", "f", at = 0)
        // The player's own shuffle (from a car or a watch): plays e, b, f, a, d, c.
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(intArrayOf(4, 1, 5, 0, 3, 2), 7L))
        player.shuffleModeEnabled = true
        player.seekTo(5, 0) // "f": e and b were played before it.
        assertEquals(listOf("e", "b", "f", "a", "d", "c"), playOrder())

        val cleared = UpNextClear.clear(player, player.currentMediaItemIndex)!!
        // Only what was still to come, as it was to play; "a" sits before "f" in the queue but hadn't played.
        assertEquals(listOf("a", "d", "c"), cleared.items.map { it.mediaId })
        assertEquals(listOf("e", "b", "f"), playOrder())
        assertEquals("f", current())
        // Previous goes back to the song played before.
        assertTrue(player.hasPreviousMediaItem())
        assertEquals("b", player.getMediaItemAt(player.previousMediaItemIndex).mediaId)
        assertFalse(player.hasNextMediaItem())
        // The songs to come were in the queue's order a, c, d, for shuffle off to put back.
        assertEquals(listOf("a", "c", "d"), cleared.queueOrder.map { it.mediaId })
        assertTrue(cleared.flattened)

        player.addMediaItem(item("mine", QueueTier.USER))
        UpNextClear.restore(player, cleared, player.currentMediaItemIndex)
        assertEquals(listOf("e", "b", "f", "mine", "a", "d", "c"), playOrder())
        assertEquals("f", current())
    }

    @Test fun shuffleTurnedOnAgainBeforeUndoStillGetsTheSameOrder() {
        queue("a", "b", "c", "d", "e", at = 1)
        val cleared = UpNextClear.clear(player, 1)!!
        player.addMediaItem(item("radio", QueueTier.AUTOPLAY))
        // Turned on from a car: plays b, radio, a, so radio and a are still to come.
        player.setShuffleOrder(ShuffleOrder.DefaultShuffleOrder(intArrayOf(1, 2, 0), 3L))
        player.shuffleModeEnabled = true
        assertEquals(listOf("b", "radio", "a"), playOrder())
        assertTrue(UpNextClear.restore(player, cleared, player.currentMediaItemIndex))
        // Laid out as it plays, shuffle handed over: the cleared songs exactly as they were,
        // ahead of what was added since.
        assertFalse(player.shuffleModeEnabled)
        assertEquals("b", current())
        assertEquals(listOf("b", "c", "d", "e", "radio", "a"), playOrder())
    }

    @Test fun restoreGoesBehindSongsQueuedByHandAndAheadOfTheRest() {
        assertEquals(0, UpNextClear.restoreAt(emptyList()))
        assertEquals(2, UpNextClear.restoreAt(listOf(item("x", QueueTier.USER), item("y", QueueTier.USER), item("z", QueueTier.AUTOPLAY))))
        assertEquals(0, UpNextClear.restoreAt(listOf(item("z", QueueTier.AUTOPLAY))))
    }
}
