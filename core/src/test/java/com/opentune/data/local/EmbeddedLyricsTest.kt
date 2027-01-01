package com.opentune.data.local

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.net.ConnectivityManager
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.download.TagEmbed
import com.opentune.data.library.SongRef
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.lyrics.LyricsRepository
import com.opentune.data.settings.AppSettings
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class EmbeddedLyricsTest {
    @get:Rule val folder = TemporaryFolder()

    private val song = SongRef("abc12345678", "Title", "Artist")
    private val words = "Første linje\nSecond line – 二"

    private fun read(name: String, bytes: ByteArray): String? {
        val file = File(folder.root, name).apply { writeBytes(bytes) }
        return EmbeddedLyrics.read(ApplicationProvider.getApplicationContext(), Uri.fromFile(file))
    }

    private fun tagged(type: String, audio: ByteArray, lyrics: String?): ByteArray {
        val file = File(folder.root, "plain.$type").apply { writeBytes(audio) }
        return ByteArrayOutputStream().also { TagEmbed.copy(file, it, song, lyrics = lyrics) }.toByteArray()
    }

    /** A second or so of silent MPEG-1 Layer III frames: 128 kbps, 44.1 kHz. */
    private val mp3 = ByteArray(417 * 40).also { for (i in 0 until 40) { it[i * 417] = -1; it[i * 417 + 1] = 0xFB.toByte(); it[i * 417 + 2] = 0x90.toByte() } }

    /** STREAMINFO alone: 44.1 kHz, stereo, 16 bits. */
    private val flac = "fLaC".encodeToByteArray() + byteArrayOf(0x80.toByte(), 0, 0, 34) +
        ByteBuffer.allocate(34).putShort(4096).putShort(4096).put(ByteArray(6)).putLong((44_100L shl 44) or (1L shl 41) or (15L shl 36) or 44_100L).array()

    @Test
    fun `reads the lyrics an mp3 or a flac carries`() {
        assertEquals(words, read("a.mp3", tagged("mp3", mp3, words)))
        assertEquals(words, read("a.flac", tagged("flac", flac, words)))
        assertNull(read("b.mp3", tagged("mp3", mp3, null)))
    }

    @Test
    fun `reads USLT in each of ID3's encodings`() {
        fun frame(encoding: Int, charset: java.nio.charset.Charset, description: String, zero: Int) =
            byteArrayOf(encoding.toByte()) + "eng".encodeToByteArray() + description.toByteArray(charset) + ByteArray(zero) + "Blå himmel".toByteArray(charset)
        assertEquals("Blå himmel", EmbeddedLyrics.uslt(frame(0, Charsets.ISO_8859_1, "", 1)))
        assertEquals("Blå himmel", EmbeddedLyrics.uslt(frame(1, Charsets.UTF_16, "note", 2)))
        assertEquals("Blå himmel", EmbeddedLyrics.uslt(frame(2, Charsets.UTF_16BE, "note", 2)))
        assertEquals("Blå himmel", EmbeddedLyrics.uslt(frame(3, Charsets.UTF_8, "note", 1)))
        assertNull(EmbeddedLyrics.uslt(byteArrayOf(3, 1, 1, 1)))
        assertNull(EmbeddedLyrics.uslt(byteArrayOf(3, 1, 1, 1, 5)))
    }

    @Test
    fun `timed lyrics are synced, others are plain`() {
        val synced = EmbeddedLyrics.lyricsOf("[00:01.00]One\n[00:05.00]Two", 10_000) as Lyrics.Synced
        assertEquals(listOf(1_000L to "One", 5_000L to "Two"), synced.lines.map { it.startMs to it.text })
        assertEquals("One\nTwo", (EmbeddedLyrics.lyricsOf("One\r\nTwo", 10_000) as Lyrics.Plain).text)
        assertNull(EmbeddedLyrics.lyricsOf("[00:00.00]♪", 10_000))
        // Every line at 0:00 isn't timing.
        assertEquals("One\nTwo\nThree\nFour", (EmbeddedLyrics.lyricsOf("[00:00.00]One\n[00:00.00]Two\n[00:00.00]Three\n[00:00.00]Four", 10_000) as Lyrics.Plain).text)
    }

    /** What's shown for a file with [lyrics] in it, with no network to ask the sources over. */
    private fun shownOffline(id: Int, lyrics: String): Lyrics? {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val file = File(folder.root, "$id.flac").apply { writeBytes(tagged("flac", flac, lyrics)) }
        Robolectric.setupContentProvider(OneFile::class.java, "media").file = file
        AppSettings.init(context)
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(null)
        EmbeddedLyrics.init(context)
        return runBlocking { withTimeout(5_000) { LyricsRepository.lyricsFor("${LocalMusic.PREFIX}$id", "Title", "Artist", 10_000) } }
    }

    @Test
    fun `a file's own lyrics show offline`() {
        assertEquals("One\nTwo", (shownOffline(1, "One\nTwo") as Lyrics.Plain).text)
        assertEquals(listOf("One", "Two"), (shownOffline(2, "[00:01.00]One\n[00:05.00]Two") as Lyrics.Synced).lines.map { it.text })
    }
}

/** Android's store of music files, holding one. */
private class OneFile : ContentProvider() {
    lateinit var file: File
    override fun onCreate() = true
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    override fun getType(uri: Uri) = "audio/flac"
    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?) = null
    override fun insert(uri: Uri, values: ContentValues?) = null
    override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
}
