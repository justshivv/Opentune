package com.opentune.wear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import androidx.core.content.edit
import com.opentune.core.BuildConfig
import com.opentune.data.DebugLog as Log
import com.opentune.data.UpdateCheck
import com.opentune.data.Updater
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The watch app updating itself, as the phone app does: it looks for a newer release on GitHub,
 * downloads the watch APK from it (over Wi-Fi: Wear OS keeps Wi-Fi off while Bluetooth to the
 * phone is up, so it asks for it), checks it against the release's checksums and hands it to
 * Android's installer, which asks the person to confirm. Android itself refuses an APK signed
 * differently from the installed app.
 */
object WatchSelfUpdate {
    private const val TAG = "WatchSelfUpdate"
    private const val PREFS = "watch_update"
    /** How often the automatic check goes online, at most. */
    private const val EVERY_MS = 6L * 60 * 60 * 1000
    private const val WIFI_WAIT_MS = 30_000L

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        /** A newer release with a watch APK is out. */
        data class Found(val version: String) : State
        data class Downloading(val fraction: Float) : State
        data object Installing : State
        data class Failed(val reason: Reason) : State
    }

    enum class Reason { NO_CONNECTION, NO_WATCH_APK, NOT_ALLOWED, DOWNLOAD, INSTALL }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()
    @Volatile private var release: UpdateCheck.Release? = null

    /** Reads the newer version an earlier check found, if this one is still older than it. */
    fun init(context: Context) {
        val known = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("found", null)
        if (known != null && UpdateCheck.isNewer(known, BuildConfig.VERSION_NAME)) _state.value = State.Found(known)
        Updater.clearInstalled(context)
        // How an install ended: a cancelled one can be started again, a failed one says so (it never leaves the screen waiting).
        Updater.onInstallResult = { status ->
            if (_state.value is State.Installing) {
                val version = release?.version ?: known
                _state.value = when {
                    status == android.content.pm.PackageInstaller.STATUS_FAILURE_ABORTED && version != null -> State.Found(version)
                    else -> State.Failed(Reason.INSTALL)
                }
            }
        }
    }

    /** Whether [version] is newer than the installed app. */
    fun newer(version: String) = UpdateCheck.isNewer(version, BuildConfig.VERSION_NAME)

    /** The automatic check: online at most every few hours, and only while nothing else is going on. */
    fun checkIfDue(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("checkedAt", 0) < EVERY_MS) return
        check(context)
    }

    /** Looks for a newer release now. */
    fun check(context: Context) {
        val busy = _state.value
        if (busy is State.Checking || busy is State.Downloading || busy is State.Installing) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val before = _state.value
        _state.value = State.Checking
        scope.launch {
            _state.value = when (val result = UpdateCheck.check()) {
                is UpdateCheck.Result.Newer -> {
                    prefs.edit {
                        putLong("checkedAt", System.currentTimeMillis())
                        if (result.release.watchApk != null) putString("found", result.release.version) else remove("found")
                    }
                    release = result.release
                    // A release made before the watch app had its own file can't update it.
                    if (result.release.watchApk == null) State.Failed(Reason.NO_WATCH_APK) else State.Found(result.release.version)
                }
                UpdateCheck.Result.UpToDate, UpdateCheck.Result.NoReleases -> {
                    prefs.edit { putLong("checkedAt", System.currentTimeMillis()); remove("found") }
                    release = null
                    State.UpToDate
                }
                is UpdateCheck.Result.Failed -> {
                    Log.w(TAG, "check failed: ${result.reason}")
                    // Not asked again at every visit to Home; and a newer version already found stays offered.
                    prefs.edit { putLong("checkedAt", System.currentTimeMillis()) }
                    if (before is State.Found) before else State.Failed(Reason.NO_CONNECTION)
                }
            }
        }
    }

    /** Downloads the newer watch app and hands it to the installer, which asks to confirm. */
    fun install(context: Context) {
        val app = context.applicationContext
        val busy = _state.value
        if (busy is State.Checking || busy is State.Downloading || busy is State.Installing) return
        if (!Updater.canInstall(app)) {
            // The system's "install unknown apps" switch for this app, then back here to try again.
            runCatching { app.startActivity(Updater.allowInstallsIntent(app).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            _state.value = State.Failed(Reason.NOT_ALLOWED)
            return
        }
        _state.value = State.Downloading(0f)
        scope.launch {
            try {
                val found = release ?: (UpdateCheck.check() as? UpdateCheck.Result.Newer)?.release
                val asset = found?.watchApk
                if (found == null || asset == null) { _state.value = State.Failed(Reason.NO_WATCH_APK); return@launch }
                val file = withWifi(app) { Updater.download(app, found, { _state.value = State.Downloading(it) }, asset) }
                _state.value = State.Installing
                Updater.install(app, file)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "update failed: ${e.message}")
                _state.value = State.Failed(Reason.DOWNLOAD)
            }
        }
    }

    /**
     * Runs [block] with the app's connections on Wi-Fi, asked for and held meanwhile; on the
     * watch's usual network if Wi-Fi doesn't come in 30 s.
     */
    private suspend fun <T> withWifi(context: Context, block: suspend () -> T): T {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return block()
        var callback: ConnectivityManager.NetworkCallback? = null
        val wifi = withTimeoutOrNull(WIFI_WAIT_MS) {
            suspendCancellableCoroutine<Network?> { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) { if (cont.isActive) cont.resume(network) }
                }
                callback = cb
                val request = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build()
                runCatching { cm.requestNetwork(request, cb) }.onFailure { if (cont.isActive) cont.resume(null) }
            }
        }
        Log.d(TAG, if (wifi != null) "on Wi-Fi" else "no Wi-Fi in 30 s; using the usual network")
        // Downloads may hold Wi-Fi too; their binding is theirs to undo.
        val bound = wifi != null && WatchWifi.network.value == null && cm.bindProcessToNetwork(wifi)
        return try {
            block()
        } finally {
            if (bound) cm.bindProcessToNetwork(null)
            callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        }
    }
}
