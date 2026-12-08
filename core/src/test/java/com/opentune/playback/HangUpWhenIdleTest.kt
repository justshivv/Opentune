package com.opentune.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@androidx.annotation.OptIn(markerClass = [androidx.media3.common.util.UnstableApi::class])
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class HangUpWhenIdleTest {
    /** A file of [size] bytes, each byte its own offset's low bits, served by range as a real server does. */
    private class Server(
        val size: Long,
        val ranges: Boolean = true,
        val lengthKnown: Boolean = true,
        /** What a request after the first says it gives, to play a file changed under its address. */
        val laterLength: Long? = null,
    ) : DataSource {
        val opened = ArrayList<DataSpec>()
        var isOpen = false
        private var pos = 0L

        override fun addTransferListener(transferListener: TransferListener) {}
        override fun open(dataSpec: DataSpec): Long {
            opened += dataSpec
            isOpen = true
            pos = dataSpec.position
            if (opened.size > 1 && laterLength != null) return laterLength
            return if (lengthKnown) size - dataSpec.position else C.LENGTH_UNSET.toLong()
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            check(isOpen) { "read while closed" }
            if (pos >= size) return C.RESULT_END_OF_INPUT
            val n = minOf(length.toLong(), size - pos).toInt()
            for (i in 0 until n) buffer[offset + i] = (pos + i).toByte()
            pos += n
            return n
        }
        override fun getUri(): Uri? = if (isOpen) Uri.parse("https://cdn.example/song") else null
        override fun getResponseHeaders(): Map<String, List<String>> =
            if (ranges && isOpen) mapOf("Accept-Ranges" to listOf("bytes")) else emptyMap()
        override fun close() { isOpen = false }
    }

    private var now = 0L
    private fun source(server: Server) = HangUpWhenIdle(server, { now }, watched = false)
    private fun HangUpWhenIdle.readBytes(n: Int): ByteArray {
        val out = ByteArray(n)
        var got = 0
        while (got < n) {
            val r = read(out, got, n - got)
            if (r == C.RESULT_END_OF_INPUT) break
            got += r
        }
        return out.copyOf(got)
    }
    private fun expected(from: Long, n: Int) = ByteArray(n) { (from + it).toByte() }

    @Test fun aStreamHeldAMomentIsEndedAndReadOnFromTheSameByte() {
        val server = Server(10_000)
        val s = source(server)
        assertEquals(10_000L, s.open(DataSpec(Uri.parse("https://cdn.example/song"))))
        assertArrayEquals(expected(0, 1_000), s.readBytes(1_000))
        now = 100
        assertFalse("too soon", s.hangUpIfIdle(now, heldAt = 50))
        now = 200
        assertTrue("held, and unread since", s.hangUpIfIdle(now, heldAt = 50))
        assertFalse(server.isOpen)
        assertArrayEquals(expected(1_000, 2_000), s.readBytes(2_000))
        assertEquals(2, server.opened.size)
        assertEquals("the rest, from where it stopped", 1_000L, server.opened[1].position)
        assertEquals("the same address", server.opened[0].uri, server.opened[1].uri)
        s.close()
        assertFalse(server.isOpen)
    }

    @Test fun aStreamReadSinceTheHoldIsLeftOpen() {
        val server = Server(10_000)
        val s = source(server)
        s.open(DataSpec(Uri.parse("https://cdn.example/song")))
        now = 500
        s.readBytes(10)
        now = 700
        assertFalse("read after the hold", s.hangUpIfIdle(now, heldAt = 400))
        now = 500 + HangUpWhenIdle.IDLE_MS
        assertTrue("but not read for a long time", s.hangUpIfIdle(now, heldAt = 400))
    }

    @Test fun aLiveStreamOrAServerWithoutRangesIsReadAsBefore() {
        for (server in listOf(Server(10_000, lengthKnown = false), Server(10_000, ranges = false))) {
            val s = source(server)
            now = 0
            s.open(DataSpec(Uri.parse("https://cdn.example/song")))
            now = 60_000
            assertFalse(s.hangUpIfIdle(now, heldAt = 1))
            assertTrue(server.isOpen)
            s.close()
        }
    }

    @Test fun aStreamReadToItsEndIsNotOpenedAgain() {
        val server = Server(100)
        val s = source(server)
        s.open(DataSpec(Uri.parse("https://cdn.example/song")))
        assertEquals(100, s.readBytes(200).size)
        now = 10_000
        assertFalse(s.hangUpIfIdle(now, heldAt = 1))
        assertEquals(C.RESULT_END_OF_INPUT, s.read(ByteArray(10), 0, 10))
        assertEquals(1, server.opened.size)
    }

    @Test fun aDifferentFileAnsweringForTheRestIsAFailedReadNotSpliced() {
        val server = Server(10_000, laterLength = 5_000)
        val s = source(server)
        s.open(DataSpec(Uri.parse("https://cdn.example/song")))
        s.readBytes(1_000)
        now = 10_000
        assertTrue(s.hangUpIfIdle(now, heldAt = 1))
        val failed = runCatching { s.read(ByteArray(10), 0, 10) }.exceptionOrNull()
        assertTrue(failed is IOException)
        s.close()
        assertFalse(server.isOpen)
    }

    /** With the real watch and clock: a hold ends an idle stream within a fraction of a second. */
    @Test fun theWatchEndsAHeldStreamQuickly() {
        val server = Server(10_000)
        val s = HangUpWhenIdle(server)
        s.open(DataSpec(Uri.parse("https://cdn.example/song")))
        s.readBytes(100)
        Thread.sleep(HangUpWhenIdle.HELD_IDLE_MS + 50)
        HangUpWhenIdle.Watch.held()
        val until = System.nanoTime() + 2_000_000_000L
        while (server.isOpen && System.nanoTime() < until) Thread.sleep(10)
        assertFalse("ended", server.isOpen)
        assertArrayEquals(expected(100, 50), s.readBytes(50))
        s.close()
    }

    @Test fun rangesAreReadOffTheAnswersHeaders() {
        assertTrue(HangUpWhenIdle.takesRanges(mapOf("accept-ranges" to listOf("bytes"))))
        assertTrue(HangUpWhenIdle.takesRanges(mapOf("Content-Range" to listOf("bytes 100-199/1000"))))
        assertFalse(HangUpWhenIdle.takesRanges(mapOf("Accept-Ranges" to listOf("none"))))
        assertFalse(HangUpWhenIdle.takesRanges(emptyMap()))
        assertTrue(HangUpWhenIdle.youTubes(Uri.parse("https://rr3---sn-abc.googlevideo.com/videoplayback?itag=251")))
        assertFalse(HangUpWhenIdle.youTubes(Uri.parse("https://notgooglevideo.com/a")))
    }
}
