package com.opentune.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import androidx.media3.common.MediaItem
import com.opentune.data.DebugLog as Log
import com.opentune.data.Http
import com.opentune.data.download.Downloads
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.local.LocalMusic
import com.opentune.data.radio.Radio
import com.opentune.data.subsonic.Subsonic
import com.opentune.playback.toSong
import com.opentune.playback.trackUri
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request

/** A device music can be cast to. */
data class CastTarget(
    val id: String,
    val name: String,
    val kind: Kind,
    val host: String,
    val port: Int = 0,
    val model: String? = null,
    val dlna: DlnaDevice? = null,
    val ma: MaPlayerRef? = null,
) {
    enum class Kind { CHROMECAST, DLNA, MUSIC_ASSISTANT }
}

/**
 * Casting: finding Chromecasts, DLNA renderers and Music Assistant players on the Wi-Fi, connecting
 * to one, and turning queue items into something it can play. For a Chromecast or a DLNA
 * renderer the phone's player keeps running, silently, as the queue's clock; see
 * [CastMirror][com.opentune.playback.CastMirror], which keeps the device in step with it. A
 * Music Assistant speaker takes the queue over instead ([MusicAssistant.handOff]), and while
 * casting the session's player shows the speaker's queue
 * ([MusicAssistantPlayer][com.opentune.playback.MusicAssistantPlayer]).
 */
object Cast {
    private const val TAG = "Cast"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val _devices = MutableStateFlow<List<CastTarget>>(emptyList())
    val devices: StateFlow<List<CastTarget>> = _devices

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning

    /** The device being connected to or cast to, and whether it's connected yet. */
    data class Session(val target: CastTarget, val receiver: Receiver?)

    private val _session = MutableStateFlow<Session?>(null)
    val session: StateFlow<Session?> = _session

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Things to tell the person: a device that couldn't be reached, a song it couldn't play. */
    val messages: SharedFlow<String> = _messages

    private var scanJob: Job? = null
    private var connectJob: Job? = null

    private var viewers = 0
    private var stopWatching: (() -> Unit)? = null

    /** Keep listening between searches only while Play on is visible. Called on the main thread. */
    fun openDiscovery(context: Context): AutoCloseable {
        val app = context.applicationContext
        if (++viewers == 1) {
            watchNetworks(app)
            scan(app)
        }
        var open = true
        return AutoCloseable {
            if (!open) return@AutoCloseable
            open = false
            if (--viewers == 0) {
                stopWatching?.invoke()
                stopWatching = null
                clearSearch()
            }
        }
    }

    private fun clearSearch() {
        scanJob?.cancel()
        scanJob = null
        _scanning.value = false
        _devices.value = emptyList()
    }

    /** All search changes and publication of results run on Main, including replies from IO. */
    fun scan(context: Context) {
        if (viewers == 0 || scanJob?.isActive == true) return
        val app = context.applicationContext
        _devices.value = emptyList()
        _scanning.value = true
        scanJob = scope.launch {
            val me = coroutineContext.job
            val found: suspend (CastTarget) -> Unit = { target ->
                withContext(Dispatchers.Main.immediate) {
                    if (scanJob === me && me.isActive && MaServer.allows(target)) add(target)
                }
            }
            try {
                launch { findChromecasts(app, found) }
                launch(Dispatchers.IO) { findRenderers(app, found) }
                launch { findMusicAssistant(found) }
                delay(SCAN_MS)
            } finally {
                me.cancel()
                if (scanJob === me) _scanning.value = false
            }
        }
    }

