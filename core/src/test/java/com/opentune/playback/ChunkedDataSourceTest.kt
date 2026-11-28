package com.opentune.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class ChunkedDataSourceTest {
    private val file = ByteArray(2_500) { (it % 251).toByte() }
    private val spec = DataSpec.Builder().setUri(Uri.parse("opentune://track/abcdefghijk")).build()

    /** A server holding [file]: answers ranges with `Content-Range` when [ranges], with the whole file from the start when not. */
    private inner class Server(private val ranges: Boolean = true) : DataSource {
        /** Every request made, as (position, length asked). */
        val asked = mutableListOf<Pair<Long, Long>>()
        private var at = 0
        private var end = 0
        private var headers = emptyMap<String, List<String>>()

        override fun addTransferListener(transferListener: TransferListener) = Unit

        override fun open(dataSpec: DataSpec): Long {
            asked += dataSpec.position to dataSpec.length
            at = dataSpec.position.toInt()
            if (!ranges) {
                headers = emptyMap()
                end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(file.size, at + dataSpec.length.toInt()) else file.size
                return (end - at).toLong()
            }
            end = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(file.size, at + dataSpec.length.toInt()) else file.size
            headers = mapOf("content-range" to listOf("bytes $at-${end - 1}/${file.size}"))
            // As OkHttpDataSource does: the length asked for, when one was.
            return if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else (end - at).toLong()
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (at >= end) return C.RESULT_END_OF_INPUT
            // In dribs, as a network does.
            val n = minOf(length, end - at, 300)
            System.arraycopy(file, at, buffer, offset, n)
            at += n
            return n
        }

        override fun getUri(): Uri? = spec.uri
        override fun getResponseHeaders(): Map<String, List<String>> = headers
        override fun close() = Unit
    }

    private fun readAll(source: DataSource): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(1_000)
        while (true) {
            val n = source.read(buffer, 0, buffer.size)
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buffer, 0, n)
        }
        return out.toByteArray()
    }

    @Test fun aSongIsReadAsARunOfBoundedRequests() {
        val server = Server()
        val source = ChunkedDataSource(server, chunkBytes = 1_000) { true }
        // The whole of what's left is promised, as an open-ended request would.
        assertEquals(2_500L, source.open(spec))
        assertArrayEquals(file, readAll(source))
        assertEquals(listOf(0L to 1_000L, 1_000L to 1_000L, 2_000L to 500L), server.asked)
    }

    /** What makes a limit on buffering a limit on data: nothing is asked for until the last chunk is read out. */
    @Test fun theNextChunkIsOnlyAskedForOnceThisOneIsRead() {
        val server = Server()
        val source = ChunkedDataSource(server, chunkBytes = 1_000) { true }
        source.open(spec)
        val buffer = ByteArray(1_000)
        var read = 0
        while (read < 900) read += source.read(buffer, 0, 100)
        assertEquals(1, server.asked.size)
    }

    @Test fun readingFromTheMiddleStartsThere() {
        val server = Server()
        val source = ChunkedDataSource(server, chunkBytes = 1_000) { true }
        assertEquals(1_300L, source.open(spec.subrange(1_200)))
        assertArrayEquals(file.copyOfRange(1_200, 2_500), readAll(source))
        assertEquals(listOf(1_200L to 1_000L, 2_200L to 300L), server.asked)
    }

    @Test fun aRequestForPartOfTheSongStopsWhereItWasAskedTo() {
        val server = Server()
        val source = ChunkedDataSource(server, chunkBytes = 1_000) { true }
        assertEquals(1_500L, source.open(spec.subrange(200, 1_500)))
        assertArrayEquals(file.copyOfRange(200, 1_700), readAll(source))
        assertEquals(listOf(200L to 1_000L, 1_200L to 500L), server.asked)
    }

    @Test fun aSongSmallerThanOneChunkIsOneRequest() {
        val server = Server()
        val source = ChunkedDataSource(server, chunkBytes = 10_000) { true }
        assertEquals(2_500L, source.open(spec))
        assertArrayEquals(file, readAll(source))
        assertEquals(1, server.asked.size)
    }

    /** A server that ignores ranges would send the song from the start for every chunk: it's read as one stream instead. */
    @Test fun aServerWithoutRangesIsReadAsOneStream() {
        val server = Server(ranges = false)
        val source = ChunkedDataSource(server, chunkBytes = 1_000) { true }
        assertEquals(2_500L, source.open(spec))
        assertArrayEquals(file, readAll(source))
        // The bounded ask that showed it, then the whole song once.
        assertEquals(listOf(0L to 1_000L, 0L to C.LENGTH_UNSET.toLong()), server.asked)
    }

    @Test fun whatIsNotMeantToBeChunkedPassesStraightThrough() {
        val server = Server()
        val source = ChunkedDataSource(server, chunkBytes = 1_000) { false }
        source.open(spec)
        assertArrayEquals(file, readAll(source))
        assertEquals(listOf(0L to C.LENGTH_UNSET.toLong()), server.asked)
    }

    @Test fun theWholeLengthIsReadFromContentRange() {
        assertEquals(5_544_388L, ChunkedDataSource.totalLength(mapOf("Content-Range" to listOf("bytes 0-524287/5544388"))))
        assertEquals(5_544_388L, ChunkedDataSource.totalLength(mapOf("content-range" to listOf("bytes 2048000-5544387/5544388"))))
        assertNull(ChunkedDataSource.totalLength(mapOf("Content-Length" to listOf("5544388"))))
        // A server that doesn't know the whole length says so with a star.
        assertNull(ChunkedDataSource.totalLength(mapOf("Content-Range" to listOf("bytes 0-524287/*"))))
        assertTrue(ChunkedDataSource.CHUNK_BYTES in 64 * 1024..2 * 1024 * 1024)
    }
}
