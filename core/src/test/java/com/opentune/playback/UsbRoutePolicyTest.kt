package com.opentune.playback

import com.opentune.data.settings.BitPerfectOutput
import com.opentune.playback.nativeout.UsbDirect
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbRoutePolicyTest {
    @Test fun failedOpenDoesNotRebuildOnNextDeviceAdded() {
        val failed = UsbDirect.Status.Failed("KT USB Audio", "The DAC stayed at 48 kHz")
        // A failed open releases the claim; the kernel re-registers the DAC and Android
        // raises another audio-device-added callback. That must not trigger a retry loop.
        assertFalse(UsbRoutePolicy.rebuildOnDevicesAdded(
            devicesListed = true,
            usbAdded = true,
            directMode = true,
            bitPerfectUsbWanted = false,
        ))
        // Nor should the status flow see Failed as a fresh DAC ready to open.
        assertFalse(UsbRoutePolicy.rebuildOnDirectStatus(
            UsbDirect.Status.Streaming("KT USB Audio", 48_000, 24), failed, BitPerfectOutput.USB_DIRECT,
        ))
        assertFalse(UsbRoutePolicy.rebuildOnDirectStatus(
            failed, UsbDirect.Status.Ready("KT USB Audio"), BitPerfectOutput.USB_DIRECT,
        ))
    }

    @Test fun directDacBecomingReadyAfterWaitingRebuildsOnce() {
        assertTrue(UsbRoutePolicy.rebuildOnDirectStatus(
            UsbDirect.Status.NoDac, UsbDirect.Status.Ready("KT USB Audio"), BitPerfectOutput.USB_DIRECT,
        ))
        assertTrue(UsbRoutePolicy.rebuildOnDirectStatus(
            UsbDirect.Status.NeedsPermission("KT USB Audio"), UsbDirect.Status.Ready("KT USB Audio"), BitPerfectOutput.USB_DIRECT,
        ))
        assertFalse(UsbRoutePolicy.rebuildOnDirectStatus(
            UsbDirect.Status.NoDac, UsbDirect.Status.Ready("KT USB Audio"), BitPerfectOutput.OFF,
        ))
        assertFalse(UsbRoutePolicy.rebuildOnDirectStatus(
            UsbDirect.Status.Ready("KT USB Audio"), UsbDirect.Status.Ready("KT USB Audio"), BitPerfectOutput.USB_DIRECT,
        ))
        // Pausing the direct output hands the DAC to Android (Streaming -> Ready) and
        // resuming claims it again (Ready -> Streaming): neither should rebuild the player.
        assertFalse(UsbRoutePolicy.rebuildOnDirectStatus(
            UsbDirect.Status.Streaming("KT USB Audio", 48_000, 24),
            UsbDirect.Status.Ready("KT USB Audio"),
            BitPerfectOutput.USB_DIRECT,
        ))
        assertFalse(UsbRoutePolicy.rebuildOnDirectStatus(
            UsbDirect.Status.Ready("KT USB Audio"),
            UsbDirect.Status.Streaming("KT USB Audio", 48_000, 24),
            BitPerfectOutput.USB_DIRECT,
        ))
    }

    @Test fun parkedDirectDacReappearingDoesNotResumeAPausedQueue() {
        // The direct driver hands the DAC back on pause; Android re-adds it as a listening output.
        assertFalse(UsbRoutePolicy.resumesOnConnect(listeningAdded = true, listeningUsbAdded = true, directMode = true))
        // Other listening devices still resume in direct mode, and USB resumes normally otherwise.
        assertTrue(UsbRoutePolicy.resumesOnConnect(listeningAdded = true, listeningUsbAdded = false, directMode = true))
        assertTrue(UsbRoutePolicy.resumesOnConnect(listeningAdded = true, listeningUsbAdded = true, directMode = false))
        assertFalse(UsbRoutePolicy.resumesOnConnect(listeningAdded = false, listeningUsbAdded = false, directMode = false))
    }

    @Test fun usbHeadsetPlugInWithBitPerfectOffDoesNotRestartTheSong() {
        assertFalse(UsbRoutePolicy.rebuildOnDevicesAdded(
            devicesListed = true,
            usbAdded = true,
            directMode = false,
            bitPerfectUsbWanted = false,
        ))
    }

    @Test fun bitPerfectUsbStillRebuildsWhenAUsbDacAppears() {
        assertTrue(UsbRoutePolicy.rebuildOnDevicesAdded(
            devicesListed = true,
            usbAdded = true,
            directMode = false,
            bitPerfectUsbWanted = true,
        ))
        assertFalse(UsbRoutePolicy.rebuildOnDevicesAdded(
            devicesListed = false,
            usbAdded = true,
            directMode = false,
            bitPerfectUsbWanted = true,
        ))
    }
}
