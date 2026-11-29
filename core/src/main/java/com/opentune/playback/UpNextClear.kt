package com.opentune.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import com.opentune.data.model.QueueTier

/**
 * Clear Up next and its Undo, on the player's queue. Only the songs still to come after the one
 * shown as playing go: the songs already played stay behind it, so Previous still goes back
 * through them. Undo puts back exactly the songs taken out, in the order they were to play.
 */
internal object UpNextClear {
    /**
     * The songs one Clear Up next took out, in the order they were to play, and in the order the
     * queue held them, for shuffle off to put back afterwards.
     */
    class Cleared(val items: List<MediaItem>, val queueOrder: List<MediaItem>, val flattened: Boolean)

    /** Queue indices after [shown] in play order (shuffle order while the player's shuffle is on). */
    fun ahead(player: Player, shown: Int): List<Int> {
        val order = player.upcomingPlayOrder()
        val at = order.indexOf(shown)
        return if (at < 0) order.drop(1) else order.drop(at + 1)
    }

    /** Queue indices played before [index], oldest first, as Previous would go back through them. */
    fun playedBefore(player: Player, index: Int): List<Int> {
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return emptyList()
        val out = ArrayDeque<Int>()
        var i = index
        while (true) {
            i = timeline.getPreviousWindowIndex(i, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
            if (i == C.INDEX_UNSET || out.size >= timeline.windowCount) break
            out.addFirst(i)
        }
        return out
    }

    /**
     * Takes out the songs after [shown] (the song playing, or the one a mix is bringing in) in
     * play order. Null when there were none.
     *
     * With the player's own shuffle on, putting songs back would shuffle them in again at
     * random, so the queue is first laid out as it plays (the songs played, in the order they
     * played, then the one playing) and the player's shuffle goes off: [Cleared.flattened]
     * tells the caller to carry shuffle on its own way. Not while a mix is under way, which
     * would lose the song coming in; then only the songs to come are taken out.
     */
    fun clear(player: Player, shown: Int): Cleared? {
        val ahead = ahead(player, shown)
        if (ahead.isEmpty()) return null
        val items = ahead.map(player::getMediaItemAt)
        val queueOrder = ahead.sorted().map(player::getMediaItemAt)
        if (player.shuffleModeEnabled && shown == player.currentMediaItemIndex) {
            layOut(player, after = emptyList())
            return Cleared(items, queueOrder, flattened = true)
        }
        removeAll(player, ahead)
        return Cleared(items, queueOrder, flattened = false)
    }

    /**
     * Lays the queue out as it plays with the player's shuffle off: the songs played before the
     * current one in the order they played, the current one (which plays on), then [after].
     */
    private fun layOut(player: Player, after: List<MediaItem>) {
        val current = player.currentMediaItemIndex
        val played = playedBefore(player, current).map(player::getMediaItemAt)
        if (current + 1 < player.mediaItemCount) player.removeMediaItems(current + 1, player.mediaItemCount)
        if (current > 0) player.removeMediaItems(0, current)
        player.shuffleModeEnabled = false
        if (played.isNotEmpty()) player.addMediaItems(0, played)
        if (after.isNotEmpty()) player.addMediaItems(after)
    }

    /** Removes [indices] in as few calls as runs of neighbours allow, from the end so none shifts. */
    private fun removeAll(player: Player, indices: List<Int>) {
        val sorted = indices.sortedDescending()
        var i = 0
        while (i < sorted.size) {
            var low = sorted[i]
            val high = sorted[i]
            while (i + 1 < sorted.size && sorted[i + 1] == low - 1) { low = sorted[++i] }
            player.removeMediaItems(low, high + 1)
            i++
        }
    }

    /**
     * Where Undo puts the songs back, among [after] (the songs now after the one playing, all
     * queued since the clear): behind those queued by hand, which were asked for next, and
     * ahead of the rest (AutoPlay's, which come after the list).
     */
    fun restoreAt(after: List<MediaItem>): Int =
        after.indexOfFirst { it.queueTier != QueueTier.USER }.let { if (it < 0) after.size else it }

    /**
     * Puts [cleared]'s songs back after [shown], in the order they were to play. True when the
     * queue had to be laid out as it plays first (the player's shuffle was on again), as in
     * [clear]. With that shuffle on during a mix they can only be added for it to place.
     */
    fun restore(player: Player, cleared: Cleared, shown: Int): Boolean {
        if (cleared.items.isEmpty() || shown !in 0 until player.mediaItemCount) return false
        if (player.shuffleModeEnabled) {
            if (shown != player.currentMediaItemIndex) { player.addMediaItems(cleared.items); return false }
            val after = ahead(player, shown).map(player::getMediaItemAt)
            val at = restoreAt(after)
            layOut(player, after.take(at) + cleared.items + after.drop(at))
            return true
        }
        val from = shown + 1
        val after = (from until player.mediaItemCount).map(player::getMediaItemAt)
        player.addMediaItems(from + restoreAt(after), cleared.items)
        return false
    }
}
