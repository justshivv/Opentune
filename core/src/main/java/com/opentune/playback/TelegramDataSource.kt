package com.opentune.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import com.opentune.data.telegram.Telegram
import java.io.IOException
import java.io.InterruptedIOException
import kotlinx.coroutines.runBlocking

/**
 * Plays a song from Telegram (`telegram://<chatId>/<messageId>`) as TDLib fetches it: playback
 * starts once the first part is in, and a seek reads from where it lands, fetching from there,
 * so the whole file is never needed first. What TDLib fetched stays in its cache (see
 * [com.opentune.data.telegram.TelegramCache]) and is read from there next time.
 *
 * While open, the file counts as in use, so clearing the cache leaves it alone.
 */
@OptIn(UnstableApi::class)
class TelegramDataSource(private val streaming: () -> Telegram.Streaming?) : BaseDataSource(/* isNetwork = */ true) {
    private var uri: Uri? = null
    private var parts: Telegram.Streaming? = null
    private var fileId = 0
    private var uniqueId: String? = null
    private var length = C.LENGTH_UNSET.toLong()
    private var position = 0L
    private var remaining = C.LENGTH_UNSET.toLong()
    private var chunk = ByteArray(0)
    private var chunkAt = 0
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val target = Telegram.parse(dataSpec.uri) ?: throw DataSourceException(PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val s = streaming() ?: throw IOException("Telegram isn't connected")
        val located = blocking { s.files.locate(target.chatId, target.messageId, target.uniqueId) }
        parts = s
        fileId = located.file.id
        uniqueId = located.file.uniqueId
        length = located.file.length.takeIf { it > 0 } ?: C.LENGTH_UNSET.toLong()
        position = dataSpec.position
        if (length != C.LENGTH_UNSET.toLong() && position > length) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            length != C.LENGTH_UNSET.toLong() -> length - position
            else -> C.LENGTH_UNSET.toLong()
        }
        chunk = ByteArray(0)
        chunkAt = 0
        s.inUse.opened(located.file.uniqueId)
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, readLength: Int): Int {
        if (readLength == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        if (chunkAt >= chunk.size) {
            val s = parts ?: throw IOException("Not open")
            val want = if (remaining == C.LENGTH_UNSET.toLong()) CHUNK else minOf(CHUNK.toLong(), remaining).toInt()
            chunk = blocking { s.reader.read(fileId, position, want, length) }
            chunkAt = 0
            if (chunk.isEmpty()) {
                if (remaining != C.LENGTH_UNSET.toLong()) throw IOException("The Telegram file ended early")
                return C.RESULT_END_OF_INPUT
            }
        }
        var n = minOf(readLength, chunk.size - chunkAt)
        if (remaining != C.LENGTH_UNSET.toLong()) n = minOf(n.toLong(), remaining).toInt()
        System.arraycopy(chunk, chunkAt, buffer, offset, n)
        chunkAt += n
        position += n
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        if (opened) {
            opened = false
            val s = parts
            val unique = uniqueId
            if (s != null && unique != null) {
                s.inUse.closed(unique)
                s.released(fileId, unique)
            }
            transferEnded()
        }
        parts = null
        uri = null
        chunk = ByteArray(0)
    }

    /** Runs [block] on this loader thread; a load cancelled by interrupting it stops waiting at once. */
    private fun <T> blocking(block: suspend () -> T): T = try {
        runBlocking { block() }
    } catch (e: InterruptedException) {
        throw InterruptedIOException("Telegram read interrupted")
    } catch (e: IOException) {
        throw e
    } catch (e: com.opentune.data.telegram.TgError) {
        throw IOException("Telegram answered ${e.code}", e)
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw InterruptedIOException("Telegram read cancelled")
    } catch (e: RuntimeException) {
        throw IOException(e)
    }

    class Factory(private val streaming: () -> Telegram.Streaming? = Telegram::streaming) : DataSource.Factory {
        override fun createDataSource(): DataSource = TelegramDataSource(streaming)
    }

    companion object {
        /** How much is asked of TDLib at a time. */
        const val CHUNK = 256 * 1024
    }
}

/**
 * Sends `telegram://` songs to [TelegramDataSource] and everything else to [other]: put in front
 * of the platform source for files, content:// and direct http, so every player that reads the
 * phone's files (the main one, Automix's analysis, the music behind Wrapped) reads Telegram's too.
 */
@OptIn(UnstableApi::class)
internal class TelegramRoutingDataSource(private val telegram: DataSource, private val other: DataSource) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        telegram.addTransferListener(transferListener)
        other.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val target = if (dataSpec.uri.scheme == Telegram.SCHEME) telegram else other
        active = target
        return target.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT
    override fun getUri(): Uri? = active?.uri
    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()
    override fun close() {
        active?.close()
        active = null
    }

    class Factory(private val telegram: DataSource.Factory, private val other: DataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource = TelegramRoutingDataSource(telegram.createDataSource(), other.createDataSource())
    }
}
