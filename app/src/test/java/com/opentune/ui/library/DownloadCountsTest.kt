package com.opentune.ui.library

import com.opentune.data.download.DownloadEntry
import com.opentune.data.download.DownloadState
import com.opentune.data.library.SongRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadCountsTest {
    private fun entry(id: String, state: DownloadState, progress: Float = 0f) = id to DownloadEntry(SongRef(id, "Song $id", "Tavi Rune"), state, progress)

    @Test fun complete() {
        val counts = DownloadCounts.of(listOf("a", "b"), mapOf(entry("a", DownloadState.DONE, 1f), entry("b", DownloadState.DONE, 1f)))
        assertTrue(counts.complete)
        assertEquals(1f, counts.progress)
    }

    @Test fun partWay() {
        // Two done, one half way, one failed, one no longer in Downloads.
        val counts = DownloadCounts.of(
            listOf("a", "b", "c", "d", "e"),
            mapOf(
                entry("a", DownloadState.DONE, 1f), entry("b", DownloadState.DONE, 1f),
                entry("c", DownloadState.DOWNLOADING, 0.5f), entry("d", DownloadState.FAILED),
            ),
        )
        assertFalse(counts.complete)
        assertEquals(DownloadCounts(total = 5, done = 2, active = 1, failed = 1, progress = 0.5f), counts)
    }

    @Test fun empty() {
        val counts = DownloadCounts.of(emptyList(), emptyMap())
        assertFalse(counts.complete)
        assertEquals(0f, counts.progress)
    }
}
