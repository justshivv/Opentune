package com.opentune.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.core.content.ContextCompat
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.DataSaver
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Whether to save data right now: the one answer everything that fetches ahead of need asks
 * (how far the player buffers, how much of the songs ahead is readied, which covers are kept).
 *
 * Saving means Data saver is set to Always; or it's set to On mobile data (the default) and the
 * network in use is metered (mobile data, or a Wi-Fi Android counts as metered, such as another
 * phone's hotspot; a VPN counts as the network under it) or Android's own Data Saver is on for
 * the app. Off means off, whatever the network or Android's Data Saver.
 *
 * Kept up to date as things change, not polled: the default network's callback, Android's
 * Data Saver broadcast and the setting itself each work it out again. [saving] is a field read,
 * cheap enough for the player's load control to ask several times a second.
 */
object DataPolicy {
    private val _now = MutableStateFlow(false)
    /** [saving], to follow. */
    val now: StateFlow<Boolean> = _now.asStateFlow()

    @Volatile private var metered = false
    @Volatile private var systemSaver = false
    /** The app it was started for; once is enough. */
    private var started = 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var watching = false

    /** True while data should be saved. */
    fun saving(): Boolean = _now.value

    /** The rule itself, for [saving]. */
    fun decide(setting: DataSaver, metered: Boolean, systemSaver: Boolean): Boolean = when (setting) {
        DataSaver.OFF -> false
        DataSaver.MOBILE -> metered || systemSaver
        DataSaver.ALWAYS -> true
    }

    fun init(context: Context) {
        val app = context.applicationContext
        if (started == System.identityHashCode(app)) return
        started = System.identityHashCode(app)
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        metered = AppSettings.onMeteredNetwork()
        systemSaver = systemSaverOn(cm)
        recompute()
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                private var last: Network? = null
                override fun onAvailable(network: Network) {
                    // Another network, or the same one back: what was open before may never answer again.
                    Http.client.connectionPool.evictAll()
                    if (network != last) com.opentune.data.innertube.StreamResolver.onNetworkChanged()
                    last = network
                }
                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) =
                    onNetwork(meteredFrom(networkCapabilities, cm))
                override fun onLost(network: Network) = onNetwork(AppSettings.onMeteredNetwork())
            })
        }
        runCatching {
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) = onSystemSaver(systemSaverOn(cm))
            }, IntentFilter(ConnectivityManager.ACTION_RESTRICT_BACKGROUND_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        if (!watching) {
            watching = true
            scope.launch { AppSettings.playback.map { it.dataSaver }.distinctUntilChanged().collect { recompute() } }
        }
    }

    /** The default network changed: [metered] is what it is now. */
    internal fun onNetwork(metered: Boolean) {
        this.metered = metered
        recompute()
    }

    /** Android's Data Saver was turned on or off for the app. */
    internal fun onSystemSaver(on: Boolean) {
        systemSaver = on
        recompute()
    }

    private fun recompute() {
        _now.value = decide(AppSettings.playback.value.dataSaver, metered, systemSaver)
    }

    /**
     * Whether the default network, as [caps] describe it, is metered. Read off what the callback
     * was handed rather than asked again, which can still answer for the network before; a VPN
     * asks after the network under it, as everywhere else in the app (see [UnmeteredNetwork]).
     */
    private fun meteredFrom(caps: NetworkCapabilities, cm: ConnectivityManager): Boolean =
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) !UnmeteredNetwork.available(cm)
        else !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

    private fun systemSaverOn(cm: ConnectivityManager): Boolean =
        runCatching { cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED }.getOrDefault(false)
}
