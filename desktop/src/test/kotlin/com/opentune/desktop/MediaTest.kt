package com.opentune.desktop

import java.nio.ShortBuffer
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.bytedeco.javacv.Frame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.schabi.newpipe.extractor.utils.JavaScript

/** FFmpeg decoding Opus, and GraalJS running YouTube-style player code. */
class MediaTest {
    @Test fun ffmpegPlaysAnOpusFileToTheEnd() {
        assertTrue("FFmpeg should load", Ffmpeg.available)
        // Two seconds of a 440 Hz tone, encoded to Opus in WebM, YouTube's best audio format.
        val file = Files.createTempFile("tone", ".webm").toFile().apply { deleteOnExit() }
        FFmpegFrameRecorder(file, 2).apply {
            format = "webm"
            audioCodec = avcodec.AV_CODEC_ID_OPUS
            sampleRate = 48_000
            audioBitrate = 128_000
            start()
            val samples = ShortArray(48_000 * 2 * 2)
            for (i in 0 until 48_000 * 2) {
                val v = (Math.sin(2 * Math.PI * 440 * i / 48_000.0) * 12_000).toInt().toShort()
                samples[i * 2] = v
                samples[i * 2 + 1] = v
            }
            recordSamples(48_000, 2, ShortBuffer.wrap(samples))
            stop()
            release()
        }
        val device = CaptureDevice.install()
        val ended = CountDownLatch(1)
        var length = 0L
        var problem: String? = null
        val engine = FfmpegEngine(
            file.absolutePath, startAtMs = { 0 }, autoplay = true,
            onReady = { length = it }, onStarted = {}, onPlaying = {},
            onEnd = { ended.countDown() }, onError = { problem = it; ended.countDown() },
        )
        assertTrue("it should reach the end", ended.await(20, TimeUnit.SECONDS))
        engine.dispose()
        AudioBus.reset()
        assertEquals(null, problem)
        // The length comes from the file's header, which FFmpeg's own recorder only estimates; YouTube's is exact.
        assertTrue("length $length", length > 0)
        // Exactly the two seconds put in, as stereo floats at the bus's rate, and actual sound in it.
        val pcm = device.samples()
        assertEquals(48_000 * 2 * 2, pcm.size)
        val loudest = pcm.maxOf { kotlin.math.abs(it) }
        assertTrue("peak $loudest", loudest in 0.25f..0.5f)
    }

    @Test fun anOpusSongGoesBackToItsStart() {
        // Opus in WebM starts a few ms before zero, and a seek to zero landed there and failed.
        val file = Files.createTempFile("tone", ".webm").toFile().apply { deleteOnExit() }
        FFmpegFrameRecorder(file, 2).apply {
            format = "webm"
            audioCodec = avcodec.AV_CODEC_ID_OPUS
            sampleRate = 48_000
            start()
            recordSamples(48_000, 2, ShortBuffer.wrap(ShortArray(48_000 * 2 * 4) { ((it % 200) * 50).toShort() }))
            stop()
            release()
        }
        val device = CaptureDevice.install(paced = true)
        val ended = CountDownLatch(1)
        var problem: String? = null
        val engine = FfmpegEngine(
            file.absolutePath, startAtMs = { 0 }, autoplay = true, onReady = {}, onStarted = {}, onPlaying = {},
            onEnd = { ended.countDown() }, onError = { problem = it; ended.countDown() },
        )
        try {
            val until = System.currentTimeMillis() + 10_000
            while (device.frames < 48_000 && System.currentTimeMillis() < until) Thread.sleep(20)
            engine.seek(0)
            assertTrue("it should reach the end", ended.await(20, TimeUnit.SECONDS))
            assertEquals(null, problem)
            assertTrue("heard ${device.frames}", device.frames >= 48_000 * 5 - 9_600)
        } finally {
            engine.dispose()
            AudioBus.reset()
        }
    }

    @Test fun theRelayCarriesOnPastARefusedAndADroppedPiece() {
        val bytes = ByteArray(2_500_000) { (it * 31).toByte() }
        val asked = java.util.concurrent.atomic.AtomicInteger()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = java.util.concurrent.Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        server.createContext("/") { x ->
            val (from, to) = Ranges.parse(x.requestHeaders.getFirst("Range"), bytes.size.toLong())!!
            val n = asked.getAndIncrement()
            when {
                x.requestURI.path == "/old" && n > 0 -> x.sendResponseHeaders(403, -1)
                else -> {
                    x.sendResponseHeaders(206, to - from + 1)
                    // The third request's connection is lost part-way.
                    val length = if (n == 2) 100_000 else (to - from + 1).toInt()
                    x.responseBody.write(bytes, from.toInt(), length)
                    x.responseBody.flush()
                }
            }
            x.close()
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val out = java.io.ByteArrayOutputStream()
            var refreshed = 0
            Relay.copy("$base/old", 10, bytes.size - 1L, out) { refreshed++; "$base/new" }
            assertTrue("${out.size()} bytes", bytes.copyOfRange(10, bytes.size).contentEquals(out.toByteArray()))
            assertEquals(1, refreshed)
            // Refused for good, it gives up rather than asking for ever.
            val none = java.io.ByteArrayOutputStream()
            Relay.copy("$base/old", 0, 99, none) { "$base/old" }
            assertEquals(0, none.size())
        } finally {
            server.stop(0)
        }
    }

    @Test fun everyPieceAFilterGivesOutIsKept() {
        assertTrue("FFmpeg should load", Ffmpeg.available)
        // A filter that gives four pieces for each frame pushed, as atempo does when it slows a song.
        val filter = org.bytedeco.javacv.FFmpegFrameFilter("asetnsamples=n=240", 2).apply {
            sampleFormat = org.bytedeco.ffmpeg.global.avutil.AV_SAMPLE_FMT_FLT
            sampleRate = 48_000
            start()
        }
        try {
            val input = FloatArray(960 * 2) { it.toFloat() }
            val frame = Frame().apply {
                sampleRate = 48_000
                audioChannels = 2
                samples = arrayOf(java.nio.FloatBuffer.wrap(input))
            }
            val out = ArrayList<Float>()
            var pieces = 0
            FfmpegEngine.filterEach(filter, frame) { piece ->
                pieces++
                val b = piece.samples!!.first() as java.nio.FloatBuffer
                while (b.hasRemaining()) out += b.get()
                true
            }
            assertEquals(4, pieces)
            assertEquals(input.toList(), out)
        } finally {
            filter.stop()
            filter.release()
        }
    }

    @Test fun graalJsRunsCurrentJavaScript() {
        // The shape of YouTube's throttling function: a named function over a string.
        assertEquals("cba", JavaScript.run("function f(a){return a.split('').reverse().join('')}", "f", "abc"))
        // Syntax Rhino can't parse: optional chaining, nullish coalescing, Array.at.
        val modern = "var g = (a) => { const b = a?.split(''); return (b?.at(-1) ?? 'x') + b.length; };"
        JavaScript.compileOrThrow(modern)
        assertEquals("c3", JavaScript.run(modern, "g", "abc"))
        try {
            JavaScript.compileOrThrow("function (")
            fail("broken code should be refused")
        } catch (expected: RuntimeException) {
        }
    }
}
