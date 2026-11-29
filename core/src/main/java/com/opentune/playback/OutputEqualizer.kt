package com.opentune.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.EqSnapshot
import com.opentune.data.settings.EqualizerSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * The equalizer for each output, with Settings › Equalizer › Each output its own on: wired
 * headphones, every Bluetooth device by its name, a USB DAC and the phone's speaker keep their
 * own curve and headphone correction. A change made on the equalizer page goes to the output
 * playing then; when the sound moves to another, that one's settings come back. One heard for
 * the first time keeps the curve as it is but not the headphone correction, which was measured
 * for other headphones. Runs for the whole app, not only while music plays, so a change made
 * with nothing playing is kept for the right output too.
 */
object OutputEqualizer {
    /** One output, as the equalizer tells them apart. */
    data class Output(val key: String, val name: String)

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var audio: AudioManager? = null
    private var started = false

    /** The output the equalizer as it is now belongs to; null until the first is known. */
    private var appliedKey: String? = null

    /** Removable outputs ([deviceKey]) by when they were connected, the latest first: the fallback's guide. */
    private val connected = ArrayList<String>()

    private val _output = MutableStateFlow<Output?>(null)
    /** Where media plays now, kept up as the route changes; null before [start]. */
    val output: StateFlow<Output?> = _output.asStateFlow()

    private val media by lazy {
        AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    fun start(context: Context) {
        if (started) return
        started = true
        val am = context.applicationContext.getSystemService(AudioManager::class.java) ?: return
        audio = am
        am.registerAudioDeviceCallback(object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) { noteConnected(added.orEmpty().toList()); sync() }
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) {
                removed.orEmpty().forEach { connected.remove(deviceKey(it)) }
                sync()
            }
        }, main)
        // The route can move without a device coming or going: picked in the system's output
        // switcher, or taken by the device just connected once playing starts. Every change in
        // what plays (here or in another app) is a moment to look again.
        am.registerAudioPlaybackCallback(object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) = sync()
        }, main)
        scope.launch { AppSettings.equalizer.collect { sync() } }
    }

    /** Where the sound goes now; null before [start]. */
    fun current(): Output? = audio?.let { route(it, connected) }

    /**
     * The output media is routed to: the one Android names for media where it says (API 33 on),
     * else the connected output Android would pick (see [pick]).
     */
    internal fun route(am: AudioManager, connected: List<String>): Output {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val routed = runCatching { am.getAudioDevicesForAttributes(media) }.getOrNull().orEmpty()
                .firstOrNull { kindOf(it) != null }
            if (routed != null) return outputOf(routed)
        }
        return outputOf(pick(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).orEmpty().toList(), connected))
    }

    /** Puts outputs just connected first in [connected]; those connected together in [pick]'s order. */
    private fun noteConnected(added: List<AudioDeviceInfo>) {
        added.filter { kindOf(it).let { k -> k != null && k != Kind.SPEAKER } }
            .sortedBy { kindOf(it)!!.ordinal }
            .asReversed()
            .forEach { d -> val key = deviceKey(d); connected.remove(key); connected.add(0, key) }
    }

    internal fun deviceKey(d: AudioDeviceInfo) = "${d.type}:${runCatching { d.productName }.getOrNull()}:${d.id}"

    private fun sync() {
        val output = current() ?: return
        _output.value = output
        val eq = AppSettings.equalizer.value
        if (!eq.perOutput) { appliedKey = output.key; return }
        val next = step(eq, appliedKey, output.key)
        appliedKey = output.key
        if (next == eq) return
        val switched = next.snapshot() != eq.snapshot()
        AppSettings.updateEqualizer { next }
        if (switched) com.opentune.data.Pills.info(com.opentune.i18n.Tr.f("Equalizer for {0}", output.name))
    }

    /**
     * The equalizer after [eq] was seen on output [now], having belonged to [before]: on the same
     * output, its settings are kept for it; on another, that one's come back (or, for one not
     * heard before, the curve as it is without the headphone correction).
     */
    internal fun step(eq: EqualizerSettings, before: String?, now: String): EqualizerSettings {
        if (before == now) {
            val mine = eq.snapshot()
            return if (eq.outputs[now] == mine) eq else eq.copy(outputs = eq.outputs + (now to mine))
        }
        val target: EqSnapshot = eq.outputs[now] ?: eq.snapshot().copy(headphone = null)
        // What was playing keeps its settings too, in case they weren't saved yet.
        val kept = if (before != null) eq.outputs + (before to eq.snapshot()) else eq.outputs
        return eq.with(target).copy(outputs = kept + (now to target))
    }

    /** The kinds of output that keep their own settings, in the order the fallback prefers them. */
    internal enum class Kind { BLUETOOTH, USB, WIRED, SPEAKER }

    internal fun kindOf(d: AudioDeviceInfo): Kind? = when (d.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_HEARING_AID -> Kind.BLUETOOTH
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> Kind.USB
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> Kind.WIRED
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> Kind.SPEAKER
        else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            (d.type == AudioDeviceInfo.TYPE_BLE_HEADSET || d.type == AudioDeviceInfo.TYPE_BLE_SPEAKER)) Kind.BLUETOOTH else null
    }

    /**
     * Of the connected [devices], the one Android sends media to, where it doesn't say: from
     * Android 11 the output connected last ([connected], the latest first) among Bluetooth, USB
     * and wired ones, as its audio policy does; before that, or for outputs connected before the
     * app started, Bluetooth, then USB, then wired. Null for the speaker.
     */
    internal fun pick(devices: List<AudioDeviceInfo>, connected: List<String>): AudioDeviceInfo? {
        val removable = devices.filter { kindOf(it).let { k -> k != null && k != Kind.SPEAKER } }
        if (removable.isEmpty()) return null
        val latest = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R)
            removable.filter { deviceKey(it) in connected }.minByOrNull { connected.indexOf(deviceKey(it)) } else null
        return latest ?: removable.minBy { kindOf(it)!!.ordinal }
    }

    /** [device] as the equalizer tells outputs apart; the phone's speaker for none. */
    internal fun outputOf(device: AudioDeviceInfo?): Output {
        fun name(fallback: String) = runCatching { device?.productName }.getOrNull()?.toString()?.trim()?.takeIf(String::isNotEmpty) ?: fallback
        return when (device?.let(::kindOf)) {
            Kind.BLUETOOTH -> name("Bluetooth").let { Output("bt:$it", it) }
            Kind.USB -> name("USB audio").let { Output("usb:$it", it) }
            Kind.WIRED -> Output("wired", com.opentune.i18n.Tr.t("Headphones"))
            else -> Output("speaker", com.opentune.i18n.Tr.t("Phone speaker"))
        }
    }
}
