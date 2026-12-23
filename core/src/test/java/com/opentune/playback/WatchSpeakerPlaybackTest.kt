package com.opentune.playback

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.settings.AppSettings
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/** Music on a watch with no headphones: it waits, unless its own speaker is allowed ([PlaybackHooks.watchSpeakerAllowed]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class WatchSpeakerPlaybackTest {
    private val app: Context = ApplicationProvider.getApplicationContext()
    private lateinit var file: File
    private lateinit var service: ServiceController<PlaybackService>
    private val settings by lazy { AppSettings.playback.value }

    @Before fun setUp() {
        AppSettings.init(app)
        settings
        AppSettings.updatePlayback { it.copy(autoplay = false, preloadUpcoming = false, sponsorBlock = false, loudnessNormalization = false, pauseListeningHistory = true) }
        QueueStore.init(app)
        file = File.createTempFile("silence", ".wav").apply { writeBytes(silence()) }
        service = Robolectric.buildService(PlaybackService::class.java)
    }

    @After fun tearDown() {
        PlaybackHooks.watchSpeakerAllowed = null
        AppSettings.updatePlayback { settings }
        file.delete()
    }

    private fun watch() = shadowOf(app.packageManager).setSystemFeature(PackageManager.FEATURE_WATCH, true)

    private fun player(): Player =
        service.get().onGetSession(MediaSession.ControllerInfo.createTestOnlyControllerInfo("test", 0, 0, 0, 0, true, Bundle.EMPTY, true))!!.player

    private fun song(id: String) = MediaItem.Builder().setMediaId(id).setUri(Uri.fromFile(file)).build()

    private fun Player.start() {
        setMediaItems(listOf(song("local:1"), song("local:2")), 1, 20_000)
        prepare()
        play()
    }

    private val Player.waits get() = playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_UNSUITABLE_AUDIO_OUTPUT

    @Test fun aWatchWaitsForHeadphones() {
        watch()
        service.create()
        try {
            val p = player().apply { start() }
            waitUntil { p.waits }
            assertTrue(!p.isPlaying)
        } finally { service.destroy() }
    }

    @Test fun aWatchPlaysFromItsSpeakerOnceAllowed() {
        watch()
        PlaybackHooks.watchSpeakerAllowed = { true }
        service.create()
        try {
            val p = player().apply { start() }
            assertNeverWaits(p)
        } finally { service.destroy() }
    }

    @Test fun aPhonePlaysFromItsSpeakerWithNothingAllowed() {
        service.create()
        try {
            val p = player().apply { start() }
            assertNeverWaits(p)
        } finally { service.destroy() }
    }

    /** The setting turned on with a song loaded: the player is built again, on the same song at the same place, and nothing holds it back. */
    @Test fun turningItOnReachesThePlayerAtOnce() {
        watch()
        var allowed = false
        PlaybackHooks.watchSpeakerAllowed = { allowed }
        val name = ComponentName(app, PlaybackService::class.java)
        shadowOf(app.packageManager).apply {
            addServiceIfNotPresent(name)
            addIntentFilterForService(name, IntentFilter(MediaSessionService.SERVICE_INTERFACE))
        }
        service.create()
        // Android's side of a service: bound to the one running, and stopped before the next is made.
        val context = object : ContextWrapper(app) {
            override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
                val binder = service.get().onBind(intent)
                Handler(Looper.getMainLooper()).post { conn.onServiceConnected(name, binder) }
                return true
            }
            override fun unbindService(conn: ServiceConnection) = Unit
            override fun stopService(intent: Intent): Boolean {
                service.destroy()
                service = Robolectric.buildService(PlaybackService::class.java).create()
                return true
            }
        }
        val connection = PlayerConnection(context)
        val scope = CoroutineScope(Dispatchers.Main)
        try {
            scope.launch { connection.connect() }
            waitUntil { connection.connected.value }
            val before = player().apply { start() }
            waitUntil { before.waits }

            allowed = true
            val old = service
            scope.launch { connection.reopen() }
            waitUntil { service !== old && connection.connected.value }
            val after = player()
            assertNotSame(before, after)
            assertEquals(2, after.mediaItemCount)
            assertEquals("local:2", after.currentMediaItem?.mediaId)
            assertEquals(20_000L, after.currentPosition)
            // It was waiting, not sounding: it doesn't start out loud by itself.
            assertTrue(!after.playWhenReady)
            assertEquals("local:2", connection.currentSong.value?.videoId)
            connection.play()
            waitUntil { after.playWhenReady }
            assertNeverWaits(after)
        } finally {
            connection.disconnect()
            ShadowLooper.idleMainLooper()
            service.destroy()
        }
    }

    /** Nothing holds [p] back. Nothing is heard here: the audio never opens in these tests. */
    private fun assertNeverWaits(p: Player) {
        val end = System.currentTimeMillis() + 1_000
        while (System.currentTimeMillis() < end) {
            ShadowLooper.idleMainLooper()
            assertTrue(p.playWhenReady)
            assertEquals(Player.PLAYBACK_SUPPRESSION_REASON_NONE, p.playbackSuppressionReason)
            Thread.sleep(10)
        }
    }

    private fun waitUntil(ms: Long = 10_000, done: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!done()) {
            assertTrue("Waited too long", System.currentTimeMillis() < end)
            ShadowLooper.idleMainLooper()
            Thread.sleep(10)
        }
    }

    /** Two minutes of silence, 8 kHz mono. */
    private fun silence(): ByteArray {
        val size = 120 * 8_000 * 2
        return ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(36 + size); put("WAVEfmt ".toByteArray())
            putInt(16); putShort(1); putShort(1); putInt(8_000); putInt(16_000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(size)
        }.array()
    }
}
