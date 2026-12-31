package com.opentune.data.download

import com.opentune.data.library.SongRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TagEmbedTest {
    private val song = SongRef("abc12345678", "Real Title", "Real Artist", albumName = "Real Album")

    @Test
    fun `flac gains vorbis comments and keeps its audio`() {
        // fLaC + one STREAMINFO block (34 bytes) marked last + fake audio.
        val input = "fLaC".encodeToByteArray() + byteArrayOf(0x80.toByte(), 0, 0, 34) +
                ByteArray(34) + byteArrayOf(1, 2, 3, 4)
        val out = TagEmbed.flac(input, song, null)!!
        val text = out.decodeToString()
        assertTrue(text.contains("TITLE=Real Title"))
        assertTrue(text.contains("ARTIST=Real Artist"))
        assertTrue(text.contains("ALBUM=Real Album"))
        assertEquals(listOf<Byte>(1, 2, 3, 4), out.takeLast(4))
    }

    @Test
    fun `mp3 gains an id3 tag and keeps its audio`() {
        val input = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 1, 2, 3)
        val out = TagEmbed.mp3(input, song, null)!!
        assertEquals("ID3", out.decodeToString(0, 3))
        val text = out.decodeToString()
        assertTrue(text.contains("TIT2"))
        assertTrue(text.contains("TPE1"))
        assertEquals(input.toList(), out.takeLast(input.size))
    }

    @Test
    fun `the gain is to ReplayGain 2's level, with the peak where it was measured`() {
        // As loud as the app plays songs, -14 LUFS, is 4 dB over ReplayGain's -18; -6.02 dBTP is half of full scale.
        val measured = TrackGain.of(MeasuredLoudness(-14.0, -6.0206, 100, MeasuredLoudness.METHOD), 2.0)!!
        assertEquals(listOf("REPLAYGAIN_TRACK_GAIN" to "-4.00 dB", "REPLAYGAIN_TRACK_PEAK" to "0.500000"), measured.tags())
        // YouTube's figure: how far over -14 LUFS the song is, with no peak.
        assertEquals(listOf("REPLAYGAIN_TRACK_GAIN" to "-7.50 dB"), TrackGain.of(null, 3.5)!!.tags())
        assertEquals(null, TrackGain.of(null, null))

        val flac = TagEmbed.flac("fLaC".encodeToByteArray() + byteArrayOf(0x80.toByte(), 0, 0, 34) + ByteArray(34), song, null, gain = measured)!!.decodeToString()
        val mp3 = TagEmbed.mp3(byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 1), song, null, gain = measured)!!.decodeToString()
        for ((name, value) in measured.tags()) {
            assertTrue(flac.contains("$name=$value"))
            assertTrue(mp3.contains("$name\u0000$value"))
        }
    }

    @Test
    fun `m4a gains itunes atoms and keeps its audio`() {
        fun box(type: String, body: ByteArray): ByteArray {
            val size = body.size + 8
            return byteArrayOf((size shr 24).toByte(), (size shr 16).toByte(),
                (size shr 8).toByte(), size.toByte()) + type.encodeToByteArray() + body
        }
        val input = box("ftyp", "M4A ".encodeToByteArray()) +
                box("moov", box("mvhd", ByteArray(20))) +
                box("mdat", byteArrayOf(9, 8, 7, 6))
        val out = TagEmbed.mp4(input, song, null)!!
        val text = out.decodeToString()
        assertTrue(text.contains("Real Title"))
        assertTrue(text.contains("Real Artist"))
        assertEquals(listOf<Byte>(9, 8, 7, 6), out.takeLast(4))
    }

    @Test
    fun `export path nests artist and album safely`() {
        assertTrue(DownloadExport.exportPath(song).endsWith("NepTune/Real Artist/Real Album"))
        val messy = song.copy(artist = "AC/DC", albumName = null)
        assertTrue(DownloadExport.exportPath(messy).endsWith("NepTune/AC_DC"))
    }

    @Test
    fun `junk input is refused, not mangled`() {
        assertEquals(null, TagEmbed.flac(byteArrayOf(1, 2, 3), song, null))
    }
}
