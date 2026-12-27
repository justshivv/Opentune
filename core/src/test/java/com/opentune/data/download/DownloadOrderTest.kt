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

    @Test fun draggingLeavesHiddenOnesWhereTheyWere() {
        assertEquals(listOf("a", "x", "c", "y", "b"), DownloadOrder.merge(listOf("a", "x", "b", "y", "c"), listOf("a", "c", "b")))
    }
}
