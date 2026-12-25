package com.opentune.playback

import com.opentune.data.settings.BitPerfectOutput
import com.opentune.playback.nativeout.UsbDirect

/**
 * Pure routing decisions for USB DAC events, kept separate from PlaybackService so the
 * failed-open and duplicate-rebuild cases stay testable without Android audio callbacks.
 */
internal object UsbRoutePolicy {
    /**
     * Whether an AudioDeviceAdded callback should rebuild the current output.
     *
     * Direct USB is moved by [UsbDirect.status] transitions instead. A failed direct open
     * sets Failed and closes the claim; the kernel re-registering the DAC makes Android
     * raise this callback, and rebuilding here would retry the same failed open in a loop.
     *
     * With bit-perfect USB off, the preferred USB device is updated without stopping the
     * song, so plugging in a headset does not restart playback.
     */
    fun rebuildOnDevicesAdded(
        devicesListed: Boolean,
        usbAdded: Boolean,
        directMode: Boolean,
        bitPerfectUsbWanted: Boolean,
    ): Boolean = devicesListed && usbAdded && !directMode && bitPerfectUsbWanted

    /**
     * Whether a direct-driver status change means a DAC just became usable after waiting
     * for permission or being plugged in. Other transitions, including Failed -> Ready
     * after a failed open, must not rebuild.
     */
    fun rebuildOnDirectStatus(
        before: UsbDirect.Status?,
        now: UsbDirect.Status?,
        mode: BitPerfectOutput?,
    ): Boolean = mode == BitPerfectOutput.USB_DIRECT &&
        (before is UsbDirect.Status.NeedsPermission || before is UsbDirect.Status.NoDac) &&
        now is UsbDirect.Status.Ready

    /**
     * Whether a newly added output should resume a paused queue. In direct USB
     * mode the DAC reappears whenever playback pauses and hands it back to
     * Android; that is not a newly connected listening device.
     */
    fun resumesOnConnect(
        listeningAdded: Boolean,
        listeningUsbAdded: Boolean,
        directMode: Boolean,
    ): Boolean = listeningAdded && !(directMode && listeningUsbAdded)
}
