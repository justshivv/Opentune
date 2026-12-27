package com.opentune.data.download

import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadOrderTest {
    @Test fun unpinnedKeepsGivenOrder() {
        assertEquals(listOf("a", "b"), DownloadOrder.apply(listOf("a", "b")))
    }

    @Test fun newSongsLandOnTopOfPinned() {
        DownloadOrder.pin(listOf("b", "a"))
        assertEquals(listOf("c", "b", "a"), DownloadOrder.apply(listOf("c", "a", "b")))
    }

    @Test fun removedSongsFallOut() {
        DownloadOrder.pin(listOf("b", "a"))
        assertEquals(listOf("b"), DownloadOrder.apply(listOf("b")))
    }

    @Test fun aLongListIsPutInOrderQuickly() {
        val ids = List(20_000) { "song$it" }
        DownloadOrder.pin(ids.reversed())
        val started = System.nanoTime()
        assertEquals(ids.reversed(), DownloadOrder.apply(ids))
        // Looked up one by one in a list, this is quadratic, and it runs on the main thread.
        org.junit.Assert.assertTrue((System.nanoTime() - started) / 1_000_000 < 2_000)
    }

    @Test fun draggingLeavesHiddenOnesWhereTheyWere() {
        assertEquals(listOf("a", "x", "c", "y", "b"), DownloadOrder.merge(listOf("a", "x", "b", "y", "c"), listOf("a", "c", "b")))
    }
}
