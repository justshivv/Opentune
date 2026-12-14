package com.opentune.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DopPackerTest {
    @Test
    fun `markers alternate and dsd bytes ride below`() {
        val packed = DopPacker.pack(listOf(byteArrayOf(0x11, 0x22, 0x33, 0x44)))
        assertEquals(6, packed.size)
        assertEquals(0x22.toByte(), packed[0])
        assertEquals(0x11.toByte(), packed[1])
        assertEquals(0x05.toByte(), packed[2])
        assertEquals(0xFA.toByte(), packed[5])
    }

    @Test
    fun `dsd64 carrier is 176400`() {
        assertEquals(176_400, DopPacker.carrierRateHz(2_822_400))
    }

    @Test
    fun `dsf blocks split back per channel`() {
        val data = ByteArray(16) { it.toByte() }
        val channels = DopPacker.deinterleaveDsf(data, channels = 2, blockSize = 4)
        assertTrue(channels[0].contentEquals(byteArrayOf(0, 1, 2, 3, 8, 9, 10, 11)))
        assertTrue(channels[1].contentEquals(byteArrayOf(4, 5, 6, 7, 12, 13, 14, 15)))
    }
}
