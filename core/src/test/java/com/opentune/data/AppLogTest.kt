package com.opentune.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLogTest {
    @Test
    fun keepsTheNewestLinesWithTheirErrors() {
        repeat(4_100) { AppLog.add('D', "Test", "line $it") }
        AppLog.add('E', "PlaybackService", "Playback error", IllegalStateException("no stream"))
        val lines = AppLog.snapshot()
        assertEquals(4_000, lines.size)
        assertTrue(lines.first().endsWith("line 101"))
        assertTrue(lines.last().contains("E PlaybackService: Playback error"))
        assertTrue(lines.last().contains("IllegalStateException: no stream"))
    }

    @Test
    fun linesFromBeforeTheAppWasClosedAreStillThere() {
        val folder = java.nio.file.Files.createTempDirectory("log").toFile()
        java.io.File(folder, "app-log.txt").writeText("12-27 14:42:00.000 W PlaybackService: Better stream stalled\n")
        AppLog.keepIn(folder)
        AppLog.add('I', "Test", "opened again https://music.example/rest/stream?u=me&t=secret-token&s=salt")
        val all = AppLog.all()
        assertEquals(2, all.size)
        assertTrue("no sign-in on the phone's storage", "secret-token" !in java.io.File(folder, "app-log.txt").readText())
        assertTrue(all.first().endsWith("Better stream stalled"))
        val noise = (1..2_000).map { "12-27 15:00:00.000 D OpenTune: TIMING something or other $it" }
        val failed = listOf("12-27 14:50:00.000 W OpenTune: failed", "    java.io.IOException: no route",
            "12-27 14:51:00.000 W RelayPool: 503", "    java.io.IOException: relay", "12-27 14:52:00.000 D PlaylistImport: no match")
        val (earlier, recent) = LogExport.split(all + failed + noise)
        assertTrue("Better stream stalled" in earlier && "TIMING" !in earlier && "no route" in earlier)
        assertTrue("relay" !in earlier && "no match" !in earlier)
        assertTrue(recent.endsWith("other 2000"))
        folder.deleteRecursively()
    }

    @Test
    fun aPrivateFeedsAddressStaysOutOfTheFile() {
        val url = "https://feeds.example/private/listener-key/episode.mp3"
        val episode = com.opentune.data.podcasts.PodcastFeeds.episodeId(url)
        val show = com.opentune.data.podcasts.PodcastFeeds.showId(url)
        assertEquals("Started pod:… from queue, rss:…: pod: morning", AppLog.clean("Started $episode from queue, $show: pod: morning"))
    }
}
