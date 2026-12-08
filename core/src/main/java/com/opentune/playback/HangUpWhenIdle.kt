package com.opentune.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Ends a stream's request while the player has stopped reading it, and asks for the rest from
 * where it stopped once the player reads on.
 *
 * The player stops reading when it has buffered enough (see [LossyHoldBack]), but stopping
 * reading doesn't stop the bytes. Over HTTP/2, which YouTube's servers speak, OkHttp gives each
 * stream a 16 MB window: the server may send that far past what has been read, and OkHttp takes
 * it into memory whether or not anyone reads it, so a song of a few megabytes can arrive whole
 * however little of it the player asked for, paused or not. Over HTTP/1.1 the phone's socket buffer fills the same way, by a megabyte or more. Ending the
 * request is the one thing that stops them.
 *
 * So once nothing has been read for [IDLE_MS], or for [HELD_IDLE_MS] after the player said it
 * wants no more ([held]), the request under this is closed. The next read opens [upstream] again
 * for the rest, from the byte it stopped at, with the same address and headers: one ordinary
 * range request, the same file, read on as one stream. Nothing changes while the player reads,
 * however long the stream: this doesn't fetch in pieces.
 *
 * Only a stream that can be asked for from the middle is ended: one whose length is known and
 * whose server takes byte ranges (it says so, or it's YouTube's, which always does). A live radio
 * stream or a server that ignores ranges is read as before.
 */
