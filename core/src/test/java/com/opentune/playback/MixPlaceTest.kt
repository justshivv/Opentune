package com.opentune.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The song a mix brings in is shown at its place in the queue as the queue is now. */
class MixPlaceTest {
    private fun place(queue: List<String>, id: String, hint: Int, current: Int) =
        MixState.placeOf(id, hint, current, queue.size) { queue[it] }

    @Test fun stillWhereItWas() {
        assertEquals(3, place(listOf("a", "b", "c", "d", "e"), "d", hint = 3, current = 2))
    }

    @Test fun aPlayedSongTakenOutAboveIt() {
        // Mixing c → d (d at 3); "a" is taken out of Played: d is at 2 now, and 3 holds "e".
        assertEquals(2, place(listOf("b", "c", "d", "e"), "d", hint = 3, current = 1))
    }

    @Test fun shuffledAwayFromItsPlace() {
        // The queue after the going-out song was reordered: d followed to where it went, not "f" shown in its place.
        assertEquals(5, place(listOf("a", "b", "c", "f", "e", "d"), "d", hint = 3, current = 2))
    }

    @Test fun theNextCopyAfterTheSongGoingOut() {
        // The same song twice in the queue: the copy after the one playing, not the one already played.
        assertEquals(4, place(listOf("d", "x", "c", "y", "d"), "d", hint = 3, current = 2))
        // None after it: round from the start.
        assertEquals(0, place(listOf("d", "x", "c", "y"), "d", hint = 3, current = 2))
    }

    @Test fun goneFromTheQueue() {
        assertNull(place(listOf("a", "b", "c", "e"), "d", hint = 3, current = 2))
        assertNull(place(emptyList(), "d", hint = 0, current = 0))
    }
}
