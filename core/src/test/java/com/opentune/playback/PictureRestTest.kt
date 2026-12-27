package com.opentune.playback

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

/** A real player on a video as the app builds one: the picture's file laid over the song's own sound. */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PictureRestTest {
    /** Takes samples as they fall due, as a decoder would, and notes the last one's time. */
    private class Taker(type: Int) : BaseRenderer(type) {
        @Volatile var lastUs = -1L
        private val buffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)
        private var pending = false
        override fun getName() = "Taker"
        override fun supportsFormat(format: Format) = RendererCapabilities.create(
            if (MimeTypes.getTrackType(format.sampleMimeType) == trackType) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE)
        override fun onPositionReset(positionUs: Long, joining: Boolean, sampleStreamIsResetToKeyFrame: Boolean) { pending = false }
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {
            while (true) {
                if (!pending) {
                    buffer.clear()
                    if (readSource(formatHolder, buffer, 0) != C.RESULT_BUFFER_READ || buffer.isEndOfStream) return
                    pending = true
                }
                if (buffer.timeUs - streamOffsetUs > positionUs - streamOffsetUs + 100_000) return
                lastUs = buffer.timeUs - streamOffsetUs
                pending = false
            }
        }
        override fun isReady() = pending || hasReadStreamToEnd() || isSourceReady
        override fun isEnded() = hasReadStreamToEnd()
    }

    private fun source(name: String): ProgressiveMediaSource {
        val bytes = javaClass.classLoader!!.getResourceAsStream(name)!!.readBytes()
        return ProgressiveMediaSource.Factory { ByteArrayDataSource(bytes) }.createMediaSource(MediaItem.fromUri("https://example.test/$name"))
    }

    /** Lets [ms] of the player's time pass. */
    private fun run(ms: Long, until: () -> Boolean = { false }): Boolean {
        repeat((ms / 10).toInt()) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(10))
            Thread.sleep(1)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (until()) return true
        }
        return false
    }

    @Test fun thePictureRestsOffScreenWhileTheSoundPlaysOnAndComesBackInPlace() {
        val picture = Taker(C.TRACK_TYPE_VIDEO)
        val sound = Taker(C.TRACK_TYPE_AUDIO)
        val player = ExoPlayer.Builder(ApplicationProvider.getApplicationContext<Application>(),
            RenderersFactory { _, _, _, _, _ -> arrayOf<Renderer>(picture, sound) }).build()
        val scope = CoroutineScope(Dispatchers.Main)
        try {
            val shown = MutableStateFlow(true)
            scope.launch { restPictureOffScreen(player, shown, afterMs = 1_000) }
            player.setMediaSource(MergingMediaSource(false, false, source("picture.mp4"), source("sound.m4a")))
            player.prepare()
            player.play()
            assertTrue("starts", run(20_000) { player.currentPosition > 1_000 })
            assertTrue("a picture is drawn", picture.lastUs > 500_000)

            var stops = 0
            player.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) { if (playbackState != Player.STATE_READY) stops++ }
            })
            shown.value = false
            run(1_500)
            val rested = picture.lastUs
            val from = player.currentPosition
            run(3_000)
            assertEquals("no more picture", rested, picture.lastUs)
            assertTrue("the sound plays on", player.currentPosition - from > 2_500 && sound.lastUs / 1_000 > from + 2_000)
            assertEquals("without a stop", 0, stops)

            shown.value = true
            assertTrue("the picture is back", run(5_000) { picture.lastUs > rested + 2_000_000 })
            run(500)
            assertTrue("at the song's place", kotlin.math.abs(picture.lastUs / 1_000 - player.currentPosition) < 500)
            assertTrue("which it kept", player.currentPosition > from + 2_500)
            assertNull(player.playerError)

            // Off and on again quickly, nothing changes.
            shown.value = false; run(500); shown.value = true; run(1_000)
            assertTrue(kotlin.math.abs(picture.lastUs / 1_000 - player.currentPosition) < 500)
        } finally {
            scope.cancel()
            player.release()
        }
    }
}
