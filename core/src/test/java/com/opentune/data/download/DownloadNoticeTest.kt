package com.opentune.data.download

import com.opentune.data.library.SongRef
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadNoticeTest {
    private fun entry(id: String, state: DownloadState, progress: Float = 0f, smart: Boolean = false) =
        id to DownloadEntry(SongRef(id, id, "Artist"), state = state, progress = progress, smartDownload = smart)

    private fun shown(vararg entries: Pair<String, DownloadEntry>) = DownloadNotice.of(mapOf(*entries), "Song")

    @Test fun saysHowFarAllOfThemAre() {
        assertEquals(DownloadNotice.Shown("Downloading", "Song", null), shown(entry("a", DownloadState.DOWNLOADING)))
        assertEquals(DownloadNotice.Shown("Downloading 40%", "Song", 40), shown(entry("a", DownloadState.DOWNLOADING, 0.4f)))
        // Two more join, so the first is a third of it now.
        val rest = arrayOf(entry("b", DownloadState.QUEUED), entry("c", DownloadState.QUEUED), entry("old", DownloadState.DONE, 1f), entry("s", DownloadState.QUEUED, smart = true))
        assertEquals(DownloadNotice.Shown("Downloading 16%", "1 of 3 · Song", 16), shown(entry("a", DownloadState.DOWNLOADING, 0.5f), *rest))
        assertEquals("2 of 3 · Song", shown(entry("a", DownloadState.DONE, 1f), *rest).text)
        // One failed: it's no longer waited for.
        assertEquals(DownloadNotice.Shown("Downloading 50%", "2 of 2 · Song", 50),
            shown(entry("a", DownloadState.DONE, 1f), entry("b", DownloadState.FAILED), entry("c", DownloadState.DOWNLOADING)))
        // All done, then another later: counted on its own.
        assertEquals(DownloadNotice.Shown("Downloading 20%", "Song", 20),
            shown(entry("a", DownloadState.DONE, 1f), entry("c", DownloadState.DONE, 1f), entry("d", DownloadState.DOWNLOADING, 0.2f)))
    }
}