    private fun watchNetworks(app: Context) {
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        // Wi-Fi without internet may never be the default network. Also keep watching
        // the default route for changes on wired devices.
        val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        var closed = false
        var restart: Job? = null

        val wifiNetworks = mutableSetOf<Network>()
        val defaultNetworks = mutableSetOf<Network>()
        fun observer(defaultRoute: Boolean) = object : ConnectivityManager.NetworkCallback() {
            private val available = if (defaultRoute) defaultNetworks else wifiNetworks

            override fun onAvailable(network: Network) = changed(network, true)
            override fun onLost(network: Network) = changed(network, false)

            private fun changed(network: Network, present: Boolean) {
                scope.launch {
                    if (closed) return@launch
                    if (present) {
                        if (network in available) return@launch
                        // A new default can replace the old one without an intervening loss.
                        if (defaultRoute) available.clear()
                        available.add(network)
                    } else if (!available.remove(network)) return@launch
                    // Both callbacks can describe the same change. Invalidate immediately
                    // and let notifications in this turn of the main loop share a restart.
                    clearSearch()
                    if (restart?.isActive != true) restart = scope.launch { scan(app) }
                }
            }
        }
        val callbacks = mutableListOf<ConnectivityManager.NetworkCallback>()
        fun register(defaultRoute: Boolean, start: (ConnectivityManager.NetworkCallback) -> Unit) {
            val callback = observer(defaultRoute)
            runCatching { start(callback) }
                .onSuccess { callbacks += callback }
                .onFailure { Log.w(TAG, "couldn't watch the network: ${it.message}") }
        }
        register(defaultRoute = false) { cm.registerNetworkCallback(wifi, it) }
        register(defaultRoute = true) { cm.registerDefaultNetworkCallback(it) }
        // Register both first. A network that appears during registration is already covered
        // by the initial scan. Callback updates are queued on Main, after this snapshot.
        @Suppress("DEPRECATION") // One snapshot for Wi-Fi that isn't the default route.
        runCatching {
            cm.allNetworks.filterTo(wifiNetworks) {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
        }
        runCatching { cm.activeNetwork?.let { defaultNetworks.add(it) } }
        stopWatching = {
            closed = true
            restart?.cancel()
            callbacks.forEach { runCatching { cm.unregisterNetworkCallback(it) } }
        }
    }

    fun connect(context: Context, selected: CastTarget) {
        // A row can still be on screen after a network change. Never stop the current
        // session for an obsolete address, even if the new list contains the same id.
        val target = devices.value.firstOrNull { it == selected && MaServer.allows(it) }
            ?: return say(com.opentune.i18n.Tr.f("{0} is no longer available. Search again.", selected.name))
        val app = context.applicationContext
        disconnect()
        _session.value = Session(target, null)
        connectJob = scope.launch {
            // What was opened, to close again if it doesn't get through: its connection stayed up otherwise.
            var opened: Receiver? = null
            val receiver = try {
                withContext(Dispatchers.IO) {
                    CastServer.start(app)
                    when (target.kind) {
                        CastTarget.Kind.CHROMECAST -> Chromecast(target.name, target.host, target.port).also { opened = it; it.connect() }
                        CastTarget.Kind.DLNA -> target.dlna!!.let { Dlna(it.name, it.transportUrl, it.renderingUrl) }
                        CastTarget.Kind.MUSIC_ASSISTANT -> target.ma!!.let { ref ->
                            // A recent speaker, say, of a server set before: there's no token for it.
                            if (!MaServer.allows(target)) throw MaException(20, "${ref.server} isn't the Music Assistant server set")
                            val client = MaClient.forServer(ref.server)
                            client.retain()
                            try {
                                client.connect()
                                MusicAssistant(target.name, ref.queueId, ref.playerId, client).also { it.attach() }
                            } catch (e: Exception) {
                                client.release()
                                throw e
                            }
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Stopped by the person, or another device picked: nothing failed.
                opened?.close()
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "couldn't connect to ${target.name}", e)
                opened?.close()
                if (_session.value?.target == target) CastServer.stop()
                _messages.tryEmit(com.opentune.i18n.Tr.f("Couldn't connect to {0}", target.name))
                if (_session.value?.target == target) _session.value = null
                return@launch
            }
            if (_session.value?.target == target) {
                _session.value = Session(target, receiver)
                RecentCasts.remember(target)
            } else {
                receiver.close()
            }
        }
    }

    fun disconnect() {
        connectJob?.cancel()
        _session.value?.receiver?.close()
        _session.value = null
        CastServer.stop()
    }

    /** Called when the device drops the connection on its own. */
    internal fun lost(receiver: Receiver) {
        if (_session.value?.receiver !== receiver) return
        Log.w(TAG, "lost the connection to ${receiver.name}")
        _messages.tryEmit(com.opentune.i18n.Tr.f("Lost the connection to {0}", receiver.name))
        disconnect()
    }

    internal fun say(message: String) {
        _messages.tryEmit(message)
    }

    /** Telegram audio streams through TDLib on the phone. A failed lookup alone is never proof of this. */
    internal fun phoneOnly(item: MediaItem) = com.opentune.data.telegram.Telegram.isTelegram(item.mediaId)

    // ---- What to send ---------------------------------------------------------

    private val streams = ConcurrentHashMap<String, Pair<String, String>>()
    @Volatile private var saidNoYouTubeMusic = false

    /** With a queue of its own: the app's is shared with the covers being fetched from the same server. */
    private val typeClient by lazy { Http.client.newBuilder().dispatcher(okhttp3.Dispatcher()).build() }

    /**
     * The audio type the server gives [url], or null when it gives none or doesn't answer. The
     * request is dropped with the lookup it's for: a blocking call ran on to the client's own
     * timeouts, past the time a song is given to be ready. It has no shorter limit of its own: a
     * server slow to wake would have its FLACs sent as MP3.
     */
    internal suspend fun audioTypeOf(url: String): String? {
        val request = runCatching { Request.Builder().url(url).head().build() }.getOrNull() ?: return null
        return suspendCancellableCoroutine { cont ->
            val call = typeClient.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) = cont.resume(null)
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) =
                    cont.resume(response.use { it.header("Content-Type") }?.substringBefore(';')?.trim()?.takeIf { it.startsWith("audio/") })
            })
        }
    }

    /**
     * [item] as the device [receiver] should get it, or null if it can't be
     * cast. Most songs go through [CastServer]; a radio station is handed
     * over as it is. With [lookUpNow] false, a YouTube song's stream is only
     * looked up when the device fetches it: for the many songs a Music
     * Assistant hand-off sends at once.
     */
    suspend fun mediaFor(context: Context, item: MediaItem, receiver: Receiver, lookUpNow: Boolean = true): CastMedia? = withContext(Dispatchers.IO) {
        val id = item.mediaId
        val song = item.toSong()
        val host = when (receiver) {
            is Chromecast -> receiver.localAddress
            is Dlna -> receiver.localAddress
            is MusicAssistant -> receiver.localAddress
            else -> null
        } ?: return@withContext null
        // A Music Assistant speaker holds its whole queue at once, so its songs stay up for the cast.
        fun publish(source: CastServer.Source, at: java.net.InetAddress) = CastServer.publish(source, at, inQueue = receiver is MusicAssistant)
        val dlna = receiver is Dlna
        val image = song.thumbnailUrl?.takeIf { it.startsWith("http") }
            ?.let { Subsonic.resolveCover(it) ?: it }
        val duration = item.mediaMetadata.durationMs ?: 0L
        fun media(url: String, type: String, live: Boolean = false) =
            CastMedia(id, url, type, song.title, song.artist, song.albumName, image, duration, live)

        if (Radio.isRadio(id)) {
            val url = Radio.streamUrl(id) ?: return@withContext null
            val hls = Radio.station(id)?.hls == true
            return@withContext media(url, if (hls) "application/x-mpegurl" else "audio/mpeg", live = true)
        }
        if (com.opentune.data.download.spokenDownload(id)) {
            Downloads.fileFor(id)?.let { file ->
                val type = when (file.extension) {
                    "wav" -> "audio/wav"
                    "aac" -> "audio/aac"
                    else -> typeOf(file.extension) ?: "audio/mpeg"
                }
                return@withContext media(publish(CastServer.Source.OnPhone(file, type), host), type)
            }
        }
        if (com.opentune.data.audiobooks.Audiobooks.isChapter(id)) {
            return@withContext media(com.opentune.data.audiobooks.Audiobooks.urlOf(id), "audio/mpeg")
        }
        if (com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(id)) {
            return@withContext media(com.opentune.data.podcasts.PodcastFeeds.urlOf(id), "audio/mpeg")
        }
        if (phoneOnly(item)) return@withContext null
        if (LocalMusic.isLocal(id)) {
            val uri = trackUri(id)
            val type = context.contentResolver.getType(uri) ?: "audio/mpeg"
            return@withContext media(publish(CastServer.Source.Content(uri, type), host), type)
        }
        if (Subsonic.isSubsonic(id)) {
            val url = Subsonic.streamUrl(id) ?: return@withContext null
            val type = audioTypeOf(url) ?: "audio/mpeg"
            return@withContext media(publish(CastServer.Source.Web(type) { url to emptyMap() }, host), type)
        }
        // Music Assistant fetches a YouTube song itself, by its id, so the phone isn't in the way.
        if (receiver is MusicAssistant && com.opentune.data.isYouTubeId(id)) {
            val provider = receiver.youTubeMusic()
            if (provider != null) {
                if (lookUpNow) Log.i(TAG, "${receiver.name} gets $id from Music Assistant's YouTube Music ($provider)")
                // Should MA's YouTube Music fail to play it, the song comes through the phone instead,
                // tagged; the stream is only looked up if it's fetched.
                val backup = publish(
                    CastServer.Source.Web("audio/mp4", Mp4Tags.Tags(song.title, song.artist, song.albumName)) { fresh ->
                        youtube(id, fresh).first.let { it to StreamResolver.mediaHeadersFor(it) }
                    },
                    host,
                )
                return@withContext media(MusicAssistant.youTubeUri(id, provider), "audio/mp4").copy(fallbackUrl = backup)
            }
            // One that failed has said so already; this is for a server without YouTube Music.
            if (!saidNoYouTubeMusic && !receiver.youTubeMusicFailed) {
                saidNoYouTubeMusic = true
                Log.w(TAG, "Music Assistant has no YouTube Music provider; songs go through the phone")
                _messages.tryEmit(com.opentune.i18n.Tr.t("Music Assistant has no YouTube Music set up, so songs play through this phone"))
            }
        }
        // A download plays from the phone, if the device can take its format.
        Downloads.fileFor(id)?.let { file ->
            val type = typeOf(file.extension)
            if (type != null && !(dlna && type == "audio/webm")) {
                if (receiver is MusicAssistant) Log.i(TAG, "${receiver.name} gets $id from the download ($type)")
                return@withContext media(publish(CastServer.Source.OnPhone(file, type), host), type)
            }
        }
        // A YouTube song: AAC in MP4, which every device plays, through the phone. Not looked up
        // yet, it's taken as that: AAC is what's asked for first.
        val type = if (!lookUpNow) "audio/mp4" else runCatching { youtube(id, fresh = false).second }.getOrElse {
            // Given up on (another song tapped, its time up) isn't a song that can't be cast.
            coroutineContext.ensureActive()
            Log.w(TAG, "no stream for $id", it)
            return@withContext null
        }
        // Music Assistant names a song played from an address by the stream's own tags, so they're written in.
        val tags = if (receiver is MusicAssistant && type == "audio/mp4") Mp4Tags.Tags(song.title, song.artist, song.albumName) else null
        if (receiver is MusicAssistant && lookUpNow) Log.i(TAG, "${receiver.name} gets $id streamed through the phone ($type, ${if (tags != null) "tagged" else "untagged"})")
        media(publish(CastServer.Source.Web(type, tags) { fresh -> youtube(id, fresh).first.let { it to StreamResolver.mediaHeadersFor(it) } }, host), type)
    }

    /** Looks up [item]'s stream ahead of time, when it's a YouTube song, so casting it starts at once. */
    suspend fun warm(item: MediaItem) = withContext(Dispatchers.IO) {
        val id = item.mediaId
        if (!com.opentune.data.isYouTubeId(id) || Downloads.fileFor(id) != null) return@withContext
        runCatching { youtube(id, fresh = false) }
        Unit
    }

    /** A YouTube song's stream address and type, preferring AAC; held until it stops working. */
    private suspend fun youtube(id: String, fresh: Boolean): Pair<String, String> {
        if (!fresh) streams[id]?.let { return it }
        // AAC in MP4 plays on every receiver; WebM/Opus doesn't on many amplifiers (a Denon among
        // them), so AAC is asked for twice before settling for WebM.
        val found = runCatching { StreamResolver.resolveForDownload(id, maxKbps = 320, requireM4a = true).url to "audio/mp4" }
            .recoverCatching { StreamResolver.resolveForDownload(id, maxKbps = 320, requireM4a = true).url to "audio/mp4" }
            .getOrElse { StreamResolver.resolve(id) to "audio/webm" }
        // Given up on, the AAC attempts failed for that alone: what's left isn't kept as the song's stream.
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        streams[id] = found
        return found
    }

    private fun typeOf(ext: String): String? = when (ext.lowercase()) {
        "m4a", "mp4", "aac" -> "audio/mp4"
        "webm", "opus" -> "audio/webm"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "ogg" -> "audio/ogg"
        else -> null
    }

    // ---- Finding devices --------------------------------------------------------

    /**
     * Adds a device found. A speaker Music Assistant has taken in is listed once, as its
     * Music Assistant player, so Home Assistant sees what plays on it.
     */
    internal fun add(target: CastTarget) {
        _devices.update { list ->
            val ma = target.kind == CastTarget.Kind.MUSIC_ASSISTANT
            if (!ma && list.any { it.kind == CastTarget.Kind.MUSIC_ASSISTANT && MaPlayers.sameName(it.name, target.name) }) return@update list
            val rest = list.filterNot { it.id == target.id || ma && it.kind != CastTarget.Kind.MUSIC_ASSISTANT && MaPlayers.sameName(it.name, target.name) }
            (rest + target).sortedBy { it.name.lowercase() }
        }
    }

    /** Takes out the players of a Music Assistant server that isn't the one set any more. */
    internal fun dropOtherServers() = _devices.update { list -> list.filter(MaServer::allows) }

    /** Chromecasts announce themselves over mDNS as `_googlecast._tcp`. */
    private suspend fun findChromecasts(context: Context, found: suspend (CastTarget) -> Unit) =
        browse(context, "_googlecast._tcp") { info -> chromecastFrom(info)?.let { found(it) } }

    /** The Music Assistant server set in Settings is asked for its players; no other is. */
    internal suspend fun findMusicAssistant(found: suspend (CastTarget) -> Unit = { add(it) }) {
        val address = MaServer.address.value ?: return
        if (MaServer.serverIdFor(address) == null) return
        if (MaServer.tokenFor(address) != null) withContext(Dispatchers.IO) { listMaPlayers(address, found) }
    }

    /**
     * Looks for Music Assistant servers, which announce themselves as `_mass._tcp`, for Settings
     * to offer ([MaServer.found]). Nothing is sent to them.
     */
    suspend fun findServers(context: Context) {
        MaServer.forgetFound()
        browse(context.applicationContext, "_mass._tcp") { info -> maServerFrom(info)?.let(MaServer::announce) }
    }

    private suspend fun listMaPlayers(address: String, found: suspend (CastTarget) -> Unit) {
        val client = MaClient.forServer(address)
        client.retain()
        try {
            val info = client.connect()
            val players = client.call("players/all") as? org.json.JSONArray ?: return
            // Only if it's still the server set: that may have changed while it answered.
            MaPlayers.castable(players).map { MaPlayers.target(it, address, info.serverId) }.filter(MaServer::allows).forEach { found(it) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Music Assistant at $address: ${e.message}")
            _messages.tryEmit(
                if (e is MaException && e.signIn) com.opentune.i18n.Tr.t("Music Assistant didn't accept the access token. Check it in Settings.")
                else com.opentune.i18n.Tr.f("Couldn't reach Music Assistant: {0}", e.message ?: e.javaClass.simpleName),
            )
        } finally {
            client.release()
        }
    }

    @Suppress("DEPRECATION")
    private fun maServerFrom(info: NsdServiceInfo): MaServer.Found? {
        fun txt(key: String) = info.attributes[key]?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
        val port = info.port.takeIf { it > 0 } ?: MaClient.PORT
        val announced = txt("base_url") ?: info.host?.hostAddress?.let { "$it:$port" } ?: return null
        // Written out again from its parts, so what's offered shows where it leads.
        val address = MaClient.wsUrlOrNull(announced)?.removeSuffix("/ws")?.replaceFirst("ws", "http") ?: return null
        return MaServer.Found(address, txt("server_id"), txt("server_version"))
    }

    /** Looks for [type] over mDNS for the length of a scan, handing each one found, resolved, to [found]. */
    private suspend fun browse(context: Context, type: String, found: suspend (NsdServiceInfo) -> Unit) = coroutineScope {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return@coroutineScope
        val resolving = Mutex()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                launch { resolving.withLock { resolve(nsd, info)?.let { found(it) } } }
            }
            override fun onServiceLost(info: NsdServiceInfo) = Unit
            override fun onDiscoveryStarted(serviceType: String) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Log.w(TAG, "mDNS search failed: $errorCode")
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
        }
        runCatching { nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { return@coroutineScope }
        try {
            delay(SCAN_MS)
        } finally {
            runCatching { nsd.stopServiceDiscovery(listener) }
        }
    }

    @Suppress("DEPRECATION")
    private suspend fun resolve(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? = withTimeoutOrNull(4_000) {
        suspendCancellableCoroutine { cont ->
            val ok = runCatching {
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) { if (cont.isActive) cont.resume(null) }
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) { if (cont.isActive) cont.resume(serviceInfo) }
                })
            }.isSuccess
            if (!ok && cont.isActive) cont.resume(null)
        }
    }

    @Suppress("DEPRECATION")
    private fun chromecastFrom(info: NsdServiceInfo): CastTarget? {
        val host = info.host?.hostAddress ?: return null
        fun txt(key: String) = info.attributes[key]?.toString(Charsets.UTF_8)?.takeIf { it.isNotBlank() }
        val name = txt("fn") ?: info.serviceName
        return CastTarget(txt("id") ?: info.serviceName, name, CastTarget.Kind.CHROMECAST, host, info.port.takeIf { it > 0 } ?: 8009, txt("md"))
    }

    /** DLNA renderers answer an SSDP search with where their description is. */
    private suspend fun findRenderers(context: Context, found: suspend (CastTarget) -> Unit) = coroutineScope {
        val wifi = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching { wifi?.createMulticastLock("opentune-cast")?.apply { setReferenceCounted(false); acquire() } }.getOrNull()
        val seen = HashSet<String>()
        try {
            DatagramSocket(null).use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(0))
                socket.soTimeout = 500
                // Sonos speakers (IKEA's Symfonisk too) answer for their own kind of device, a
                // ZonePlayer, with the renderer inside it; everything else answers as a MediaRenderer.
                val searches = listOf("urn:schemas-upnp-org:device:MediaRenderer:1", "urn:schemas-upnp-org:device:ZonePlayer:1").map { st ->
                    ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 2\r\nST: $st\r\n\r\n").toByteArray()
                }
                val group = InetAddress.getByName("239.255.255.250")
                val buffer = ByteArray(4096)
                val end = System.currentTimeMillis() + SCAN_MS
                var sent = 0
                while (isActive && System.currentTimeMillis() < end) {
                    if (sent < 3) {
                        searches.forEach { search -> runCatching { socket.send(DatagramPacket(search, search.size, group, 1900)) } }
                        sent++
                    }
                    val packet = DatagramPacket(buffer, buffer.size)
                    val reply = runCatching { socket.receive(packet); String(packet.data, 0, packet.length) }.getOrNull() ?: continue
                    val location = DlnaDescription.location(reply) ?: continue
                    if (!seen.add(location)) continue
                    launch { describe(location)?.let { found(it) } }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "SSDP search failed", e)
        } finally {
            runCatching { lock?.release() }
        }
    }

    private fun describe(location: String): CastTarget? = runCatching {
        val xml = Http.client.newCall(Request.Builder().url(location).build()).execute().use { it.body?.string().orEmpty() }
        val device = DlnaDescription.parse(xml, location) ?: return null
        CastTarget(device.id, device.name, CastTarget.Kind.DLNA, java.net.URI(location).host, dlna = device)
    }.getOrNull()

    private const val SCAN_MS = 8_000L
}
