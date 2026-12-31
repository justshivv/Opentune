package com.opentune.data.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class DolbyAudioTest {
    @Test fun namesEachDolbyFormatHoweverItIsWritten() {
        assertEquals("eac3", DolbyAudio.codecOf("audio/eac3"))
        assertEquals("eac3", DolbyAudio.codecOf("ec-3"))
        assertEquals("eac3", DolbyAudio.codecOf("E-AC-3"))
        assertEquals("eac3-joc", DolbyAudio.codecOf("audio/eac3-joc"))
        assertEquals("eac3-joc", DolbyAudio.codecOf("ec+3"))
        assertEquals("eac3-joc", DolbyAudio.codecOf("Dolby Atmos"))
        assertEquals("ac4", DolbyAudio.codecOf("AC-4"))
        assertEquals("ac3", DolbyAudio.codecOf("audio/ac3"))
        assertNull(DolbyAudio.codecOf("flac"))
        assertNull(DolbyAudio.codecOf("aac"))
    }

    @Test fun findsTheAddonsDolbyQuality() {
        assertEquals("DOLBY_ATMOS", DolbyAudio.tier(listOf("HI_RES_LOSSLESS", "LOSSLESS", "DOLBY_ATMOS")))
        assertEquals("spatial", DolbyAudio.tier(listOf("lossless", "spatial")))
        assertNull(DolbyAudio.tier(listOf("HI_RES_LOSSLESS", "LOSSLESS", "HIGH")))
    }

    private fun bytes(vararg head: Int, size: Int = 64) = ByteArray(size).also { head.forEachIndexed { i, b -> it[i] = b.toByte() } }
    private fun mp4(vararg boxes: String): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 24)); out.write("ftypmp42".toByteArray()); out.write(ByteArray(12))
        boxes.forEach { out.write(byteArrayOf(0, 0, 0, 16)); out.write(it.toByteArray()); out.write(ByteArray(8)) }
        return out.toByteArray()
    }

    @Test fun readsDolbyFromAFilesFirstBytes() {
        assertEquals(DolbyAudio.Header.DOLBY, DolbyAudio.header(bytes(0x0b, 0x77, 0x01)))
        assertEquals(DolbyAudio.Header.DOLBY, DolbyAudio.header(bytes(0xac, 0x41)))
        assertEquals(DolbyAudio.Header.DOLBY, DolbyAudio.header(mp4("moov", "ec-3", "dec3")))
        assertEquals(DolbyAudio.Header.PROTECTED, DolbyAudio.header(mp4("moov", "enca", "sinf", "ec-3")))
        assertEquals(DolbyAudio.Header.NOT_DOLBY, DolbyAudio.header(mp4("moov", "mp4a")))
        assertEquals(DolbyAudio.Header.UNCHECKED, DolbyAudio.header(mp4("mdat")))
        assertEquals(DolbyAudio.Header.NOT_DOLBY, DolbyAudio.header("fLaC".toByteArray() + ByteArray(40)))
        assertEquals(DolbyAudio.Header.NOT_DOLBY, DolbyAudio.header("<html><body>Not found</body></html>".toByteArray()))
        assertEquals(DolbyAudio.Header.NOT_DOLBY, DolbyAudio.header(bytes(0xff, 0xfb, 0x90)))
        assertEquals(DolbyAudio.Header.UNCHECKED, DolbyAudio.header(bytes(0x1a, 0x45, 0xdf, 0xa3)))
    }

    @Test fun anAddonCanNameADolbyStream() {
        val atmos = AddonProtocol.stream("""{"url":"https://cdn.example/a.mp4","codec":"ec+3"}""")
        assertEquals("eac3-joc", atmos.codec); assertTrue(atmos.dolby); assertFalse(atmos.lossless)
        assertEquals("eac3", AddonProtocol.stream("""{"url":"https://cdn.example/a.mp4","mimeType":"audio/eac3"}""").codec)
        assertEquals("eac3", AddonProtocol.stream("""{"url":"https://cdn.example/track.ec3"}""").codec)
        assertEquals("ac4", AddonProtocol.stream("""{"url":"https://cdn.example/track.ac4"}""").codec)
        assertEquals("eac3-joc", AddonProtocol.stream("""{"url":"https://cdn.example/a.m3u8","quality":"DOLBY_ATMOS"}""").codec)
        // Downloads keep to lossless files: no Dolby file has an extension to be saved under.
        assertNull(atmos.extension)
    }

    @Test fun dolbyRanksAboveEveryLosslessFile() {
        assertTrue(AddonResolver.qualityScore(null, 48000, "eac3-joc") > AddonResolver.qualityScore(32, 768000, "flac"))
        assertEquals(24L * 96000, AddonResolver.qualityScore(24, 96000, "flac"))
        assertEquals(24L * 96000, AddonResolver.qualityScore(24, 96000))
    }
}
