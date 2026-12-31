package com.opentune.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import com.opentune.data.model.Song

/**
 * A player's queue as the app shows it, read again only when the queue itself has changed. The
 * player says something at every play, pause, stall, seek and volume step; reading a queue of
 * thousands of songs for each held up the main thread every time.
 */
internal class QueueView {
    private var timeline: Timeline? = null
    private var items: List<MediaItem> = emptyList()
    private var songs: List<Song> = emptyList()

    /** The queue's songs, in queue order: the same list until the queue changes. */
    fun songs(player: Player): List<Song> {
        val now = player.currentTimeline
        if (now === timeline) return songs
        val before = items
        val known = songs
        val next = (0 until player.mediaItemCount).map(player::getMediaItemAt)
        // A long list lands in parts, behind or in front of what's there: only the new part is read.
        val moved = next.size - before.size
        songs = next.mapIndexed { i, item ->
            when {
                before.getOrNull(i) === item -> known[i]
                before.getOrNull(i - moved) === item -> known[i - moved]
                else -> item.toSong()
            }
        }
        items = next
        timeline = now
        return songs
    }

    private var orderOf: Timeline? = null
    private var orderFrom = -1
    private var orderShuffled = false
    private var order: List<Int> = emptyList()

    /** The places still to play after the current song, in play order (see [upcomingPlayOrder]). */
    fun upNext(player: Player): List<Int> {
        val now = player.currentTimeline
        val from = player.currentMediaItemIndex
        val shuffled = player.shuffleModeEnabled
        if (now !== orderOf || from != orderFrom || shuffled != orderShuffled) {
            order = player.upcomingPlayOrder().drop(1)
            orderOf = now
            orderFrom = from
            orderShuffled = shuffled
        }
        return order
    }
}

/**
 * How a long list goes to the player: [head], with the song to start on in it, goes at once, and
 * [rest] follows, each part as the list's songs and where they go in the player's queue then.
 * What comes behind is one part and what comes before another: each change to the queue costs a
 * walk through all of it (the media session hands the whole queue to the system again), so 2,500
 * songs landing 150 at a time stuttered for over a second.
 * A song far down a list used to take every song before it along in the head, thousands of them
 * built and handed over on the main thread while the app stood still.
 */
internal class QueueLanding(val head: IntRange, val rest: List<Part>) {
    data class Part(val songs: IntRange, val at: Int)

    companion object {
        /** Songs before the one started on that go up with it, for Previous. */
        const val BEFORE = 20

        /**
         * [frontWaits]: whether songs can be added in front of the one playing later on. A speaker
         * can't take them there, and plays them next instead, so for one the head has them all.
         */
        fun of(size: Int, start: Int, chunk: Int, frontWaits: Boolean = true): QueueLanding {
            // As ever for a song near the top: the list's first part, whole.
            val from = if (start < chunk || !frontWaits) 0 else start - BEFORE
            val head = from until minOf(maxOf(from + chunk, start + 1), size)
            // A speaker is sent its songs over the network, a part at a time.
            val part = if (frontWaits) size else chunk
            val after = (head.last + 1 until size step part).map { Part(it until minOf(it + part, size), it - from) }
            // What comes before goes in last, to the front.
            val before = if (from > 0) listOf(Part(0 until from, 0)) else emptyList()
            return QueueLanding(head, after + before)
        }
    }
}
