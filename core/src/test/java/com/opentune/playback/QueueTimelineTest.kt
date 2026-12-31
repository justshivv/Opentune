package com.opentune.playback

import com.opentune.data.model.QueueTier
import com.opentune.data.model.QueueTier.AUTOPLAY
import com.opentune.data.model.QueueTier.CONTEXT
import com.opentune.data.model.QueueTier.USER
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QueueTimelineTest {

    @Test
    fun playNextGoesRightAfterTheCurrentSong() {
        assertEquals(2, QueueTimeline.userInsertIndex(listOf(CONTEXT, CONTEXT, USER, CONTEXT), current = 1, next = true))
    }

    @Test
    fun addToQueueGoesAfterTheOtherHandQueuedSongs() {
        assertEquals(4, QueueTimeline.userInsertIndex(listOf(CONTEXT, CONTEXT, USER, USER, CONTEXT), current = 1, next = false))
        assertEquals(3, QueueTimeline.userInsertIndex(listOf(CONTEXT, CONTEXT, CONTEXT), current = 2, next = false))
    }

    @Test
    fun goingBackIsAPlainJump() {
        assertNull(QueueTimeline.jump(listOf(CONTEXT, USER, CONTEXT), current = 2, target = 0))
    }

    @Test
    fun skippingAheadInTheListKeepsHandQueuedSongsNext() {
        // 0 playing, 1 queued by hand, 2 and 3 the album; tap 3.
        val jump = QueueTimeline.jump(listOf(CONTEXT, USER, CONTEXT, CONTEXT), current = 0, target = 3)!!
        assertEquals(listOf(0, 2, 3, 1), jump.order)
        assertEquals(2, jump.target)
    }

    @Test
    fun aJumpPastNoHandQueuedSongsChangesNothing() {
        assertNull(QueueTimeline.jump(listOf(CONTEXT, CONTEXT, CONTEXT, USER), current = 0, target = 2))
    }

    @Test
    fun tappingAHandQueuedSongDropsTheOnesPassed() {
        val jump = QueueTimeline.jump(listOf(CONTEXT, USER, USER, USER, CONTEXT), current = 0, target = 2)!!
        assertEquals(listOf(0, 2, 3, 4), jump.order)
        assertEquals(1, jump.target)
    }

    @Test
    fun tappingAnAutoplaySongStartsAStation() {
        val jump = QueueTimeline.jump(listOf(CONTEXT, CONTEXT, USER, AUTOPLAY, AUTOPLAY, AUTOPLAY), current = 0, target = 4)!!
        assertEquals(listOf(0, 4, 2, 5), jump.order)
        assertTrue(jump.promote)
    }

    @Test
    fun playedHandQueuedSongsOnlyCountOnceTheListPlays() {
        assertEquals(listOf(1), QueueTimeline.playedUser(listOf(CONTEXT, USER, CONTEXT), current = 2))
        assertTrue(QueueTimeline.playedUser(listOf(CONTEXT, USER, USER), current = 2).isEmpty())
    }

    @Test
    fun editsReachTheOrder() {
        val tiers: List<QueueTier> = listOf(CONTEXT, USER, AUTOPLAY, AUTOPLAY, USER, AUTOPLAY)
        for (target in 1 until tiers.size) {
            val order = QueueTimeline.jump(tiers, current = 0, target = target)?.order ?: continue
            assertEquals(order, edited(tiers.size, order).first)
        }
        val mixed = listOf(7, 2, 3, 0, 9, 8, 1)
        assertEquals(mixed, edited(10, mixed).first)
    }

    @Test
    fun onlyTheStretchThatChangedIsReplaced() {
        val items = listOf("a1", "b1", "c1", "d1", "b2", "e1")
        fun swap(vararg order: String) = QueueTimeline.reordered(items, order.toList()) { it.take(1) }
        assertEquals(1 to listOf("d1", "b1", "c1"), swap("a", "d", "b", "c", "b", "e"))
        assertEquals(0 to emptyList<String>(), swap("a", "b", "c", "d", "b", "e"))
        assertEquals(null, swap("a", "b", "c", "d", "b"))
        assertEquals(null, swap("a", "b", "c", "d", "b", "x"))
    }

    @Test
    fun aJumpFarDownALongListTakesAFewSteps() {
        // One song queued by hand, then a song of the list 2000 further down.
        val passing = listOf(CONTEXT, USER) + List(2500) { CONTEXT }
        val down = QueueTimeline.jump(passing, current = 0, target = 2001)!!
        val (list, steps) = edited(passing.size, down.order)
        assertEquals(down.order, list)
        assertEquals(1, steps)
        // 2000 queued by hand, and one far down among them.
        val queued = listOf(CONTEXT) + List(2000) { USER } + List(500) { CONTEXT }
        val dropping = QueueTimeline.jump(queued, current = 0, target = 1500)!!
        val (left, removed) = edited(queued.size, dropping.order)
        assertEquals(dropping.order, left)
        assertEquals(1, removed)
    }

    /** The list after [QueueTimeline.edits], done as the player does them, and how many steps that took. */
    private fun edited(size: Int, order: List<Int>): Pair<List<Int>, Int> {
        val (removals, moves) = QueueTimeline.edits(size, order)
        val list = (0 until size).toMutableList()
        removals.forEach { list.subList(it.first, it.last + 1).clear() }
        moves.forEach { m ->
            val run = list.subList(m.from, m.from + m.count)
            val songs = run.toList()
            run.clear()
            list.addAll(m.to, songs)
        }
        return list to removals.size + moves.size
    }
}
