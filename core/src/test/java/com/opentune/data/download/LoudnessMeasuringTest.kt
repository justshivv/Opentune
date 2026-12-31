package com.opentune.data.download

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LoudnessMeasuringTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setup() {
        runCatching { WorkManager.initialize(context, Configuration.Builder().build()) }
        Downloads.init(context)
    }

    // The shared Downloads object outlives each test: what's put here goes again.
    @After fun clear() {
        listOf("measured-1", "measured-2", "measured-3").forEach { Downloads.remove(context, it) }
    }

    private fun done(id: String, measured: Boolean): DownloadEntry {
        val file = File(context.cacheDir, "$id.flac").apply { writeBytes(ByteArray(1_000)) }
        return DownloadEntry(
            SongRef.of(Song(id, "Song", "Artist", null)), state = DownloadState.DONE, path = file.path, bytes = file.length(),
            source = "Lossless", codec = "flac",
            measured = if (measured) MeasuredLoudness(-9.0, -0.5, file.length(), MeasuredLoudness.METHOD) else null,
        )
    }

    // Another caller (the song after, the background) measured the file while the playing song's
    // own job waited for the lock: it used to get false, and the figure was never applied.
    @Test fun aFigureAlreadyThereCountsAsMeasured() = runBlocking {
        Downloads.put("measured-1") { done("measured-1", measured = true) }
        assertTrue(Downloads.measureLoudness("measured-1"))
    }

    @Test fun aFigureFromAnOlderMethodOrAnotherFileDoesNot() = runBlocking {
        Downloads.put("measured-2") { done("measured-2", measured = true).let { e -> e.copy(measured = e.measured!!.copy(method = 0)) } }
        Downloads.put("measured-3") { done("measured-3", measured = true).let { e -> e.copy(measured = e.measured!!.copy(bytes = 5)) } }
        // Both need measuring again; these stand-in files don't decode, so nothing is kept.
        assertFalse(Downloads.measureLoudness("measured-2"))
        assertFalse(Downloads.measureLoudness("measured-3"))
        assertFalse(Downloads.measureLoudness("not-downloaded"))
    }

    @Test fun backgroundMeasuringNeedsLevellingOnAndTheChargerAndNoBatterySaver() {
        assertTrue(Downloads.backgroundMeasuring(levelling = true, charging = true, saver = false, playing = false, warm = false))
        assertFalse(Downloads.backgroundMeasuring(levelling = false, charging = true, saver = false, playing = false, warm = false))
        assertFalse(Downloads.backgroundMeasuring(levelling = true, charging = false, saver = false, playing = false, warm = false))
        assertFalse(Downloads.backgroundMeasuring(levelling = true, charging = true, saver = true, playing = false, warm = false))
        // Decoding on top of playing and charging made the phone hot.
        assertFalse(Downloads.backgroundMeasuring(levelling = true, charging = true, saver = false, playing = true, warm = false))
        assertFalse(Downloads.backgroundMeasuring(levelling = true, charging = true, saver = false, playing = false, warm = true))
    }

    /** With the volume at nothing the system says no music plays; the app's own player knows better. */
    @Test fun backgroundMeasuringWaitsForTheAppsOwnPlayer() {
        assertTrue(Downloads.backgroundMeasuring(levelling = true, charging = true, saver = false, warm = false))
        com.opentune.playback.SongFirst.playing = true
        try {
            assertFalse(Downloads.backgroundMeasuring(levelling = true, charging = true, saver = false, warm = false))
        } finally {
            com.opentune.playback.SongFirst.playing = false
        }
    }

    @Test fun aRecordedSourceFlagWinsOverTheGuess() {
        val youtube = DownloadEntry(SongRef.of(Song("y", "Song", "Artist", null)))
        assertTrue(youtube.isYouTubeFile)
        assertFalse(youtube.copy(fromYouTube = false).isYouTubeFile)
        assertTrue(youtube.copy(source = "JioSaavn · 320 kbps", fromYouTube = true).isYouTubeFile)
        assertEquals(false, youtube.copy(codec = "flac").isYouTubeFile)
    }
}
