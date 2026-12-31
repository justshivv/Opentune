package com.opentune.playback

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import com.opentune.data.model.Song
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A queue or a list of thousands of songs, handled without holding up the main thread. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LongQueueTest {
    private class FakePlayer : SimpleBasePlayer(Looper.getMainLooper()) {
        private var now = State.Builder().setAvailableCommands(Player.Commands.Builder().addAllCommands().build()).build()
        override fun getState() = now
        fun change(f: State.Builder.() -> Unit) { now = now.buildUpon().apply(f).build(); invalidateState() }
        fun queue(items: List<MediaItem>, at: Int) =
            change { setPlaylist(items.map { MediaItemData.Builder(it.mediaId).setMediaItem(it).build() }); setCurrentMediaItemIndex(at) }
    }

    private fun songs(ids: IntRange) = ids.map { Song("id$it", "Song $it", "Artist ${it % 7}", null) }

    @Test fun `the queue is read again only when it changes`() {
        val items = songs(0..9).map { it.toMediaItem() }
        val player = FakePlayer().apply { queue(items.subList(4, 7), 1) }
        val view = QueueView()
        val first = view.songs(player)
        assertEquals(listOf("id4", "id5", "id6"), first.map { it.videoId })
        assertEquals(listOf(2), view.upNext(player))

        // A pause or a volume step says nothing about the queue.
        player.change { setPlayWhenReady(true, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST); setVolume(.5f) }
        assertSame(first, view.songs(player))

        // The rest of the list lands behind, then in front: the songs already read are kept.
        player.queue(items.subList(4, 10), 1)
        val behind = view.songs(player)
        assertEquals((4..9).map { "id$it" }, behind.map { it.videoId })
        assertSame(first[0], behind[0])
        player.queue(items, 5)
        val whole = view.songs(player)
        assertEquals((0..9).map { "id$it" }, whole.map { it.videoId })
        assertSame(first[0], whole[4])
        assertEquals(listOf(6, 7, 8, 9), view.upNext(player))

        // The next song, a song swapped for another copy, a song moved.
        player.change { setCurrentMediaItemIndex(6) }
        assertEquals(listOf(7, 8, 9), view.upNext(player))
        val swapped = items.toMutableList().apply { this[3] = songs(3..3).single().copy(title = "Other").toMediaItem(); add(0, removeAt(8)) }
        player.queue(swapped, 6)
        assertEquals(swapped.map { it.toSong() }, view.songs(player))
        assertNotSame(whole, view.songs(player))
    }

    @Test fun `only as many songs ahead as asked for`() {
        val player = FakePlayer().apply { queue(songs(0..99).map { it.toMediaItem() }, 10) }
        assertEquals((10..99).toList(), player.upcomingPlayOrder())
        assertEquals(listOf(10, 11, 12), player.upcomingPlayOrder(3))
        player.change { setCurrentMediaItemIndex(98) }
        assertEquals(listOf(98, 99), player.upcomingPlayOrder(3))
    }

    @Test fun `a list started anywhere lands whole, in order, from a short head`() {
        for (size in listOf(1, 2, 20, 149, 150, 151, 170, 301, 3000)) for (start in listOf(0, 1, 19, 20, 21, 149, 150, 151, 299, 2500, 2999).filter { it < size }) {
            val landing = QueueLanding.of(size, start, 150)
            assertTrue(landing.head.count() <= 150 && start in landing.head)
            val queue = landing.head.toMutableList()
            // Behind and before, each in one go: every change costs a walk through the whole queue.
            assertTrue(landing.rest.size <= 2)
            for ((part, at) in landing.rest) {
                assertTrue(!part.isEmpty() && at <= queue.size)
                queue.addAll(at, part.toList())
            }
            assertEquals("$size from $start", (0 until size).toList(), queue)
        }
    }

    @Test fun `on a speaker nothing is added in front of the song playing`() {
        for (start in listOf(0, 149, 150, 2500, 2999)) {
            val landing = QueueLanding.of(3000, start, 150, frontWaits = false)
            assertTrue(landing.head.first == 0 && start in landing.head && landing.rest.none { it.at == 0 })
            assertEquals((0 until 3000).toList(), landing.head + landing.rest.flatMap { it.songs })
        }
    }

    /** [QueueEngine.spaced] as it was, asking for each key at every comparison. */
    private fun spacedBefore(ordered: List<Int>, key: (Int) -> String): List<Int> {
        val out = ArrayList<Int>(); val waiting = ArrayList<Int>()
        for (item in ordered) {
            val k = key(item)
            if (out.isNotEmpty() && key(out.last()) == k) waiting += item
            else { out += item; val next = waiting.indexOfFirst { key(it) != k }; if (next >= 0) out += waiting.removeAt(next) }
        }
        for (item in waiting) {
            val k = key(item)
            out.add((0..out.size).firstOrNull { i -> (i == 0 || key(out[i - 1]) != k) && (i == out.size || key(out[i]) != k) } ?: out.size, item)
        }
        return out
    }

    @Test fun `songs are spaced as before, each artist read once`() {
        repeat(300) { seed ->
            val r = Random(seed)
            val artists = 1 + r.nextInt(5)
            val by = List(r.nextInt(1, 60)) { if (r.nextInt(3) > 0) 0 else r.nextInt(artists) }
            var asked = 0
            val spaced = QueueEngine.spaced(by.indices.toList()) { asked++; "a${by[it]}" }
            assertEquals("$by", spacedBefore(by.indices.toList()) { "a${by[it]}" }, spaced)
            assertEquals(by.size, asked)
        }
    }
}
