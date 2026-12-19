package com.opentune.playback.nativeout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbAudioDescriptorsTest {
    private fun bytes(vararg v: Int) = v.map { it.toByte() }.toByteArray()

    /** A class 2 DAC: one clock, a 16-bit and a 24-bit (in 4 bytes) stereo setting, async with feedback. */
    private val uac2 = listOf(
        bytes(9, 2, 0, 0, 3, 1, 0, 0x80, 50),                 // configuration
        bytes(9, 4, 0, 0, 0, 1, 1, 0x20, 0),                  // interface 0: audio control
        bytes(9, 0x24, 1, 0x00, 0x02, 8, 64, 0, 0),           // header, bcdADC 2.00
        bytes(8, 0x24, 0x0A, 0x29, 3, 7, 0, 0),               // clock source id 0x29
        bytes(9, 4, 1, 0, 0, 1, 2, 0x20, 0),                  // interface 1 alt 0 (idle)
        bytes(9, 4, 1, 1, 2, 1, 2, 0x20, 0),                  // interface 1 alt 1
        bytes(16, 0x24, 1, 2, 0, 1, 1, 0, 0, 0, 2, 3, 0, 0, 0, 0), // AS_GENERAL: PCM, 2 channels
        bytes(6, 0x24, 2, 1, 2, 16),                          // FORMAT_TYPE I: 2 bytes, 16 bits
        bytes(7, 5, 0x01, 0x05, 0x00, 0x02, 1),               // ISO OUT ep 1, async, 512 bytes, interval 1
        bytes(7, 5, 0x81, 0x11, 0x04, 0x00, 4),               // ISO IN ep 0x81, feedback, 4 bytes
        bytes(9, 4, 1, 2, 2, 1, 2, 0x20, 0),                  // interface 1 alt 2
        bytes(16, 0x24, 1, 2, 0, 1, 1, 0, 0, 0, 2, 3, 0, 0, 0, 0),
        bytes(6, 0x24, 2, 1, 4, 24),                          // 4 bytes, 24 bits
        bytes(7, 5, 0x01, 0x05, 0x00, 0x04, 1),               // 1024 bytes
        bytes(7, 5, 0x81, 0x11, 0x04, 0x00, 4),
    ).reduce { a, b -> a + b }

    /** A class 1 DAC: 16-bit stereo at 44.1 and 48 kHz, adaptive, no feedback. */
    private val uac1 = listOf(
        bytes(9, 4, 0, 0, 0, 1, 1, 0, 0),
        bytes(10, 0x24, 1, 0x00, 0x01, 30, 0, 1, 1, 0),       // header, bcdADC 1.00
        bytes(9, 4, 1, 0, 0, 1, 2, 0, 0),
        bytes(9, 4, 1, 1, 1, 1, 2, 0, 0),
        bytes(7, 0x24, 1, 1, 1, 1, 0),                        // AS_GENERAL: PCM
        bytes(14, 0x24, 2, 1, 2, 2, 16, 2, 0x44, 0xAC, 0x00, 0x80, 0xBB, 0x00), // 2 ch, 2 bytes, 16 bits, 44100 & 48000
        bytes(9, 5, 0x02, 0x09, 0xC8, 0x00, 1, 0, 0),         // ISO OUT ep 2, adaptive, 200 bytes
    ).reduce { a, b -> a + b }

    /**
     * A KTMicro "KT USB Audio" headset dongle (31b2:1002): class 1, full speed,
     * 16- and 24-bit stereo playback listing only 48 and 96 kHz, adaptive, with
     * exactly-sized 384/576-byte endpoints. It takes 44.1 kHz even though its
     * descriptor doesn't list it; this is the DAC from the bug report.
     */
    private val ktUsbAudio = listOf(
        bytes(9, 4, 0, 0, 0, 1, 1, 0, 0),                      // interface 0: audio control
        bytes(10, 0x24, 1, 0x00, 0x01, 30, 0, 2, 1, 2),        // header, bcdADC 1.00, two streaming interfaces
        bytes(9, 4, 1, 0, 0, 1, 2, 0, 0),                      // capture interface 1 alt 0
        bytes(9, 4, 1, 1, 1, 1, 2, 0, 0),                      // capture alt 1
        bytes(7, 0x24, 1, 4, 1, 1, 0),                         // AS_GENERAL: PCM
        bytes(11, 0x24, 2, 1, 1, 2, 16, 1, 0x80, 0xBB, 0x00),  // 1 ch, 16 bits, 48000
        bytes(9, 5, 0x81, 0x05, 0x60, 0x00, 1, 0, 0),          // ISO IN ep 1, async, 96 bytes
        bytes(9, 4, 2, 0, 0, 1, 2, 0, 0),                      // playback interface 2 alt 0
        bytes(9, 4, 2, 1, 1, 1, 2, 0, 0),                      // playback alt 1
        bytes(7, 0x24, 1, 5, 1, 1, 0),                         // AS_GENERAL: PCM
        bytes(14, 0x24, 2, 1, 2, 2, 16, 2, 0x80, 0xBB, 0x00, 0x00, 0x77, 0x01), // 2 ch, 16 bits, 48000 & 96000
        bytes(9, 5, 0x01, 0x09, 0x80, 0x01, 1, 0, 0),          // ISO OUT ep 1, adaptive, 384 bytes
        bytes(7, 0x25, 1, 0x01, 0, 0, 0),                      // EP_GENERAL: Sampling Frequency control
        bytes(9, 4, 2, 2, 1, 1, 2, 0, 0),                      // playback alt 2
        bytes(7, 0x24, 1, 5, 1, 1, 0),
        bytes(14, 0x24, 2, 1, 2, 3, 24, 2, 0x80, 0xBB, 0x00, 0x00, 0x77, 0x01), // 2 ch, 24 bits, same rates
        bytes(9, 5, 0x01, 0x09, 0x40, 0x02, 1, 0, 0),          // 576 bytes
        bytes(7, 0x25, 1, 0x01, 0, 0, 0),                      // EP_GENERAL: Sampling Frequency control
    ).reduce { a, b -> a + b }

    /** A class 1 DAC that clocks itself (async), lists only 48 kHz and has room to spare. */
    private val uac1Async = listOf(
        bytes(9, 4, 0, 0, 0, 1, 1, 0, 0),
        bytes(10, 0x24, 1, 0x00, 0x01, 30, 0, 1, 1, 0),
        bytes(9, 4, 1, 0, 0, 1, 2, 0, 0),
        bytes(9, 4, 1, 1, 1, 1, 2, 0, 0),
        bytes(7, 0x24, 1, 1, 1, 1, 0),
        bytes(11, 0x24, 2, 1, 2, 2, 16, 1, 0x80, 0xBB, 0x00),
        bytes(9, 5, 0x01, 0x05, 0xE8, 0x03, 1, 0, 0),          // ISO OUT ep 1, async, 1000 bytes
    ).reduce { a, b -> a + b }

    /** Adaptive, lists only 48 kHz, and has no EP_GENERAL Sampling Frequency control. */
    private val adaptiveNoControl = listOf(
        bytes(9, 4, 0, 0, 0, 1, 1, 0, 0),
        bytes(10, 0x24, 1, 0x00, 0x01, 30, 0, 1, 1, 0),
        bytes(9, 4, 1, 0, 0, 1, 2, 0, 0),
        bytes(9, 4, 1, 1, 1, 1, 2, 0, 0),
        bytes(7, 0x24, 1, 1, 1, 1, 0),
        bytes(11, 0x24, 2, 1, 2, 2, 16, 1, 0x80, 0xBB, 0x00),
        bytes(9, 5, 0x01, 0x09, 0x80, 0x01, 1, 0, 0),          // adaptive, 384 bytes
    ).reduce { a, b -> a + b }

    /** Synchronous, locked to the bus clock: an unlisted rate must not be asked of it. */
    private val synchronousDac = listOf(
        bytes(9, 4, 0, 0, 0, 1, 1, 0, 0),
        bytes(10, 0x24, 1, 0x00, 0x01, 30, 0, 1, 1, 0),
        bytes(9, 4, 1, 0, 0, 1, 2, 0, 0),
        bytes(9, 4, 1, 1, 1, 1, 2, 0, 0),
        bytes(7, 0x24, 1, 1, 1, 1, 0),
        bytes(11, 0x24, 2, 1, 2, 2, 16, 1, 0x80, 0xBB, 0x00),
        bytes(9, 5, 0x01, 0x0D, 0x80, 0x01, 1, 0, 0),          // synchronous, 384 bytes
        bytes(7, 0x25, 1, 0x01, 0, 0, 0),
    ).reduce { a, b -> a + b }

    /** Asynchronous, exactly 48 frames per packet at 48 kHz (192 bytes). */
    private val asyncExactDac = listOf(
        bytes(9, 4, 0, 0, 0, 1, 1, 0, 0),
        bytes(10, 0x24, 1, 0x00, 0x01, 30, 0, 1, 1, 0),
        bytes(9, 4, 1, 0, 0, 1, 2, 0, 0),
        bytes(9, 4, 1, 1, 1, 1, 2, 0, 0),
        bytes(7, 0x24, 1, 1, 1, 1, 0),
        bytes(11, 0x24, 2, 1, 2, 2, 16, 1, 0x80, 0xBB, 0x00),
        bytes(9, 5, 0x01, 0x05, 0xC0, 0x00, 1, 0, 0),          // async, 192 bytes
        bytes(7, 0x25, 1, 0x01, 0, 0, 0),
    ).reduce { a, b -> a + b }

    /** A class 1 continuous range: 44.1 through 96 kHz. */
    private val continuousDac = listOf(
        bytes(9, 4, 0, 0, 0, 1, 1, 0, 0),
        bytes(10, 0x24, 1, 0x00, 0x01, 30, 0, 1, 1, 0),
        bytes(9, 4, 1, 0, 0, 1, 2, 0, 0),
        bytes(9, 4, 1, 1, 1, 1, 2, 0, 0),
        bytes(7, 0x24, 1, 1, 1, 1, 0),
        bytes(14, 0x24, 2, 1, 2, 2, 16, 0, 0x44, 0xAC, 0x00, 0x00, 0x77, 0x01), // count 0, 44100..96000
        bytes(9, 5, 0x01, 0x09, 0x80, 0x01, 1, 0, 0),
        bytes(7, 0x25, 1, 0x01, 0, 0, 0),
    ).reduce { a, b -> a + b }

    @Test fun readsAClassTwoDac() {
        val d = UsbAudioDescriptors.parse(uac2)!!
        assertEquals(2, d.uacVersion)
        assertEquals(0, d.controlInterface)
        assertEquals(listOf(0x29), d.clockSources)
        assertEquals(2, d.streams.size)
        val hi = d.streams[1]
        assertEquals(1, hi.interfaceNumber); assertEquals(2, hi.alternate)
        assertEquals(2, hi.channels); assertEquals(4, hi.subslotBytes); assertEquals(24, hi.bits)
        assertEquals(0x01, hi.endpoint); assertEquals(1024, hi.maxPacket); assertEquals(1, hi.sync)
        assertEquals(0x81, hi.feedbackEndpoint); assertEquals(4, hi.feedbackPacket)
        assertEquals(8, UsbAudioDescriptors.packetsPerMs(hi, highSpeed = true))
    }

    @Test fun picksTheNarrowestSettingThatHoldsTheBits() {
        val d = UsbAudioDescriptors.parse(uac2)!!
        assertEquals(16, UsbAudioDescriptors.choose(d, 2, 16, 44_100)!!.bits)
        assertEquals(24, UsbAudioDescriptors.choose(d, 2, 24, 96_000)!!.bits)
        assertNull(UsbAudioDescriptors.choose(d, 2, 32, 96_000))
    }

    @Test fun readsAClassOneDacAndItsRates() {
        val d = UsbAudioDescriptors.parse(uac1)!!
        assertEquals(1, d.uacVersion)
        val s = d.streams.single()
        assertEquals(listOf(44_100, 48_000), s.rates)
        assertEquals(0x02, s.endpoint); assertEquals(200, s.maxPacket); assertEquals(2, s.sync); assertEquals(0, s.feedbackEndpoint)
        assertNotNull(UsbAudioDescriptors.choose(d, 2, 16, 48_000))
        // A rate the endpoint can't carry isn't asked of it.
        assertNull(UsbAudioDescriptors.choose(d, 2, 16, 96_000))
    }

    @Test fun asksAKtMicroDacForAnUnlistedRate() {
        val d = UsbAudioDescriptors.parse(ktUsbAudio)!!
        assertEquals(1, d.uacVersion)
        // Its descriptor lists only 48 and 96 kHz, but the adaptive endpoint takes 44.1.
        val s16 = UsbAudioDescriptors.choose(d, 2, 16, 44_100)!!
        assertEquals(16, s16.bits); assertEquals(0x01, s16.endpoint); assertEquals(2, s16.sync)
        val s24 = UsbAudioDescriptors.choose(d, 2, 24, 44_100)!!
        assertEquals(24, s24.bits)
        // Exactly-sized 96 kHz packets (384 and 576 bytes) must fit too.
        assertEquals(16, UsbAudioDescriptors.choose(d, 2, 16, 96_000)!!.bits)
        assertEquals(24, UsbAudioDescriptors.choose(d, 2, 24, 96_000)!!.bits)
        // A rate the endpoint cannot carry is still refused.
        assertNull(UsbAudioDescriptors.choose(d, 2, 16, 192_000))
        assertNull(UsbAudioDescriptors.choose(d, 2, 24, 192_000))
    }

    @Test fun adaptivePacketsAreExactlySized() {
        val d = UsbAudioDescriptors.parse(ktUsbAudio)!!
        val s = d.streams.first { it.bits == 16 }
        assertEquals(96, UsbAudioDescriptors.exactFramesPerPacket(96_000, s, highSpeed = false))
        assertEquals(96, UsbAudioDescriptors.framesPerPacketCeil(96_000, s, highSpeed = false))
    }

    @Test fun doesNotForceARateOnAnAsynchronousDac() {
        val d = UsbAudioDescriptors.parse(uac1Async)!!
        assertNotNull(UsbAudioDescriptors.choose(d, 2, 16, 48_000))
        assertNull(UsbAudioDescriptors.choose(d, 2, 16, 44_100))
    }

    @Test fun onlyAnAdaptiveEndpointWithFrequencyControlTakesAnUnlistedRate() {
        val noControl = UsbAudioDescriptors.parse(adaptiveNoControl)!!
        assertNull(UsbAudioDescriptors.choose(noControl, 2, 16, 44_100))
        assertNotNull(UsbAudioDescriptors.choose(noControl, 2, 16, 48_000))

        val synchronous = UsbAudioDescriptors.parse(synchronousDac)!!
        assertNull(UsbAudioDescriptors.choose(synchronous, 2, 16, 44_100))

        val kt = UsbAudioDescriptors.parse(ktUsbAudio)!!
        assertNotNull(UsbAudioDescriptors.choose(kt, 2, 16, 44_100))
    }

    @Test fun anAsynchronousExactFitKeepsItsFeedbackHeadroom() {
        val async = UsbAudioDescriptors.parse(asyncExactDac)!!
        // 48 frames exactly fit 192 bytes, but the async clock needs the spare frame.
        assertNull(UsbAudioDescriptors.choose(async, 2, 16, 48_000))
        // The adaptive KT at the same exact size still fits.
        val kt = UsbAudioDescriptors.parse(ktUsbAudio)!!
        assertNotNull(UsbAudioDescriptors.choose(kt, 2, 16, 96_000))
    }

    @Test fun discreteRatesAreNotARange() {
        val d = UsbAudioDescriptors.parse(ktUsbAudio)!!
        val s = d.streams.first { it.bits == 16 }
        assertFalse(s.ratesContinuous)
        assertTrue(s.lists(48_000))
        assertTrue(s.lists(96_000))
        assertFalse(s.lists(88_200))

        val continuous = UsbAudioDescriptors.parse(continuousDac)!!
        val c = continuous.streams.single()
        assertTrue(c.ratesContinuous)
        assertTrue(c.lists(88_200))
        assertNotNull(UsbAudioDescriptors.choose(continuous, 2, 16, 88_200))
    }

    @Test fun readBackMustBeAWholeRate() {
        val fortyFour = bytes(0x44, 0xAC, 0x00)
        val fortyEight = bytes(0x80, 0xBB, 0x00)
        assertEquals(44_100, UsbAudioDescriptors.rateFromReadBack(fortyFour, 3)!!)
        assertEquals(48_000, UsbAudioDescriptors.rateFromReadBack(fortyEight, 3)!!)
        assertTrue(UsbAudioDescriptors.readBackConfirms(fortyFour, 3, 44_100))
        assertFalse(UsbAudioDescriptors.readBackConfirms(fortyEight, 3, 44_100))
        assertFalse(UsbAudioDescriptors.readBackConfirms(bytes(0x44, 0xAC), 2, 44_100))
        assertNull(UsbAudioDescriptors.rateFromReadBack(bytes(0x44, 0xAC), 2))
        assertNull(UsbAudioDescriptors.rateFromReadBack(ByteArray(0), 3))
    }

    @Test fun listedRatesSendSetCurEvenWithoutTheFrequencyControlBit() {
        val noControl = UsbAudioDescriptors.parse(adaptiveNoControl)!!.streams.single()
        assertFalse(noControl.frequencyControl)
        val listed = UsbDirect.rateRequestFor(noControl, 48_000)
        assertNotNull(listed)
        assertFalse(listed!!.verifyReadBack)
        // An unlisted rate without the control bit is still refused.
        assertNull(UsbDirect.rateRequestFor(noControl, 44_100))

        val kt = UsbAudioDescriptors.parse(ktUsbAudio)!!.streams.first { it.bits == 16 }
        assertFalse(UsbDirect.rateRequestFor(kt, 48_000)!!.verifyReadBack)
        assertTrue(UsbDirect.rateRequestFor(kt, 44_100)!!.verifyReadBack)
    }

    @Test fun aFloatCarrierTries24Then16OnlyForA16BitOrLessSource() {
        val d = UsbAudioDescriptors.parse(uac1)!!
        assertEquals(listOf(24, 16), UsbDirect.directBitDepths(24, sourceBits = 16))
        assertEquals(listOf(16), UsbDirect.directBitDepths(16, sourceBits = 16))
        assertEquals(listOf(24), UsbDirect.directBitDepths(24, sourceBits = 24))
        assertEquals(listOf(24), UsbDirect.directBitDepths(24, sourceBits = 32))
        val setting = UsbDirect.directBitDepths(24, sourceBits = 16).firstNotNullOfOrNull {
            UsbAudioDescriptors.choose(d, 2, it, 48_000, highSpeed = false)
        }
        assertEquals(16, setting!!.bits)
        // A 24-bit master on a 16-bit-only DAC falls back to Android instead of being
        // requantized to 16 and reported as bit-perfect.
        val bitPerfect = UsbDirect.directBitDepths(24, sourceBits = 24).firstNotNullOfOrNull {
            UsbAudioDescriptors.choose(d, 2, it, 48_000, highSpeed = false)
        }
        assertNull(bitPerfect)
    }

    @Test fun aSixteenBitDirectSessionIsNotReusedForA24BitMaster() {
        // 16-bit source opened a 16-bit session on a 16-bit-only DAC; a 24-bit master
        // with a float carrier must reopen (and fall back) instead of staying 16-bit.
        assertFalse(UsbDirect.canReuseDirectSession(carrierBits = 24, sessionBits = 16, sourceBits = 24))
        assertTrue(UsbDirect.canReuseDirectSession(carrierBits = 24, sessionBits = 24, sourceBits = 24))
        assertTrue(UsbDirect.canReuseDirectSession(carrierBits = 16, sessionBits = 16, sourceBits = 16))
    }
}
