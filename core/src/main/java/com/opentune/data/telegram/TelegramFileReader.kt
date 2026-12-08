package com.opentune.data.telegram

import java.io.IOException
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Reads a Telegram file by position while TDLib fetches it: the bytes asked for are read as
 * soon as they're on the phone, and when they aren't, TDLib is asked to fetch the file from
 * there on (its streaming download), so playback starts once the first part is in and a seek
 * fetches from where it lands rather than from the start.
 */
class TelegramFileReader(
    private val client: TelegramClient,
    /** How long to wait for a part before giving up on it. */
    private val waitMs: Long = 30_000,
    /** How often to look again while waiting, besides TDLib's own file updates. */
    private val pollMs: Long = 50,
) {
    /**
     * Up to [count] bytes of [fileId] from [position]: fewer when fewer are in yet, none only at
     * the end of the file. [priority] (1 to 32) orders this against other fetches.
     */
    suspend fun read(fileId: Int, position: Long, count: Int, length: Long, priority: Int = PLAYING): ByteArray {
        if (count <= 0 || (length in 0..position)) return ByteArray(0)
        var ready = client.downloadedPrefix(fileId, position)
        if (ready <= 0) {
            // Fetch from here on: TDLib keeps what it already has and goes on from this point.
            client.download(fileId, position, 0, priority, synchronous = false)
            ready = waitFor(fileId, position, priority)
        }
        val n = minOf(count.toLong(), ready, if (length > 0) length - position else Long.MAX_VALUE).toInt()
        if (n <= 0) return ByteArray(0)
        return client.readPart(fileId, position, n)
    }

    /**
     * Fetches [count] bytes from [position] and waits for them (the tag reader's head and tail
     * reads): TDLib downloads only that part.
     */
    suspend fun fetch(fileId: Int, position: Long, count: Long, priority: Int = BACKGROUND) {
        if (client.downloadedPrefix(fileId, position) >= count) return
        client.download(fileId, position, count, priority, synchronous = true)
    }

    private suspend fun waitFor(fileId: Int, position: Long, priority: Int): Long {
        val found = withTimeoutOrNull(waitMs) {
            var n = client.downloadedPrefix(fileId, position)
            var looks = 0
            while (n <= 0) {
                // A file update wakes this early; otherwise look again shortly.
                withTimeoutOrNull(pollMs) { client.updates.filter { it is TgUpdate.FileChanged && it.file.id == fileId }.first() }
                n = client.downloadedPrefix(fileId, position)
                // A fetch stopped meanwhile (another reader moved it, or it was cancelled) is asked for again.
                if (n <= 0 && ++looks % ASK_AGAIN_EVERY == 0 && !client.file(fileId).downloading) {
                    client.download(fileId, position, 0, priority, synchronous = false)
                }
            }
            n
        }
        return found ?: throw IOException("Telegram didn't send this part of the file in time")
    }

    companion object {
        /** TDLib's highest priority: the song playing. */
        const val PLAYING = 32
        /** Reading ahead, and tags. */
        const val BACKGROUND = 4
        private const val ASK_AGAIN_EVERY = 40
    }
}
