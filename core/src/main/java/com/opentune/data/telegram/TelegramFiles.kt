package com.opentune.data.telegram

import java.io.FileNotFoundException
import kotlinx.coroutines.runBlocking

/**
 * Finds a song's file through its messages. File ids last only as long as TDLib's session, so
 * the message is asked for each time (TDLib answers from its database, and refreshes what the
 * file needs to be fetched). A copy whose message has gone is dropped from the song and the
 * next copy is used; a song with none left is gone.
 */
class TelegramFiles(private val client: TelegramClient, private val store: TelegramStore, private val onGone: (List<TgTrack>) -> Unit = {}) {
    class Located(val file: TgFile, val ref: TgRef)

    /** The file at [chatId]/[messageId], or failing that any copy of [uniqueId]. */
    suspend fun locate(chatId: Long, messageId: Long, uniqueId: String?): Located {
        val first = client.message(chatId, messageId)?.media?.file
        if (first != null && (uniqueId == null || first.uniqueId == uniqueId)) return Located(first, TgRef(chatId, messageId))
        // That message is gone, or carries another file now: drop the copy.
        if (store.trackAt(chatId, messageId) != null) store.removeMessages(chatId, listOf(messageId)).takeIf { it.isNotEmpty() }?.let(onGone)
        val track = uniqueId?.let(store::track) ?: throw FileNotFoundException("This song is no longer in the Telegram chat it came from")
        return locate(track)
    }

    /** The file of [track], through its first copy still there. */
    suspend fun locate(track: TgTrack): Located {
        for (ref in track.refs) {
            val file = client.message(ref.chatId, ref.messageId)?.media?.file
            if (file != null && file.uniqueId == track.uniqueId) return Located(file, ref)
            store.removeMessages(ref.chatId, listOf(ref.messageId)).takeIf { it.isNotEmpty() }?.let(onGone)
        }
        throw FileNotFoundException("This song is no longer in the Telegram chats it came from")
    }
}

/**
 * A Telegram file as the tag reader reads it: by position, each part fetched (and only that
 * part) when it's first asked for, in windows of [window] bytes. Reading more than [budget] in
 * all stops it, so a reader that would walk a whole file can't fetch one.
 */
class TelegramRangeMedia(
    private val client: TelegramClient,
    private val reader: TelegramFileReader,
    private val fileId: Int,
    override val size: Long,
    private val budget: Long = 6L * 1024 * 1024,
    private val window: Int = 128 * 1024,
) : RangeMedia {
    private var at = -1L
    private var bytes = ByteArray(0)
    /** Bytes fetched so far. */
    var fetched = 0L
        private set

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
        if (position >= size || position < 0) return -1
        if (count == 0) return 0
        if (at < 0 || position < at || position >= at + bytes.size) {
            val start = position - position % window
            val length = minOf(window.toLong(), size - start).toInt()
            if (fetched + length > budget) throw java.io.IOException("Read too much of the file for its tags")
            bytes = runBlocking {
                reader.fetch(fileId, start, length.toLong())
                client.readPart(fileId, start, length)
            }
            at = start
            fetched += length
        }
        val from = (position - at).toInt()
        val n = minOf(count, bytes.size - from)
        if (n <= 0) return -1
        System.arraycopy(bytes, from, buffer, offset, n)
        return n
    }
}
