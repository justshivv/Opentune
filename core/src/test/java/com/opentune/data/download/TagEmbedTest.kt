package com.opentune.data.download

import com.opentune.data.library.SongRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.io.RandomAccessFile

class TagEmbedTest {
    private val song = SongRef("abc12345678", "Real Title", "Real Artist", albumName = "Real Album")

    private fun tagged(type: String, input: ByteArray, cover: ByteArray? = null, gain: TrackGain? = null): ByteArray {
        val file = File.createTempFile("tag", ".$type")
        return try {
            file.writeBytes(input)
            ByteArrayOutputStream().also { TagEmbed.copy(file, it, song, cover, gain = gain) }.toByteArray()
        } finally { file.delete() }
    }

    @Test
    fun `flac gains vorbis comments and keeps its audio`() {
        // fLaC + one STREAMINFO block (34 bytes) marked last + fake audio.
        val input = "fLaC".encodeToByteArray() + byteArrayOf(0x80.toByte(), 0, 0, 34) +
                ByteArray(34) + byteArrayOf(1, 2, 3, 4)
        val out = tagged("flac", input)
        val text = out.decodeToString()
        assertTrue(text.contains("TITLE=Real Title"))
        assertTrue(text.contains("ARTIST=Real Artist"))
        assertTrue(text.contains("ALBUM=Real Album"))
        assertEquals(listOf<Byte>(1, 2, 3, 4), out.takeLast(4))
    }

    @Test
    fun `mp3 gains an id3 tag and keeps its audio`() {
        val input = byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 1, 2, 3)
        val out = tagged("mp3", input)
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

        val flac = tagged("flac", "fLaC".encodeToByteArray() + byteArrayOf(0x80.toByte(), 0, 0, 34) + ByteArray(34), gain = measured).decodeToString()
        val mp3 = tagged("mp3", byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 1), gain = measured).decodeToString()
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
        val out = tagged("m4a", input)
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
    fun `junk input is copied as it is, not mangled`() {
        val junk = byteArrayOf(1, 2, 3)
        for (type in listOf("flac", "m4a")) assertEquals(junk.toList(), tagged(type, junk).toList())
        // A FLAC whose block says it's longer than the file.
        val cut = "fLaC".encodeToByteArray() + byteArrayOf(0x80.toByte(), 1, 0, 0) + ByteArray(34)
        assertEquals(cut.toList(), tagged("flac", cut).toList())
    }

    @Test
    fun `an old cover and comment are replaced, and the other blocks kept`() {
        val input = "fLaC".encodeToByteArray() + byteArrayOf(0, 0, 0, 2, 11, 12) + byteArrayOf(4, 0, 0, 3) + "OLD".encodeToByteArray() +
                byteArrayOf(6, 0, 0, 3) + "PIC".encodeToByteArray() + byteArrayOf(0x81.toByte(), 0, 0, 1, 0) + byteArrayOf(5, 6, 7)
        val out = tagged("flac", input, cover = byteArrayOf(42))
        val text = out.decodeToString()
        assertTrue(!text.contains("OLD") && !text.contains("PIC") && text.contains("TITLE=Real Title"))
        // STREAMINFO, then the padding, no longer marked last.
        assertEquals(listOf<Byte>(0, 0, 0, 2, 11, 12, 1, 0, 0, 1, 0), out.slice(4..14))
        assertEquals(listOf<Byte>(42, 5, 6, 7), out.takeLast(4))
    }

    @Test
    fun `m4a chunk offsets follow the audio the new tags push along`() {
        fun be(value: Int) = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())
        fun box(type: String, body: ByteArray) = be(body.size + 8) + type.encodeToByteArray() + body
        fun moov(at: Int) = box("moov", box("trak", box("mdia", box("minf", box("stbl", box("stco", be(0) + be(1) + be(at)))))))
        val before = box("ftyp", "M4A ".encodeToByteArray()) + moov(0)
        val input = box("ftyp", "M4A ".encodeToByteArray()) + moov(before.size + 8) + box("mdat", byteArrayOf(9, 8, 7, 6))
        val out = tagged("m4a", input)
        val stco = (0..out.size - 4).first { out.decodeToString(it, it + 4) == "stco" }
        val at = (0..3).fold(0) { acc, i -> (acc shl 8) or (out[stco + 12 + i].toInt() and 0xFF) }
        assertEquals(listOf<Byte>(9, 8, 7, 6), out.slice(at..at + 3))
    }

    /** 2.5 GB of it, mostly a hole in the file: more than an array can hold, whatever the memory. */
    @Test
    fun `a file is never held in memory`() {
        val file = File.createTempFile("long", ".flac")
        try {
            RandomAccessFile(file, "rw").use {
                it.write("fLaC".encodeToByteArray() + byteArrayOf(0x80.toByte(), 0, 0, 34))
                it.setLength(2_500_000_000)
            }
            var written = 0L
            TagEmbed.copy(file, object : OutputStream() {
                override fun write(b: Int) { written++ }
                override fun write(b: ByteArray, off: Int, len: Int) { written += len }
            }, song)
            assertTrue("$written", written > file.length())
        } finally { file.delete() }
    }
}
