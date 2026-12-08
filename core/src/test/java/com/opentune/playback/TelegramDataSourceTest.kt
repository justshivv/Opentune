package com.opentune.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import com.opentune.data.telegram.FakeTelegramClient
import com.opentune.data.telegram.Telegram
import com.opentune.data.telegram.TelegramFileReader
import com.opentune.data.telegram.TelegramFiles
import com.opentune.data.telegram.TelegramInUse
import com.opentune.data.telegram.TelegramStore
import com.opentune.data.telegram.TgMessage
import com.opentune.data.telegram.audioMessage
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import kotlin.random.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Streaming a Telegram song: read from where the player asks, each part fetched from there on
 * (never the whole file first), a seek reading from where it lands, the file marked in use while
 * open, and a message gone handled by the next copy of the file.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TelegramDataSourceTest {
    private val client = FakeTelegramClient()
    private val store = TelegramStore(null, null)
    private val inUse = TelegramInUse()
    private val released = mutableListOf<String>()
    private val bytes = Random(7).nextBytes(1_500_000)
    private val chat = -100555L

    private fun streaming() = Telegram.Streaming(TelegramFiles(client, store), TelegramFileReader(client, waitMs = 3_000, pollMs = 5), inUse) { _, u -> released += u }

    private fun song(messageId: Long = 9): TgMessage {
        val file = client.addFile(31, "uniq-31", bytes)
        val m = audioMessage(chat, messageId, file, title = "Long Track")
        client.post(m)
        store.add(m)
        return m
    }

    private fun uri(messageId: Long = 9) = Telegram.uriOf(store.track("uniq-31")!!).let {
        if (messageId == 9L) it else Uri.parse("telegram://$chat/$messageId?u=uniq-31")
    }

    private fun readAll(source: TelegramDataSource, max: Int = Int.MAX_VALUE): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(10_000)
        while (out.size() < max) {
            val n = source.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n == C.RESULT_END_OF_INPUT) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    @Test fun aUriPointsAtItsMessageAndFile() {
        song()
        val u = uri()
        assertEquals("telegram", u.scheme)
        assertEquals(Telegram.Target(chat, 9, "uniq-31"), Telegram.parse(u))
        assertEquals(null, Telegram.parse(Uri.parse("https://example.com/a.mp3")))
    }

    @Test fun readsTheWholeSongFromTheStart() {
        song()
        val source = TelegramDataSource(::streaming)
        assertEquals(bytes.size.toLong(), source.open(DataSpec(uri())))
        assertTrue("in use while open", inUse.isOpen("uniq-31"))
        assertArrayEquals(bytes, readAll(source))
        source.close()
        assertFalse(inUse.isOpen("uniq-31"))
        assertEquals(listOf("uniq-31"), released)
        // Fetched from the start, as playback went.
        assertEquals(0L, client.downloads.first().second)
    }

    @Test fun aSeekReadsFromWhereItLandsWithoutTheRest() {
        song()
        val source = TelegramDataSource(::streaming)
        val at = 900_000L
        assertEquals(1000L, source.open(DataSpec.Builder().setUri(uri()).setPosition(at).setLength(1000).build()))
        assertArrayEquals(bytes.copyOfRange(at.toInt(), at.toInt() + 1000), readAll(source))
        assertEquals(C.RESULT_END_OF_INPUT, source.read(ByteArray(10), 0, 10))
        source.close()
        // The fetch started where the seek landed; the start of the file wasn't fetched first.
        assertEquals(at, client.downloads.first().second)
        assertEquals(0L, client.state(31).downloadedPrefix)
        // An open with no length reads on to the end.
        val rest = TelegramDataSource(::streaming)
        assertEquals(bytes.size - 1_400_000L, rest.open(DataSpec.Builder().setUri(uri()).setPosition(1_400_000).build()))
        assertArrayEquals(bytes.copyOfRange(1_400_000, bytes.size), readAll(rest))
        rest.close()
    }

    @Test fun waitsForPartsStillOnTheirWay() {
        song()
        client.deferDownloads = true
        val source = TelegramDataSource(::streaming)
        source.open(DataSpec(uri()))
        val deliverer = Thread { Thread.sleep(150); client.deliver() }.apply { start() }
        val start = readAll(source, max = 300_000)
        deliverer.join()
        assertArrayEquals(bytes.copyOfRange(0, 300_000), start)
        source.close()
    }

    @Test fun aPartThatNeverComesFailsTheRead() {
        song()
        client.deferDownloads = true
        val source = TelegramDataSource { Telegram.Streaming(TelegramFiles(client, store), TelegramFileReader(client, waitMs = 200, pollMs = 5), inUse) { _, _ -> } }
        source.open(DataSpec(uri()))
        try {
            source.read(ByteArray(100), 0, 100)
            fail("read should time out")
        } catch (e: java.io.IOException) {
            // expected
        }
        source.close()
    }

    @Test fun aDeletedMessageFallsBackToAnotherCopy() {
        val m = song()
        val copy = audioMessage(-100666, 3, m.media!!.file, title = "Long Track")
        client.post(copy)
        store.add(copy)
        client.delete(chat, 9)
        val source = TelegramDataSource(::streaming)
        assertEquals(bytes.size.toLong(), source.open(DataSpec(uri())))
        assertArrayEquals(bytes.copyOfRange(0, 1000), readAll(source, max = 1000))
        source.close()
        // The dead copy is dropped from the song; the other plays from now on.
        assertEquals(listOf(-100666L), store.track("uniq-31")!!.refs.map { it.chatId })
        // With no copy left, the song is gone and the open fails as a missing file.
        client.delete(-100666, 3)
        try {
            TelegramDataSource(::streaming).open(DataSpec(Uri.parse("telegram://-100666/3?u=uniq-31")))
            fail("open should fail")
        } catch (e: FileNotFoundException) {
            // expected
        }
        assertEquals(null, store.track("uniq-31"))
    }

    @Test fun withoutTelegramTheOpenFails() {
        try {
            TelegramDataSource { null }.open(DataSpec(Uri.parse("telegram://-100555/9")))
            fail("open should fail")
        } catch (e: java.io.IOException) {
            assertTrue(e.message!!.contains("Telegram"))
        }
    }
}
