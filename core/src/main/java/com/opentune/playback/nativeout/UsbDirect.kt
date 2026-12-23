package com.opentune.playback.nativeout

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.opentune.data.DebugLog as Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * OpenTune driving a USB DAC itself: it finds the DAC, asks for permission to
 * use it, takes its audio interfaces from Android (so nothing else plays on
 * it meanwhile), sets the DAC to each track's sample rate, picks the stream
 * format that carries the track's bits whole, and hands the native side (see
 * usb_iso.cpp) the endpoint to stream on. Works on any Android version the app
 * runs on, not only 14+.
 */
object UsbDirect {
    sealed interface Status {
        data object Off : Status
        data object NoDac : Status
        data class NeedsPermission(val device: String) : Status
        data class Ready(val device: String) : Status
        data class Streaming(val device: String, val rate: Int, val bits: Int) : Status
        data class Failed(val device: String, val why: String) : Status
    }

    private val _status = MutableStateFlow<Status>(Status.Off)
    val status: StateFlow<Status> = _status.asStateFlow()

    /** Calls from the main thread are queued here so they never wait on a USB control transfer. */
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "UsbDirect").apply { isDaemon = true }
    }
    private fun onWorker(block: () -> Unit) {
        worker.execute {
            runCatching(block).onFailure { Log.w(TAG, "USB driver task failed", it) }
        }
    }

    /** Bumped around [open] so a queued refresh cannot overwrite the result of a newer open. */
    @Volatile private var statusVersion = 0L

    private const val PERMISSION = "com.opentune.USB_DAC_PERMISSION"
    private var app: Context? = null
    private var usb: UsbManager? = null
    @Volatile var wanted = false
        private set

    // The DAC in use, held open between songs.
    private var device: UsbDevice? = null
    private var connection: UsbDeviceConnection? = null
    private var described: UsbAudioDescriptors.Device? = null
    private val claimed = mutableListOf<UsbInterface>()
    private var rateSet = 0
    private var rateEndpoint = 0
    private var nextSessionId = 0L
    private var currentSessionId = 0L

    /** What a parked DAC was, kept so a seek while paused can prepare a new stream without claiming it again. */
    private class Parked(
        val deviceId: Int,
        val described: UsbAudioDescriptors.Device,
        val highSpeed: Boolean,
    )
    private var parked: Parked? = null

    fun init(context: Context) {
        val c = context.applicationContext
        app = c
        usb = c.getSystemService(UsbManager::class.java)
        val filter = IntentFilter().apply {
            addAction(PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        askedFor = null
                        onWorker {
                            synchronized(this@UsbDirect) {
                                close()
                                refreshNow()
                            }
                        }
                    }
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> onWorker {
                        synchronized(this@UsbDirect) {
                            refreshNow()
                            // A DAC plugged in while the direct driver is chosen: Android is asked for it
                            // straight away, not only from Settings, so the song can move onto it.
                            if (_status.value is Status.NeedsPermission) askOnce()
                        }
                    }
                    else -> refresh()
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) c.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") c.registerReceiver(receiver, filter)
    }

    fun setWanted(on: Boolean) {
        wanted = on
        if (!on) _status.value = Status.Off
        val version = statusVersion
        onWorker {
            if (on) {
                synchronized(this) {
                    if (wanted && statusVersion == version) refreshNow()
                }
            } else {
                synchronized(this) {
                    // If a stream is still open, let its output stop and close first
                    // (see idle), so interfaces are released with no URBs in flight.
                    if (!wanted && currentSessionId == 0L) close()
                }
            }
        }
    }

    /** A USB device with an audio streaming interface: a DAC, or a headset with one inside. */
    private fun findDac(): UsbDevice? = usb?.deviceList?.values?.firstOrNull { d ->
        (0 until d.interfaceCount).any { d.getInterface(it).let { i -> i.interfaceClass == UsbConstants.USB_CLASS_AUDIO && i.interfaceSubclass == 2 } }
    }

    private fun name(d: UsbDevice) = d.productName?.takeIf { it.isNotBlank() } ?: d.manufacturerName ?: "USB DAC"

    fun refresh() {
        val version = statusVersion
        onWorker {
            synchronized(this) {
                if (wanted && statusVersion == version) refreshNow()
            }
        }
    }

    private fun refreshNow() {
        if (!wanted) return
        val d = findDac()
        _status.value = when {
            d == null -> Status.NoDac
            usb?.hasPermission(d) != true -> Status.NeedsPermission(name(d))
            _status.value is Status.Streaming -> _status.value
            else -> Status.Ready(name(d))
        }
    }

    /** The DAC Android has been asked about since it was plugged in, so it's asked once and not at every song. */
    @Volatile private var askedFor: Int? = null

    private fun askOnce() {
        val d = findDac() ?: return
        if (askedFor == d.deviceId) return
        askedFor = d.deviceId
        requestPermission()
    }

    /** Asks Android for the DAC; the answer comes back through [refresh]. */
    fun requestPermission() {
        val c = app ?: return
        val d = findDac() ?: return
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
        val intent = PendingIntent.getBroadcast(c, 0, Intent(PERMISSION).setPackage(c.packageName), flags)
        usb?.requestPermission(d, intent)
    }

    /** What a stream for one song needs: the open connection and the setting chosen. */
    class Session internal constructor(
        val id: Long,
        val fd: Int,
        val setting: UsbAudioDescriptors.StreamSetting,
        val highSpeed: Boolean,
        val rate: Int,
        val deviceName: String,
        internal val channels: Int,
        internal val requestedBits: Int,
        internal val sourceBits: Int,
        /** Prepared from a parked DAC without claiming it yet; [claim] opens the stream when playback starts. */
        internal val prepared: Boolean = false,
    )

    /**
     * Gets the DAC ready for a track at [rate] Hz with [bits]-bit samples on
     * [channels] channels: the interface set to a format that holds them, and the
     * DAC's clock set to the rate. A 24-bit request (a float carrier) also accepts
     * a 16-bit setting, so a 16-bit-only DAC still plays directly when Float
     * output is on. Null when there's no DAC, no permission, or it can't take this
     * track; the track then plays through Android as usual.
     */
    @Synchronized
    fun open(rate: Int, channels: Int, bits: Int, sourceBits: Int = 32): Session? {
        statusVersion++
        try {
            parked?.let { return prepareParked(it, rate, channels, bits, sourceBits) }
            return openLocked(rate, channels, bits, sourceBits)
        } finally {
            statusVersion++
        }
    }

    /**
     * A new output made while the DAC is parked (a seek while paused): pick its setting
     * from the last parked connection without claiming the DAC again, so other apps keep it.
     * [claim] opens it when playback actually starts.
     */
    private fun prepareParked(p: Parked, rate: Int, channels: Int, bits: Int, sourceBits: Int): Session? {
        if (!wanted) return null
        val manager = usb ?: return null
        val d = findDac()
        if (d == null) {
            parked = null
            _status.value = Status.NoDac
            return null
        }
        if (d.deviceId != p.deviceId) {
            parked = null
            _status.value = if (manager.hasPermission(d)) Status.Ready(name(d)) else Status.NeedsPermission(name(d))
            if (!manager.hasPermission(d)) askOnce()
            return null
        }
        if (!NativeAudio.loaded) {
            parked = null
            _status.value = Status.Failed(name(d), "NepTune's USB driver didn't load on this phone")
            return null
        }
        if (!manager.hasPermission(d)) {
            _status.value = Status.NeedsPermission(name(d))
            askOnce()
            return null
        }
        val setting = directBitDepths(bits, sourceBits).firstNotNullOfOrNull { depth ->
            UsbAudioDescriptors.choose(p.described, channels, depth, rate, p.highSpeed)
        } ?: run {
            _status.value = Status.Failed(name(d), com.opentune.i18n.Tr.f("No {0}-bit format at {1} kHz", bits, rate / 1000.0))
            return null
        }
        return Session(0, -1, setting, p.highSpeed, rate, name(d), channels, bits, sourceBits, prepared = true)
    }

    /**
     * Claims the parked DAC for an output resuming after a pause, choosing its format again
     * now that playback is starting. Null when it can't be claimed (see [status]).
     */
    @Synchronized
    fun claim(session: Session): Session? {
        statusVersion++
        try {
            val claimed = openLocked(session.rate, session.channels, session.requestedBits, session.sourceBits)
            if (claimed != null) parked = null
            return claimed
        } finally {
            statusVersion++
        }
    }

    private fun openLocked(rate: Int, channels: Int, bits: Int, sourceBits: Int): Session? {
        if (!wanted) return null
        val manager = usb ?: return null
        val d = findDac() ?: run { _status.value = Status.NoDac; return null }
        if (!NativeAudio.loaded) { _status.value = Status.Failed(name(d), "NepTune's USB driver didn't load on this phone"); return null }
        if (!manager.hasPermission(d)) {
            _status.value = Status.NeedsPermission(name(d))
            // Asked for here too, for a DAC that was already plugged in when the app started.
            askOnce()
            return null
        }
        try {
            if (device?.deviceId != d.deviceId || connection == null) {
                close()
                val conn = manager.openDevice(d) ?: error(com.opentune.i18n.Tr.t("Android wouldn't open the DAC"))
                device = d
                connection = conn
                described = UsbAudioDescriptors.parse(conn.rawDescriptors ?: ByteArray(0)) ?: error(com.opentune.i18n.Tr.t("No USB audio description"))
            }
            val conn = connection!!
            val desc = described!!
            // The kernel knows the bus speed; some class 2 dongles run at full speed.
            val speed = NativeAudio.usbSpeed(conn.fileDescriptor)
            val hs = when {
                speed >= 3 -> true
                speed == 2 -> false
                else -> UsbAudioDescriptors.highSpeed(desc)
            }
            val setting = directBitDepths(bits, sourceBits).firstNotNullOfOrNull { depth ->
                UsbAudioDescriptors.choose(desc, channels, depth, rate, hs)
            } ?: run {
                currentSessionId = 0
                _status.value = Status.Failed(name(d), com.opentune.i18n.Tr.f("No {0}-bit format at {1} kHz", bits, rate / 1000.0))
                // Let go of the DAC so Android can route the AudioTrack fallback to it
                // instead of leaving it claimed and playing out of the phone speaker.
                close()
                return null
            }
            Log.i(TAG, "DAC ${name(d)}: ${if (hs) "high" else "full"} speed, ${syncName(setting.sync)}, ${setting.bits}-bit on interface ${setting.interfaceNumber} alt ${setting.alternate}, endpoint ${setting.endpoint}, $rate Hz")
            // The control interface too: with Android's own driver still on it, setting the rate is refused.
            val control = (0 until d.interfaceCount).map(d::getInterface).firstOrNull { it.id == desc.controlInterface && it.alternateSetting == 0 }
            val streaming = (0 until d.interfaceCount).map(d::getInterface).firstOrNull { it.id == setting.interfaceNumber && it.alternateSetting == setting.alternate }
                ?: error(com.opentune.i18n.Tr.t("The DAC's interface wasn't found"))
            for (i in listOfNotNull(control, streaming)) {
                if (claimed.none { it.id == i.id }) {
                    check(conn.claimInterface(i, true)) { com.opentune.i18n.Tr.t("The DAC is busy") }
                    claimed += i
                }
            }
            check(conn.setInterface(streaming)) { com.opentune.i18n.Tr.t("The DAC wouldn't take the format") }
            if (rateSet != rate || rateEndpoint != setting.endpoint) {
                setRate(conn, desc, setting, rate)
                rateSet = rate
                rateEndpoint = setting.endpoint
            }
            val id = ++nextSessionId
            currentSessionId = id
            parked = null
            _status.value = Status.Streaming(name(d), rate, setting.bits)
            return Session(id, conn.fileDescriptor, setting, hs, rate, name(d), channels, bits, sourceBits)
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't open the DAC", e)
            _status.value = Status.Failed(name(d), e.message ?: com.opentune.i18n.Tr.t("The DAC couldn't be opened"))
            close()
            return null
        }
    }

    /**
     * Playback paused: let go of the DAC so Android can route other audio (an
     * incoming call's ringtone) through it. The next [open] claims it again
     * when the direct output resumes.
     */
    @Synchronized
    fun park(session: Session, remember: Boolean = true) {
        if (session.id != currentSessionId) return
        val d = device
        val desc = described
        val snapshot = if (remember && d != null && desc != null) Parked(d.deviceId, desc, session.highSpeed) else null
        _status.value = Status.Ready(session.deviceName)
        close()
        parked = snapshot
        if (wanted) refreshNow() else _status.value = Status.Off
    }

    /** Back to idle between songs: the DAC keeps its setting, the stream stops. */
    @Synchronized
    fun idle(session: Session) {
        if (session.id != currentSessionId) return
        currentSessionId = 0
        val conn = connection ?: return
        val d = device ?: return
        (0 until d.interfaceCount).map(d::getInterface).firstOrNull { it.id == session.setting.interfaceNumber && it.alternateSetting == 0 }
            ?.let { runCatching { conn.setInterface(it) } }
        // The output was switched off while this stream was open: hand the DAC
        // back to the kernel now that the native transfers have stopped.
        if (!wanted) {
            close()
            return
        }
        // The stream is no longer running: don't leave the pipeline saying it is.
        if (_status.value is Status.Streaming) _status.value = Status.Ready(session.deviceName)
    }

    @Synchronized
    fun close() {
        parked = null
        val conn = connection
        val d = device
        // Put the streaming interfaces back to their idle alternate setting first, so
        // Android's own driver can use the DAC again after we let go of it.
        if (conn != null && d != null) {
            for (i in claimed.filter { it.interfaceSubclass == 2 }) {
                (0 until d.interfaceCount).map(d::getInterface)
                    .firstOrNull { it.id == i.id && it.alternateSetting == 0 }
                    ?.let { runCatching { conn.setInterface(it) } }
            }
        }
        // Release streaming interfaces before the control interface. The kernel's
        // snd-usb-audio probe creates the playback stream when the control interface
        // is rebound, and skips streaming interfaces still claimed by usbfs for good.
        // Releasing control first therefore wedges the DAC out of Android's mixer
        // until it's replugged, leaving every fallback AudioTrack on the phone speaker.
        val streaming = claimed.filter { it.interfaceSubclass == 2 }
        val rest = claimed.filter { it.interfaceSubclass != 2 }
        val streamingOk = streaming.map { runCatching { conn?.releaseInterface(it) }.getOrDefault(false) }
        val restOk = rest.map { runCatching { conn?.releaseInterface(it) }.getOrDefault(false) }
        if (claimed.isNotEmpty()) {
            Log.i(TAG, "Released streaming ${streaming.map { it.id }} $streamingOk, then control ${rest.map { it.id }} $restOk")
        }
        claimed.clear()
        runCatching { conn?.close() }
        connection = null
        device = null
        described = null
        rateSet = 0
        rateEndpoint = 0
        currentSessionId = 0
        if (_status.value is Status.Streaming) refreshNow()
    }

    /**
     * The native stream couldn't start after the DAC was opened: let go of it and
     * leave the reason for the Audio Pipeline, instead of staying on Android's mixer
     * without saying why.
     */
    @Synchronized
    fun streamFailed(session: Session, why: String) {
        if (session.id != currentSessionId) return
        Log.w(TAG, "Couldn't stream to ${session.deviceName}: $why")
        _status.value = Status.Failed(session.deviceName, why)
        close()
    }

    /**
     * Sets the DAC's sample rate: on the endpoint for a class 1 DAC, on its
     * clock source for class 2. Read back where the DAC allows, since playing at a
     * rate it didn't take would play the music too fast or too slow.
     */
    private fun setRate(conn: UsbDeviceConnection, desc: UsbAudioDescriptors.Device, s: UsbAudioDescriptors.StreamSetting, rate: Int) {
        if (desc.uacVersion == 2) {
            val clock = desc.clockSources.firstOrNull() ?: error("The DAC has no clock to set")
            val index = (clock shl 8) or desc.controlInterface
            val data = byteArrayOf(rate.toByte(), (rate shr 8).toByte(), (rate shr 16).toByte(), (rate shr 24).toByte())
            check(conn.controlTransfer(0x21, 0x01, 0x0100, index, data, 4, TIMEOUT) == 4) { com.opentune.i18n.Tr.f("The DAC refused {0} kHz", rate / 1000.0) }
            val back = ByteArray(4)
            if (conn.controlTransfer(0xA1, 0x01, 0x0100, index, back, 4, TIMEOUT) == 4) {
                val got = (back[0].toInt() and 0xFF) or ((back[1].toInt() and 0xFF) shl 8) or ((back[2].toInt() and 0xFF) shl 16) or ((back[3].toInt() and 0xFF) shl 24)
                check(got == rate) { com.opentune.i18n.Tr.f("The DAC stayed at {0} kHz", got / 1000.0) }
            }
        } else {
            val request = rateRequestFor(s, rate) ?: error(com.opentune.i18n.Tr.f("The DAC refused {0} kHz", rate / 1000.0))
            val data = byteArrayOf(rate.toByte(), (rate shr 8).toByte(), (rate shr 16).toByte())
            check(conn.controlTransfer(0x22, 0x01, 0x0100, s.endpoint, data, 3, TIMEOUT) == 3) { com.opentune.i18n.Tr.f("The DAC refused {0} kHz", rate / 1000.0) }
            // An unlisted rate is a request, not a guarantee: read it back and fall back
            // if the DAC acknowledged the transfer but stayed on its old clock.
            if (request.verifyReadBack) {
                val back = ByteArray(3)
                val n = conn.controlTransfer(0xA2, 0x81, 0x0100, s.endpoint, back, 3, TIMEOUT)
                check(UsbAudioDescriptors.readBackConfirms(back, n, rate)) {
                    val got = UsbAudioDescriptors.rateFromReadBack(back, n)
                    if (got == null) com.opentune.i18n.Tr.f("The DAC refused {0} kHz", rate / 1000.0)
                    else com.opentune.i18n.Tr.f("The DAC stayed at {0} kHz", got / 1000.0)
                }
            }
        }
    }

    private fun syncName(sync: Int) = when (sync) {
        1 -> "async"
        2 -> "adaptive"
        3 -> "synchronous"
        else -> "unknown sync"
    }

    /** A class 1 rate change always sends SET_CUR; only an unlisted rate needs the control bit and read-back. */
    internal data class RateRequest(val verifyReadBack: Boolean)

    internal fun rateRequestFor(s: UsbAudioDescriptors.StreamSetting, rate: Int): RateRequest? {
        val listed = s.lists(rate)
        if (!listed && !s.frequencyControl) return null
        return RateRequest(verifyReadBack = !listed)
    }

    /**
     * A float carrier asks for 24 bits, but only a source that really is 16-bit or less
     * may be offered as a 16-bit direct setting. A 24-bit master on a 16-bit-only DAC
     * falls back to Android rather than being requantized while reported as bit-perfect.
     */
    internal fun directBitDepths(bits: Int, sourceBits: Int): List<Int> =
        if (bits == 24 && sourceBits <= 16) listOf(24, 16) else listOf(bits)

    /**
     * Whether a direct session at [sessionBits] can carry a new track with [sourceBits]
     * through a [carrierBits]-bit carrier. A 16-bit session opened for a 16-bit source
     * on a 16-bit-only DAC must not be reused for a 24-bit master.
     */
    internal fun canReuseDirectSession(carrierBits: Int, sessionBits: Int, sourceBits: Int): Boolean =
        !(carrierBits == 24 && sourceBits > 16 && sessionBits < 24)

    private const val TAG = "UsbDirect"
    private const val TIMEOUT = 1_000
}
