package com.opentune.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.BaseRenderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The real player, paused, over a server that behaves like YouTube's over HTTP/2: once asked, it
 * sends the file as fast as it can, up to a window past what has been read, whether or not anyone
 * reads. What's counted is what the server sent, as the phone's data usage would count it.
 */
@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class PausedFetchTest {
    /** [seconds] (ten minutes) of 48 kHz 16-bit stereo WAV: 192 kB a second, so 30 s is 5.76 MB. */
    private class Server(seconds: Long = 600, private val window: Long = 16L * 1024 * 1024, private val bytesPerSecond: Long = 4L * 1024 * 1024) {
        val size = WAV_HEADER + seconds * BYTES_PER_SECOND
        /** Bytes put on the wire, every request together. */
        val sent = AtomicLong()
        /** Bytes the player read. */
        val read = AtomicLong()
        val requests = AtomicLong()

        fun connection(): DataSource = object : DataSource {
            private val lock = Object()
            private var start = 0L
            private var limit = 0L
            private var arrived = 0L
            private var consumed = 0L
            private var closed = true

            override fun addTransferListener(transferListener: TransferListener) {}

            override fun open(dataSpec: DataSpec): Long {
                requests.incrementAndGet()
                synchronized(lock) {
                    start = dataSpec.position
                    limit = if (dataSpec.length == C.LENGTH_UNSET.toLong()) size - start else dataSpec.length
                    arrived = 0; consumed = 0; closed = false
                }
                Thread {
                    while (true) {
                        val step: Long
                        synchronized(lock) {
                            while (!closed && arrived < limit && arrived - consumed >= window) lock.wait()
                            if (closed || arrived >= limit) return@Thread
                            step = minOf(64L * 1024, limit - arrived)
                        }
                        Thread.sleep(maxOf(1L, step * 1000 / bytesPerSecond))
                        synchronized(lock) {
                            if (closed) return@Thread
                            arrived += step
                            sent.addAndGet(step)
                            lock.notifyAll()
                        }
                    }
                }.apply { isDaemon = true }.start()
                return limit
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                synchronized(lock) {
                    while (!closed && consumed >= arrived && consumed < limit) lock.wait()
                    if (consumed >= limit) return C.RESULT_END_OF_INPUT
                    if (closed) throw java.io.IOException("closed")
                    val n = minOf(length.toLong(), arrived - consumed).toInt()
                    for (i in 0 until n) buffer[offset + i] = byteAt(start + consumed + i)
                    consumed += n
                    read.addAndGet(n.toLong())
                    lock.notifyAll()
                    return n
                }
            }

            override fun getUri(): Uri = Uri.parse("https://cdn.example/song.wav")
            override fun getResponseHeaders(): Map<String, List<String>> = mapOf("Accept-Ranges" to listOf("bytes"))
            override fun close() {
                synchronized(lock) { closed = true; lock.notifyAll() }
            }
        }

        private fun byteAt(at: Long): Byte = if (at < WAV_HEADER) header[at.toInt()] else 0

        private val header = java.nio.ByteBuffer.allocate(WAV_HEADER).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            val data = (size - WAV_HEADER).toInt()
            put("RIFF".toByteArray()); putInt(data + 36); put("WAVE".toByteArray())
            put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(2); putInt(48_000); putInt(BYTES_PER_SECOND.toInt()); putShort(4); putShort(16)
            put("data".toByteArray()); putInt(data)
        }.array()
    }

    /** Takes the audio and does nothing with it: the test is about what's fetched, not heard. */
    private class Silent : BaseRenderer(C.TRACK_TYPE_AUDIO) {
        override fun getName() = "Silent"
        override fun supportsFormat(format: Format): Int =
            RendererCapabilities.create(if (MimeTypes.isAudio(format.sampleMimeType)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_TYPE)
        override fun render(positionUs: Long, elapsedRealtimeUs: Long) {}
        override fun isReady() = true
        override fun isEnded() = false
    }

    private val players = ArrayList<ExoPlayer>()
    @After fun release() = players.forEach { it.release() }

    private fun player(server: Server, hangUp: Boolean): ExoPlayer {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val renderers = RenderersFactory { _, _, _, _, _ -> arrayOf(Silent()) }
        val streams = DataSource.Factory { if (hangUp) HangUpWhenIdle(server.connection()) else server.connection() }
        return ExoPlayer.Builder(context, renderers)
            .setLoadControl(LossyHoldBack(DefaultLoadControl(), Long.MAX_VALUE, saving = { true }, onHold = HangUpWhenIdle.Watch::held) { false })
            .setMediaSourceFactory(FineLoadingSources(streams))
            .build().also { players += it }
    }

    /** Runs the player for [ms], its events and clock with it, until [done]. */
    private fun run(ms: Long, done: () -> Boolean = { false }): Boolean {
        val until = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < until) {
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS)
            if (done()) return true
            Thread.sleep(20)
        }
        return done()
    }

    /** What arrives once [server] has gone quiet for a second, or after [ms] anyway. */
    private fun settled(server: Server, ms: Long = 10_000): Long {
        var last = -1L
        val until = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < until) {
            run(1_000)
            val now = server.sent.get()
            if (now == last) return now
            last = now
        }
        return server.sent.get()
    }

    @Test fun pausedWhileSavingTheBytesStopOnceHalfAMinuteIsIn() {
        val server = Server()
        val player = player(server, hangUp = true)
        player.playWhenReady = false
        player.setMediaItem(MediaItem.fromUri("https://cdn.example/song.wav"))
        player.prepare()
        val paused = settled(server)
        val wanted = 30 * BYTES_PER_SECOND
        assertTrue("half a minute is fetched: ${paused / 1024} kB", server.read.get() >= wanted)
        // A quarter megabyte past the limit, as the player asks, and what was on the way as the request ended.
        assertTrue("and not much more: ${paused / 1024} kB sent for ${wanted / 1024} kB", paused < wanted + 3L * 1024 * 1024)
        run(2_000)
        assertEquals("nothing arrives while paused", paused, server.sent.get())
        assertTrue("the request was ended", HangUpWhenIdle.Watch.hangUps > 0)

        // Played again: fetching goes on, up to the two minutes, from where it stopped.
        val requests = server.requests.get()
        player.play()
        assertTrue("fetching again", run(10_000) { server.sent.get() > paused + 4L * 1024 * 1024 })
        assertTrue("on a new request for the rest", server.requests.get() > requests)
        player.pause()
        val again = settled(server)
        run(2_000)
        assertEquals("and paused, it stops again", again, server.sent.get())
    }

    /** Why the request has to end: with it left open, the server goes on sending after the player stops. */
    @Test fun leftOpenTheRequestGoesOnArrivingAfterThePause() {
        val server = Server()
        val player = player(server, hangUp = false)
        player.playWhenReady = false
        player.setMediaItem(MediaItem.fromUri("https://cdn.example/song.wav"))
        player.prepare()
        assertTrue("megabytes past what was read: sent ${server.sent.get() / 1024} kB, read ${server.read.get() / 1024} kB",
            run(15_000) { server.read.get() >= 30 * BYTES_PER_SECOND && server.sent.get() > server.read.get() + 8L * 1024 * 1024 })
    }

    /**
     * What [LossyHoldBack] counts on: while a song after the one playing is fetched, the player
     * gives its place as negative, by what's left of the song before it.
     */
    @Test fun aSongAheadIsAskedAboutWithItsPlaceBeforeItsStart() {
        val servers = mapOf("a.wav" to Server(seconds = 20), "b.wav" to Server())
        val seen = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        val window = androidx.media3.common.Timeline.Window()
        val period = androidx.media3.common.Timeline.Period()
        val base = object : DefaultLoadControl() {
            override fun shouldContinueLoading(parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
                val t = parameters.timeline
                val i = t.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
                if (i != C.INDEX_UNSET && t.getWindow(t.getPeriod(i, period).windowIndex, window).mediaItem.mediaId == "b") seen += parameters.playbackPositionUs
                return super.shouldContinueLoading(parameters)
            }
        }
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val streams = DataSource.Factory {
            object : DataSource {
                private var active: DataSource? = null
                override fun addTransferListener(transferListener: TransferListener) {}
                override fun open(dataSpec: DataSpec): Long =
                    servers.getValue(dataSpec.uri.lastPathSegment!!).connection().also { active = it }.open(dataSpec)
                override fun read(buffer: ByteArray, offset: Int, length: Int) = active!!.read(buffer, offset, length)
                override fun getUri(): Uri? = active?.uri
                override fun close() { active?.close() }
            }
        }
        val player = ExoPlayer.Builder(context, RenderersFactory { _, _, _, _, _ -> arrayOf(Silent()) })
            .setLoadControl(LossyHoldBack(base, Long.MAX_VALUE) { false })
            .setMediaSourceFactory(FineLoadingSources(streams))
            .build().also { players += it }
        player.playWhenReady = false
        player.setMediaItems(listOf("a", "b").map { MediaItem.Builder().setMediaId(it).setUri("https://cdn.example/$it.wav").build() })
        player.prepare()
        assertTrue("b is fetched while a waits at its start", run(10_000) { seen.isNotEmpty() })
        assertTrue("its place is minus a's 20 s: ${seen.first()}", seen.all { it in -20_100_000L..-19_900_000L })
    }

    private companion object {
        const val WAV_HEADER = 44
        const val BYTES_PER_SECOND = 192_000L
    }
}
