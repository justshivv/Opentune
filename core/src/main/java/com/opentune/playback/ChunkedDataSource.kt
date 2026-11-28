package com.opentune.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener

/**
 * Reads a stream as a run of bounded range requests instead of one request
 * for everything from here to the end.
 *
 * With one open-ended request the server decides how much arrives: the player
 * can stop reading (its buffer is full, the song is paused, the listener has
 * skipped on) and the rest of the file keeps coming all the same, into
 * buffers nothing will ever read. Measured on a phone (issue #48), a song
 * paused a minute in went on to receive megabytes more than the player took.
 * Asked for [chunkBytes] at a time, at most the rest of one chunk is ever in
 * flight, so a limit on how far ahead to buffer is a limit on the data used.
 *
 * [chunked] says which requests to treat this way; the rest pass straight
 * through. A server that ignores the range (no `Content-Range` in its answer)
 * is asked again the ordinary way and read as one stream.
 */
@OptIn(UnstableApi::class)
internal class ChunkedDataSource(
    private val upstream: DataSource,
    private val chunkBytes: Long = CHUNK_BYTES,
    private val chunked: (DataSpec) -> Boolean,
) : DataSource {
    private var spec: DataSpec? = null
    private var passthrough = true
    /** Where the next byte comes from, in the whole file. */
    private var position = 0L
    /** One past the last byte wanted, in the whole file. */
    private var end = 0L
    /** What's left to read of the chunk that's open. */
    private var chunkLeft = 0L
    /** Whether the open chunk has given any bytes: one that ends with none is the end, not a reason to ask again. */
    private var chunkGave = false

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        if (!chunked(dataSpec)) {
            passthrough = true
            return upstream.open(dataSpec)
        }
        position = dataSpec.position
        val wanted = dataSpec.length
        val first = if (wanted != C.LENGTH_UNSET.toLong()) minOf(chunkBytes, wanted) else chunkBytes
        upstream.open(dataSpec.subrange(0, first))
        val total = totalLength(upstream.responseHeaders)
        if (total == null) {
            // Not a ranged answer: read it as one ordinary stream instead.
            upstream.close()
            passthrough = true
            return upstream.open(dataSpec)
        }
        passthrough = false
        end = if (wanted != C.LENGTH_UNSET.toLong()) minOf(dataSpec.position + wanted, total) else total
        chunkLeft = minOf(first, (end - position).coerceAtLeast(0))
        chunkGave = false
        return (end - position).coerceAtLeast(0)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (passthrough) return upstream.read(buffer, offset, length)
        if (length == 0) return 0
        if (position >= end) return C.RESULT_END_OF_INPUT
        if (chunkLeft == 0L) nextChunk()
        val read = upstream.read(buffer, offset, minOf(length.toLong(), chunkLeft).toInt())
        if (read == C.RESULT_END_OF_INPUT) {
            // The chunk came up short. Ask for the rest from here, unless it gave nothing at all.
            if (!chunkGave) return C.RESULT_END_OF_INPUT
            nextChunk()
            return read(buffer, offset, length)
        }
        if (read > 0) chunkGave = true
        position += read
        chunkLeft -= read
        return read
    }

    private fun nextChunk() {
        val whole = spec ?: throw IllegalStateException("read before open")
        upstream.close()
        val size = minOf(chunkBytes, end - position)
        upstream.open(whole.subrange(position - whole.position, size))
        chunkLeft = size
        chunkGave = false
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() {
        upstream.close()
        spec = null
        passthrough = true
        chunkLeft = 0
    }

    class Factory(
        private val upstream: DataSource.Factory,
        private val chunkBytes: Long = CHUNK_BYTES,
        private val chunked: (DataSpec) -> Boolean,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource = ChunkedDataSource(upstream.createDataSource(), chunkBytes, chunked)
    }

    companion object {
        /**
         * About half a minute of YouTube's audio. Small enough that what's left
         * of a chunk when the listener skips or pauses is little; large enough
         * that a song is a dozen requests on one kept-open connection, not hundreds.
         */
        const val CHUNK_BYTES = 512L * 1024

        private val CONTENT_RANGE = Regex("""bytes\s+\d+-\d+/(\d+)""")

        /** The whole file's length, from a ranged answer's `Content-Range: bytes a-b/total`; null without one. */
        internal fun totalLength(headers: Map<String, List<String>>): Long? {
            val value = headers.entries.firstOrNull { it.key.equals("Content-Range", ignoreCase = true) }?.value?.firstOrNull() ?: return null
            return CONTENT_RANGE.find(value)?.groupValues?.get(1)?.toLongOrNull()
        }
    }
}
