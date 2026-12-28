package com.opentune.playback

import android.app.Application
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.settings.AppSettings
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * The session's player with fades on: what the notification shows, when the player really
 * pauses or skips, and that the system and the service's own calls still act at once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FadingSessionPlayerTest {
    /** Just enough of a player: plays at once, three songs, every change told to its listeners. */
    private class Fake {
        var playWhenReady = true
        var volume = 1f
        var index = 0
        var pauses = 0
        var prepares = 0
        var songs = 3
        var state = Player.STATE_READY
        val listeners = mutableListOf<Player.Listener>()

        fun move(to: Int) {
            if (to == state) return
            state = to
            listeners.toList().forEach { it.onPlaybackStateChanged(to) }
        }

        fun setPlaying(on: Boolean) {
            if (on == playWhenReady) return
            playWhenReady = on
            if (!on) pauses++
            listeners.toList().forEach {
                it.onPlayWhenReadyChanged(on, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                it.onIsPlayingChanged(on)
            }
        }

        val player: ExoPlayer = java.lang.reflect.Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, m, args ->
            when (m.name) {
                "getPlayWhenReady", "isPlaying" -> playWhenReady
                "play" -> setPlaying(true)
                "pause" -> setPlaying(false)
                "setPlayWhenReady" -> setPlaying(args!![0] as Boolean)
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Float; Unit }
                "getMediaMetadata" -> androidx.media3.common.MediaMetadata.Builder().setTitle("Song").setArtist("Artist").build()
                "getMediaItemCount" -> songs
                "getCurrentMediaItemIndex" -> index
                "hasNextMediaItem" -> index < 2
                "getNextMediaItemIndex" -> if (index < 2) index + 1 else -1
                "hasPreviousMediaItem" -> index > 0
                "getPreviousMediaItemIndex" -> if (index > 0) index - 1 else -1
                "getCurrentPosition" -> 60_000L
                "getMaxSeekToPreviousPosition" -> 3_000L
                "getPlaybackState" -> state
                "stop" -> move(Player.STATE_IDLE)
                "prepare" -> { prepares++; move(Player.STATE_BUFFERING) }
                "seekToDefaultPosition", "seekTo" -> { if (args != null && args.isNotEmpty() && args[0] is Int) index = args[0] as Int; Unit }
                "seekToNext", "seekToNextMediaItem" -> { if (index < 2) index++; Unit }
                "addListener" -> { listeners += args!![0] as Player.Listener; Unit }
                "removeListener" -> { listeners -= args!![0] as Player.Listener; Unit }
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                "toString" -> "Fake"
                else -> when (m.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val fake = Fake()
    private var pressed = true
    private var canFade = true
    private var blends = false
    private lateinit var fades: TransportFades
    private lateinit var session: FadingSessionPlayer
    /** What the session was told about play/pause, last first. */
    private val told = mutableListOf<Boolean>()

    @Before fun setUp() {
        AppSettings.updatePlayback { it.copy(transportFade = true, transportFadeMs = 1_000) }
        fades = TransportFades(scope, fake.player, canFade = { canFade }, blend = { _, _, _ -> blends })
        session = FadingSessionPlayer(fake.player, fades) { pressed }
        session.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { told.add(0, playWhenReady) }
        })
    }

    @After fun tearDown() {
        fades.release()
        scope.cancel()
        AppSettings.updatePlayback { it.copy(transportFade = false, transportFadeMs = 1_000) }
    }

    private fun after(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    @Test fun pauseShowsPausedAtOnceThenFadesAndPauses() {
        session.pause()
        // The notification shows Play straight away; the song is still fading.
        assertFalse(session.playWhenReady)
        assertFalse(session.isPlaying)
        assertEquals(false, told.first())
        assertTrue(fake.playWhenReady)
        after(500)
        assertTrue(fake.volume in 0.05f..0.95f)
        assertTrue(fake.playWhenReady)
        after(700)
        assertFalse(fake.playWhenReady)
        assertEquals(1f, fake.volume, 0f)
        assertFalse(fades.active)
    }

    // Shown as stopped, a car and Android's media controls close Now playing.
    @Test fun aPlayerAtRestStaysPausedInTheSessionUntilPlay() {
        val states = mutableListOf<Int>()
        session.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) { states += playbackState }
        })
        fake.setPlaying(false)
        session.rest()
        assertEquals(Player.STATE_IDLE, fake.state)
        assertEquals(Player.STATE_READY, session.playbackState)
        assertTrue(session.atRest())
        assertFalse(session.playWhenReady)
        assertFalse(Player.STATE_IDLE in states)

        session.play()
        assertEquals(1, fake.prepares)
        assertFalse(session.atRest())
        assertTrue(fake.playWhenReady)
        assertEquals(Player.STATE_BUFFERING, session.playbackState)

        // Stopped by anything else, or for good after a rest, it's shown as stopped.
        session.stop()
        assertEquals(Player.STATE_IDLE, session.playbackState)
        fake.move(Player.STATE_READY)
        fake.setPlaying(false)
        session.rest()
        states.clear()
        session.stop()
        assertEquals(Player.STATE_IDLE, session.playbackState)
        assertEquals(listOf(Player.STATE_IDLE), states)
    }

    @Test fun aQueueClearedAtRestIsNoLongerShownAsPaused() {
        val states = mutableListOf<Int>()
        repeat(2) {
            session.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) { states += playbackState }
            })
        }
        session.rest()
        states.clear()
        fake.songs = 0
        fake.listeners.toList().forEach { it.onTimelineChanged(androidx.media3.common.Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) }
        assertEquals(Player.STATE_IDLE, session.playbackState)
        // Each listener told once.
        assertEquals(listOf(Player.STATE_IDLE, Player.STATE_IDLE), states)
    }

    // Android Auto reads the session: how the song sounds goes after the artist, and changes as it does.
    @Test fun theSessionSaysHowTheSongSoundsWhenAsked() {
        var quality: String? = null
        val car = FadingSessionPlayer(fake.player, fades, described = { m -> quality?.let { CarQuality.note(m, it, "app") } ?: m }) { pressed }
        val heard = mutableListOf<String>()
        car.addListener(object : Player.Listener {
            override fun onMediaMetadataChanged(mediaMetadata: androidx.media3.common.MediaMetadata) { heard += mediaMetadata.subtitle.toString() }
        })
        assertEquals(null, car.mediaMetadata.subtitle)
        quality = "FLAC 24/96"
        car.redescribe()
        assertEquals("Artist · FLAC 24/96", car.mediaMetadata.subtitle.toString())
        assertEquals("Song", car.mediaMetadata.displayTitle.toString())
        // Scrobblers read the session too: who the artist is stays as it was.
        assertEquals("Artist", car.mediaMetadata.artist.toString())
        val icon = android.net.Uri.parse(car.mediaMetadata.extras!!.getString(androidx.car.app.mediaextensions.MetadataExtras.KEY_CONTENT_FORMAT_TINTABLE_LARGE_ICON_URI))
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(context.resources.getIdentifier(icon.lastPathSegment, "drawable", context.packageName) != 0)
        // The player's own say is passed on the same way.
        fake.listeners.toList().forEach { it.onMediaMetadataChanged(fake.player.mediaMetadata) }
        assertEquals(listOf("Artist · FLAC 24/96", "Artist · FLAC 24/96"), heard)
    }

    @Test fun onlyLosslessAndDolbyAreWorthSaying() {
        fun format(mime: String, rate: Int = 44_100, encoding: Int = androidx.media3.common.Format.NO_VALUE) = CarQuality.of(
            androidx.media3.common.Format.Builder().setSampleMimeType(mime).setSampleRate(rate).setPcmEncoding(encoding).build())
        assertEquals("FLAC 24/96", format("audio/flac", 96_000, androidx.media3.common.C.ENCODING_PCM_24BIT))
        assertEquals("ALAC 16/44.1", format("audio/alac", encoding = androidx.media3.common.C.ENCODING_PCM_16BIT))
        assertEquals("FLAC 48", format("audio/flac", 48_000))
        assertEquals("PCM 24/48", format("audio/raw", 48_000, androidx.media3.common.C.ENCODING_PCM_24BIT_BIG_ENDIAN))
        assertEquals("Dolby Atmos", format("audio/eac3-joc"))
        for (mime in listOf("audio/mp4a-latm", "audio/opus", "audio/mpeg")) assertEquals(null, format(mime))
    }

    @Test fun pauseAgainMidFadePausesNow() {
        session.pause()
        after(200)
        session.pause()
        assertFalse(fake.playWhenReady)
        assertEquals(1f, fake.volume, 0f)
    }

    @Test fun playMidFadeComesBackWithoutPausing() {
        session.pause()
        after(400)
        session.play()
        assertTrue(session.playWhenReady)
        assertEquals(true, told.first())
        after(1_000)
        assertEquals(0, fake.pauses)
        assertEquals(1f, fake.volume, 0f)
    }

    @Test fun playFromPausedStartsSilentAndRises() {
        fake.setPlaying(false)
        session.play()
        assertTrue(fake.playWhenReady)
        assertTrue(fake.volume < 0.05f)
        after(1_200)
        assertEquals(1f, fake.volume, 0f)
    }

    @Test fun theSystemPausingMidFadeWinsAndLeavesFullVolume() {
        // Audio focus lost, or headphones pulled out, while play fades in.
        fake.setPlaying(false)
        session.play()
        after(300)
        fake.setPlaying(false)
        assertFalse(fades.active)
        assertEquals(1f, fake.volume, 0f)
        after(1_000)
        assertFalse(fake.playWhenReady)
    }

    @Test fun aSkipFadesOutChangesThenRises() {
        session.seekToNext()
        assertEquals(0, fake.index)
        after(600)
        assertEquals(1, fake.index)
        assertTrue(fake.volume < 0.3f)
        after(1_200)
        assertEquals(1f, fake.volume, 0f)
        // Picked from the queue: the same.
        session.seekToDefaultPosition(0)
        after(600)
        assertEquals(0, fake.index)
    }

    @Test fun aBlendTakesTheSkipWithoutAFade() {
        blends = true
        session.seekToNext()
        assertFalse(fades.active)
        assertEquals(1f, fake.volume, 0f)
    }

    @Test fun theServicesOwnCallsActAtOnce() {
        pressed = false
        session.seekToNext()
        assertEquals(1, fake.index)
        session.pause()
        assertFalse(fake.playWhenReady)
        assertFalse(fades.active)
    }

    @Test fun whereTheVolumeIsNotOursNothingFades() {
        // Bit-perfect output, casting, a blend under way.
        canFade = false
        session.pause()
        assertFalse(fake.playWhenReady)
        session.play()
        assertTrue(fake.playWhenReady)
        assertEquals(1f, fake.volume, 0f)
    }

    @Test fun offActsAtOnce() {
        AppSettings.updatePlayback { it.copy(transportFade = false) }
        session.pause()
        assertFalse(fake.playWhenReady)
    }
}
