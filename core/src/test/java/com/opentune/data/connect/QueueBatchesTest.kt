package com.opentune.data.connect

import org.junit.Assert.assertEquals
import org.junit.Test

class QueueBatchesTest {
    private val songs = (1..250).toList()

    @Test fun addToQueueKeepsEverySongInOrder() {
        val batches = queueBatches(songs, 100, next = false)
        assertEquals(listOf(100, 100, 50), batches.map { it.size })
        assertEquals(songs, batches.flatten())
    }

    @Test fun playNextEndsInTheListsOrder() {
        // Each command puts its songs right after the one playing.
        val queue = mutableListOf<Int>()
        queueBatches(songs, 100, next = true).forEach { queue.addAll(0, it) }
        assertEquals(songs, queue)
    }
}
