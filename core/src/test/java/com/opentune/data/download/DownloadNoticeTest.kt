package com.opentune.data.download

import com.opentune.data.library.SongRef
import org.junit.Assert.assertEquals
import org.junit.Test

class DownloadNoticeTest {
    private fun entry(id: String, state: DownloadState, progress: Float = 0f, smart: Boolean = false) =
        id to DownloadEntry(SongRef(id, "Song $id", "Artist"), state = state, progress = progress, smartDownload = smart, addedAt = id.first().code.toLong())

    private fun shown(vararg entries: Pair<String, DownloadEntry>) = DownloadNotice.of(mapOf(*entries), "Song")

    @Test fun saysHowFarAllOfThemAre() {
        assertEquals(DownloadNotice.Shown("Downloading", "Song a", null), shown(entry("a", DownloadState.DOWNLOADING)))
        assertEquals(DownloadNotice.Shown("Downloading 40%", "Song a", 40), shown(entry("a", DownloadState.DOWNLOADING, 0.4f)))
        // Two more join, so the first is a third of it now.
        val rest = arrayOf(entry("b", DownloadState.QUEUED), entry("c", DownloadState.QUEUED), entry("old", DownloadState.DONE, 1f), entry("s", DownloadState.QUEUED, smart = true))
        assertEquals(DownloadNotice.Shown("Downloading 16%", "1 of 3 · Song a", 16), shown(entry("a", DownloadState.DOWNLOADING, 0.5f), *rest))
        assertEquals("2 of 3 · Song b", shown(entry("a", DownloadState.DONE, 1f), *rest).text)
        // One failed: it's no longer waited for.
        assertEquals(DownloadNotice.Shown("Downloading 50%", "2 of 2 · Song c", 50),
            shown(entry("a", DownloadState.DONE, 1f), entry("b", DownloadState.FAILED), entry("c", DownloadState.DOWNLOADING)))
        // All done, then another later: counted on its own.
        assertEquals(DownloadNotice.Shown("Downloading 20%", "Song d", 20),
            shown(entry("a", DownloadState.DONE, 1f), entry("c", DownloadState.DONE, 1f), entry("d", DownloadState.DOWNLOADING, 0.2f)))
    }

    @Test fun smartDownloadsShowOnlyTheOneComingIn() {
        assertEquals(DownloadNotice.Shown("Downloading 30%", "Song b", 30),
            shown(entry("a", DownloadState.QUEUED, smart = true), entry("b", DownloadState.DOWNLOADING, 0.3f, smart = true), entry("c", DownloadState.DOWNLOADING, 0.6f, smart = true)))
        // One asked for by hand goes first, and is all that's counted.
        assertEquals("Song z", shown(entry("b", DownloadState.DOWNLOADING, 0.3f, smart = true), entry("z", DownloadState.QUEUED)).text)
    }
}
