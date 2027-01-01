package com.opentune.data.lossless

import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.AudioQuality
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class ExternalStreamsTest {
    @Test fun lateSaavnKeepsVerifiedFlacPreferredAndRemainsAvailableAsFallback() {
        AppSettings.init(RuntimeEnvironment.getApplication())
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.MAX, mobileQuality = AudioQuality.MAX, losslessWifiOnly = false, jioSaavnQuality = true) }
        val flac = ExternalStreams.Rendition("preferred-flac", "https://cdn.example/flac", "FLAC", true,
            System.nanoTime() / 1_000_000, mimeType = "audio/flac")
        val saavn = flac.copy(key = "late-saavn", url = "https://cdn.example/aac", lossless = false, mimeType = null, provider = "JioSaavn")
        ExternalStreams.remember("late-lossy", flac)
        ExternalStreams.remember("late-lossy", saavn, preserveLossless = true)
        assertEquals(flac, ExternalStreams.cached("late-lossy"))
        assertEquals(saavn, ExternalStreams.saavnFor("late-lossy"))
        assertEquals(saavn.url, ExternalStreams.resolve("late-lossy", saavn.key))
        // An expired FLAC must not prevent a usable fallback being cached.
        ExternalStreams.remember("expired-preferred", flac.copy(key = "stale-flac", at = flac.at - 11 * 60_000))
        ExternalStreams.remember("expired-preferred", saavn.copy(key = "fresh-saavn"), preserveLossless = true)
        assertFalse(ExternalStreams.cached("expired-preferred")!!.lossless)
    }

    @Test fun verifiedFlacReturnsImmediatelyWithoutRepeatingMaximumQualitySearch() = kotlinx.coroutines.runBlocking {
        AppSettings.init(RuntimeEnvironment.getApplication())
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.MAX, mobileQuality = AudioQuality.MAX, losslessWifiOnly = false) }
        val flac = ExternalStreams.Rendition("ready-flac", "https://cdn.example/ready", "FLAC", true,
            System.nanoTime() / 1_000_000, maximumSearch = false, mimeType = "audio/flac")
        ExternalStreams.remember("ready-song", flac)
        val result = kotlinx.coroutines.withTimeout(1_000) {
            ExternalStreams.find(com.opentune.data.model.Song(videoId = "ready-song", title = "Song", artist = "Artist", thumbnailUrl = null),
                180_000, beforePlayback = true, losslessOnly = true)
        }
        assertEquals(flac, result)
    }

    @Test fun startupCacheRejectsExpiredFailedAndDisabledRenditions() {
        AppSettings.init(RuntimeEnvironment.getApplication())
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.MAX, mobileQuality = AudioQuality.MAX, losslessWifiOnly = false, jioSaavnQuality = true) }
        val fresh = ExternalStreams.Rendition("startup-fresh", "https://cdn.example/audio", "FLAC", true, System.nanoTime() / 1_000_000)
        assertNull(ExternalStreams.cached("not-looked-up"))
        ExternalStreams.remember("startup-cache", fresh)
        assertEquals(fresh, ExternalStreams.cached("startup-cache"))
        ExternalStreams.remember("startup-expired", fresh.copy(key = "expired", at = fresh.at - 11 * 60_000))
        assertNull(ExternalStreams.cached("startup-expired"))
        ExternalStreams.failed("startup-cache")
        assertNull(ExternalStreams.cached("startup-cache"))
        ExternalStreams.remember("startup-disabled", fresh.copy(key = "disabled"))
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.HIGH, mobileQuality = AudioQuality.HIGH, losslessStreaming = false) }
        assertNull(ExternalStreams.cached("startup-disabled"))
    }

    @Test fun replacingAResultDoesNotInvalidateBytesThePlayerIsStillReading() {
        AppSettings.init(RuntimeEnvironment.getApplication())
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.MAX, mobileQuality = AudioQuality.MAX, losslessWifiOnly = false, jioSaavnQuality = true) }
        val before = ExternalStreams.Rendition("old", "https://cdn.example/old", "JioSaavn", false, System.nanoTime() / 1_000_000)
        val after = before.copy(key = "new", url = "https://cdn.example/new", lossless = true)
        ExternalStreams.remember("song", before)
        ExternalStreams.remember("song", after)
        assertEquals(before.url, ExternalStreams.resolve("song", "old"))
        assertEquals(after.url, ExternalStreams.resolve("song", "new"))
        assertNull(ExternalStreams.get("different-song", "new"))
        ExternalStreams.retryLookups()
        assertEquals(after.url, ExternalStreams.resolve("song", "new"))
        ExternalStreams.failed("song")
        assertNull(ExternalStreams.get("song", "old"))
        assertNull(ExternalStreams.get("song", "new"))
    }
    @Test fun failureOfOldStreamKeepsTheNewCandidate() {
        AppSettings.init(RuntimeEnvironment.getApplication())
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.MAX, mobileQuality = AudioQuality.MAX, losslessWifiOnly = false, jioSaavnQuality = true) }
        val old = ExternalStreams.Rendition("race-old", "https://cdn.example/old", "JioSaavn", false, System.nanoTime() / 1_000_000)
        val next = old.copy(key = "race-new", lossless = true)
        ExternalStreams.remember("race", old)
        ExternalStreams.remember("race", next)
        ExternalStreams.failed("race", old.key)
        assertNull(ExternalStreams.get("race", old.key))
        assertEquals(next, ExternalStreams.cached("race"))
        assertEquals(next.url, ExternalStreams.resolve("race", next.key))
    }

    @Test
    fun theAddOnsAnswerIsKeptWhenJioSaavnAnswersLater() {
        // The FLAC search and JioSaavn's quick lookup run side by side; the later one used to replace the other.
        ExternalStreams.report("both-answer", "Qobuz: no matching recording\nFLAC: no verified matching stream available")
        ExternalStreams.reportSaavn("both-answer", "JioSaavn: no matching 320 kbps recording (title, artists, album and duration)")
        assertEquals(
            "Qobuz: no matching recording\nFLAC: no verified matching stream available\nJioSaavn: no matching 320 kbps recording (title, artists, album and duration)",
            ExternalStreams.selectionDetail("both-answer"),
        )
        // The same JioSaavn line from the FLAC search's own ask isn't shown twice.
        ExternalStreams.report("both-answer", "FLAC: no verified matching stream available\nJioSaavn: no matching 320 kbps recording (title, artists, album and duration)")
        assertEquals(2, ExternalStreams.selectionDetail("both-answer")!!.lines().size)
    }

    @Test fun theSameAddonTrackKeepsItsKeySoTheCachedCopyIsPlayedAgain() {
        val first = ExternalStreams.keyFor("song", "addon", "track-1", "LOSSLESS")
        assertEquals(first, ExternalStreams.keyFor("song", "addon", "track-1", "LOSSLESS"))
        assertNotEquals(first, ExternalStreams.keyFor("song", "addon", "track-1", "HI_RES_LOSSLESS"))
        assertNotEquals(first, ExternalStreams.keyFor("video", "addon", "track-1", "LOSSLESS"))
        assertNotEquals(first, ExternalStreams.keyFor("song", "other", "track-1", "LOSSLESS"))
        // A file nothing identifies gets a key of its own each time.
        assertNotEquals(ExternalStreams.keyFor("song", null, null, null), ExternalStreams.keyFor("song", null, null, null))
    }

    @Test fun mobileDataPlaysNoFlacUnlessAllowed() {
        AppSettings.init(RuntimeEnvironment.getApplication())
        // Robolectric's network is mobile data.
        assertTrue(AppSettings.onMeteredNetwork())
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.MAX, mobileQuality = AudioQuality.MAX, losslessWifiOnly = true) }
        assertFalse(ExternalStreams.allowed(true))
        AppSettings.updatePlayback { it.copy(losslessWifiOnly = false) }
        assertTrue(ExternalStreams.allowed(true))
    }
    @Test fun thePhoneSpeakerPlaysNoFlacWhenAskedButHeadphonesAndDownloadsStillDo() {
        val app = RuntimeEnvironment.getApplication()
        AppSettings.init(app)
        val audio = org.robolectric.Shadows.shadowOf(app.getSystemService(android.media.AudioManager::class.java))
        audio.setOutputDevices(listOf(org.robolectric.shadows.AudioDeviceInfoBuilder.newBuilder().setType(android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER).build()))
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.MAX, mobileQuality = AudioQuality.MAX, losslessWifiOnly = false, losslessOffSpeaker = false) }
        assertTrue("off by default, the speaker still gets FLAC", ExternalStreams.allowed(true))
        AppSettings.updatePlayback { it.copy(losslessOffSpeaker = true) }
        assertTrue(AppSettings.onPhoneSpeaker())
        assertFalse(ExternalStreams.allowed(true))
        assertTrue("a download keeps its FLAC", ExternalStreams.allowed(true, playing = false))
        audio.setOutputDevices(listOf(org.robolectric.shadows.AudioDeviceInfoBuilder.newBuilder().setType(android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES).build()))
        assertFalse(AppSettings.onPhoneSpeaker())
        assertTrue(ExternalStreams.allowed(true))
        audio.setOutputDevices(listOf(org.robolectric.shadows.AudioDeviceInfoBuilder.newBuilder().setType(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP).build()))
        assertTrue("Bluetooth headphones get FLAC too", ExternalStreams.allowed(true))
    }
    @Test fun aSongAheadStartsInNormalQualityWhileTheConnectionIsTooSlowThoughItsFlacWasFound() = kotlinx.coroutines.runBlocking {
        AppSettings.init(RuntimeEnvironment.getApplication())
        AppSettings.updatePlayback { it.copy(wifiQuality = AudioQuality.MAX, mobileQuality = AudioQuality.MAX, losslessWifiOnly = false, losslessOffSpeaker = false, jioSaavnQuality = true) }
        val now = System.nanoTime() / 1_000_000
        val flac = ExternalStreams.Rendition("slow-flac", "https://example.com/flac", "FLAC", true, now)
        val saavn = ExternalStreams.Rendition("slow-saavn", "https://example.com/320", "320", false, now,
            provider = JioSaavnStreamSource.provider, kbps = 320)
        val song = com.opentune.data.model.Song("slow-song", "Title", "Artist", null)
        ExternalStreams.remember(song.videoId, saavn)
        ExternalStreams.remember(song.videoId, flac)
        assertEquals(flac, ExternalStreams.findJioSaavn(song, 200_000))
        LosslessHold.now.begin(ExternalStreams.onMobileData())
        try {
            assertEquals(saavn, ExternalStreams.findJioSaavn(song, 200_000))
        } finally { LosslessHold.now.end() }
    }
}