@UnstableApi
internal class HangUpWhenIdle(
    private val upstream: DataSource,
    private val clock: () -> Long = { Watch.clock() },
    /** Looked over by [Watch]; tests that drive [hangUpIfIdle] themselves turn it off. */
    private val watched: Boolean = true,
) : DataSource {
    private val lock = ReentrantLock()
    private var spec: DataSpec? = null
    /** Bytes read since [spec] was opened. */
    private var read = 0L
    /** What [spec]'s open said it would give, or [C.LENGTH_UNSET]. */
    private var size = C.LENGTH_UNSET.toLong()
    @Volatile private var connected = false
    private var resumable = false
    @Volatile private var lastRead = 0L
    private var uri: Uri? = null
    private var headers: Map<String, List<String>> = emptyMap()

    override fun addTransferListener(transferListener: TransferListener) = upstream.addTransferListener(transferListener)

    override fun open(dataSpec: DataSpec): Long {
        lock.lock()
        try {
            val got = upstream.open(dataSpec)
            spec = dataSpec
            read = 0L
            size = got
            connected = true
            uri = upstream.uri
            headers = upstream.responseHeaders
            resumable = got != C.LENGTH_UNSET.toLong() && (takesRanges(headers) || youTubes(uri ?: dataSpec.uri))
            lastRead = clock()
            if (resumable && watched) Watch.add(this)
            return got
        } finally {
            lock.unlock()
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        lock.lock()
        try {
            if (!connected) {
                if (size != C.LENGTH_UNSET.toLong() && read >= size) return C.RESULT_END_OF_INPUT
                reconnect()
            }
            val n = upstream.read(buffer, offset, length)
            if (n > 0) read += n
            lastRead = clock()
            return n
        } finally {
            lock.unlock()
        }
    }

    private fun reconnect() {
        val s = spec ?: throw IOException("Read after close")
        val got = upstream.open(s.subrange(read))
        connected = true
        Watch.reconnected()
        val expected = if (size == C.LENGTH_UNSET.toLong()) C.LENGTH_UNSET.toLong() else size - read
        // Something else came back for the rest (the file changed under the address): stop here, and
        // the player opens the stream afresh from where it is, as after any failed read.
        if (got != C.LENGTH_UNSET.toLong() && expected != C.LENGTH_UNSET.toLong() && got != expected) {
            throw IOException("The stream's rest is $got bytes, not $expected")
        }
        com.opentune.data.DebugLog.d(TAG, "Resumed a stream at ${read / 1024} kB")
    }

    /** Ends the request if nothing has read it lately; called from [Watch]'s thread. */
    internal fun hangUpIfIdle(now: Long, heldAt: Long): Boolean {
        if (!lock.tryLock()) return false // Being read from right now.
        try {
            if (!connected || !resumable) return false
            val idle = now - lastRead
            val wanted = idle >= IDLE_MS || (heldAt >= lastRead && idle >= HELD_IDLE_MS)
            if (!wanted) return false
            if (size != C.LENGTH_UNSET.toLong() && read >= size) return false
            connected = false
            runCatching { upstream.close() }
            com.opentune.data.DebugLog.d(TAG, "Ended an idle stream's request at ${read / 1024} kB, after ${idle} ms")
            return true
        } finally {
            lock.unlock()
        }
    }

    internal val isConnected: Boolean get() = connected

    override fun getUri(): Uri? = if (connected) upstream.uri ?: uri else uri

    override fun getResponseHeaders(): Map<String, List<String>> = if (connected) upstream.responseHeaders else headers

    override fun close() {
        lock.lock()
        try {
            Watch.remove(this)
            spec = null
            uri = null
            headers = emptyMap()
            connected = false
            // Also after a failed open, or once ended here: closing twice is harmless, and never closing isn't.
            upstream.close()
        } finally {
            lock.unlock()
        }
    }

    class Factory(private val upstream: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = HangUpWhenIdle(upstream.createDataSource())
    }

    /**
     * Looks over the open streams: a slow check while any is open, and a quick one each time a
     * player has said it wants no more.
     */
    internal object Watch {
        private val open = java.util.concurrent.ConcurrentHashMap.newKeySet<HangUpWhenIdle>()
        private val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "StreamHangUp").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        private var slow: ScheduledFuture<*>? = null
        private val soon = AtomicBoolean(false)
        @Volatile private var heldAt = Long.MIN_VALUE
        @Volatile internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }
        /** How many requests were ended, and asked again for their rest, for tests. */
        @Volatile internal var hangUps = 0
        @Volatile internal var reconnects = 0

        internal fun add(source: HangUpWhenIdle) {
            open += source
            synchronized(this) {
                if (slow == null) slow = executor.scheduleWithFixedDelay(::check, IDLE_MS, CHECK_MS, TimeUnit.MILLISECONDS)
            }
        }

        internal fun remove(source: HangUpWhenIdle) {
            if (!open.remove(source)) return
            synchronized(this) {
                if (open.isEmpty()) { slow?.cancel(false); slow = null }
            }
        }

        internal fun reconnected() { reconnects++ }

        /** A player wants no more for now: whatever is open and not being read is ended shortly. */
        fun held() {
            heldAt = clock()
            if (open.none { it.isConnected }) return
            if (soon.compareAndSet(false, true)) executor.schedule({ soon.set(false); check() }, HELD_IDLE_MS, TimeUnit.MILLISECONDS)
        }

        private fun check() {
            val now = clock()
            for (s in open) if (s.hangUpIfIdle(now, heldAt)) hangUps++
        }
    }

    companion object {
        /** Unread this long, a stream's request ends whatever the player said. */
        const val IDLE_MS = 3_000L
        /** Unread this long after a player said it wants no more. */
        const val HELD_IDLE_MS = 150L
        const val CHECK_MS = 1_000L
        private const val TAG = "HangUp"

        /** YouTube's media servers: every stream of theirs is read by range, seeks and probes alike. */
        internal fun youTubes(uri: Uri): Boolean = uri.host?.let { it == "googlevideo.com" || it.endsWith(".googlevideo.com") } == true

        /** The answer says the server takes byte ranges: it sent one, or says it would. */
        internal fun takesRanges(headers: Map<String, List<String>>): Boolean {
            fun header(name: String) = headers.entries.firstOrNull { it.key?.equals(name, ignoreCase = true) == true }?.value?.firstOrNull()
            return header("Content-Range") != null || header("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
        }
    }
}
