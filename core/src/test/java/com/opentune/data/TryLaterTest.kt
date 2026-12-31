package com.opentune.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TryLaterTest {
    private var now = 1_000L
    private val later = TryLater { now }
    private val minute = 60_000L

    @Test fun oneSongThatFailsWaitsLongerEachTimeAndHoldsNoOtherUp() {
        later.failed("a")
        assertFalse(later.due("a")); assertTrue(later.due("b"))
        now += minute; assertTrue(later.due("a"))
        later.failed("a"); now += minute; assertFalse(later.due("a"))
        now += minute; assertTrue(later.due("a"))
    }

    @Test fun severalInARowHoldEverythingUp() {
        later.failed("a"); later.failed("b"); assertFalse(later.allWait)
        later.failed("c"); assertTrue(later.allWait); assertFalse(later.due("d"))
        // Those under way at the time don't lengthen the wait.
        later.failed("e"); later.failed("f")
        now += minute; assertTrue(later.due("d"))
        later.failed("d"); now += minute; assertFalse(later.due("g"))
        now += minute; assertTrue(later.due("g"))
    }

    @Test fun aSuccessOrAnotherNetworkEndsTheWait() {
        listOf("a", "b", "c").forEach(later::failed)
        later.worked("x"); assertTrue(later.due("d")); assertFalse(later.due("a"))
        later.networkChanged(); assertTrue(later.due("a"))
    }

    /** The afternoon this is for: 40 songs asked for every few seconds, none answered, for nearly four hours. */
    @Test fun hoursWithoutAnAnswerCostAHandfulOfLookups() {
        var asked = 0
        repeat(230 * 6) { i ->
            val id = "s${i % 40}"
            if (later.due(id)) { asked++; later.failed(id) }
            now += 10_000
        }
        assertTrue("$asked lookups", asked in 15..40)
    }
}
