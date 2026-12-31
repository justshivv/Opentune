package com.opentune.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import java.lang.reflect.Proxy
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SpeakerSleepTest {
    private class Speaker {
        @Volatile var song = "a"
        @Volatile var at = 0L
        @Volatile var playing = true
        val player: Player = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, m, _ ->
            when (m.name) {
                "getCurrentMediaItem" -> MediaItem.Builder().setMediaId(song).build()
                "getCurrentPosition" -> at
                "getDuration" -> 200_000L
                "getPlayWhenReady" -> playing
                "getPlaybackState" -> Player.STATE_READY
                "pause" -> { playing = false; null }
                else -> null
            }
        } as Player
    }

    @Test fun theMusicStopsAsTheSongEnds() = runBlocking {
        val s = Speaker().apply { at = 195_000 }
        val stopped = async { pauseAfterSong(s.player, everyMs = 5) { true } }
        delay(50)
        assertTrue(s.playing)
        s.at = 0; s.song = "b"
        assertTrue(stopped.await())
        assertFalse(s.playing)
    }

    @Test fun aSongSkippedByHandPassesTheTimerOn() = runBlocking {
        val s = Speaker().apply { at = 20_000 }
        val stopped = async { pauseAfterSong(s.player, everyMs = 5) { true } }
        delay(50)
        s.song = "b"; s.at = 0
        delay(50)
        assertTrue(s.playing)
        s.at = 199_000
        delay(50)
        s.song = "c"; s.at = 0
        assertTrue(stopped.await())
        assertFalse(s.playing)
    }

    @Test fun aSpeakerLetGoOfLeavesTheTimerRunning() = runBlocking {
        val s = Speaker()
        assertEquals(false, pauseAfterSong(s.player, everyMs = 5) { false })
        assertTrue(s.playing)
    }
}
