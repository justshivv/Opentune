package com.opentune.playback

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class DsfFileTest {
    private fun le32(out: ByteArrayOutputStream, value: Int) {
        for (shift in 0..24 step 8) out.write(value shr shift)
    }
    private fun le64(out: ByteArrayOutputStream, value: Long) {
        for (shift in 0..56 step 8) out.write((value shr shift).toInt())
    }

    private fun dsf(channels: Int = 2, rate: Int = 2_822_400): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("DSD ".encodeToByteArray()); le64(out, 28); le64(out, 0); le64(out, 0)
        out.write("fmt ".encodeToByteArray()); le64(out, 52)
        le32(out, 1); le32(out, 0); le32(out, 2); le32(out, channels)
        le32(out, rate); le32(out, 1); le64(out, rate.toLong() * 60); le32(out, 4096); le32(out, 0)
        out.write("data".encodeToByteArray()); le64(out, 12 + 8192)
        out.write(ByteArray(8192))
        return out.toByteArray()
    }

    @Test
    fun `a dsd64 header reads plainly`() {
        val info = DsfFile.parse(dsf())
        assertNotNull(info)
        assertEquals(2, info!!.channels)
        assertEquals(64, info.dsdRate)
        assertEquals(60_000L, info.durationMs)
        assertEquals(8192L, info.dataBytes)
    }

    @Test
    fun `junk is not dsf`() {
        assertNull(DsfFile.parse(ByteArray(200)))
        assertNull(DsfFile.parse("not a dsf file at all".encodeToByteArray()))
    }
}
