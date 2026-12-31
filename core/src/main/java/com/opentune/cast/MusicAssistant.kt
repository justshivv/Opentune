package com.opentune.cast

import android.os.SystemClock
import com.opentune.data.DebugLog as Log
import com.opentune.data.Http
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

/** Something a Music Assistant server said on its own: a player or queue that changed. */
data class MaEvent(val event: String, val objectId: String?, val data: Any?)

/**
 * Where a connection to a server stands. Kept as a state, apart from the [MaApi.events]: a burst
 * of those can fill their buffer, and this is never dropped with them. [count] goes up with every
 * sign-in, so a reconnect is seen even when the drop before it wasn't.
 */
data class MaLink(val state: State, val count: Int = 0) {
    enum class State {
        /** Not signed in yet, or shut. */
        CLOSED,
        /** Signed in. */
        OPEN,
        /** Dropped, and being opened again. */
        LOST,
        /** Turned away on reconnecting (the token refused, say): not opened again until that changes. */
        REFUSED,
    }
}

/** A connection that's always there, for an [MaApi] that can't drop. */
private val ALWAYS_OPEN: StateFlow<MaLink> = MutableStateFlow(MaLink(MaLink.State.OPEN))

/** A command the server turned down, with its error code (20 and up: sign-in problems). */
class MaException(val code: Int, message: String) : Exception(message) {
    /** The token is missing, wrong or revoked: trying again with it never helps. */
    val signIn: Boolean get() = code in 20..23
    /** No answer in time: the server may still be doing it. */
    val timedOut: Boolean get() = code == TIMED_OUT

    companion object {
        /** Not an MA error code: the server didn't answer in time. */
        const val TIMED_OUT = -2
        /** Nor this: the connection went with the command on its way. */
        const val LOST = -4
    }
}

/** What [MusicAssistant] needs of a server; a recording stands in for it in tests. */
interface MaApi {
    val events: SharedFlow<MaEvent>
    /** Where the connection stands. */
    val link: StateFlow<MaLink> get() = ALWAYS_OPEN
    /** Sends [command] and waits for its result: a JSONObject, a JSONArray, a plain value or null. */
    suspend fun call(command: String, args: JSONObject = JSONObject()): Any?
    /**
     * The YouTube Music provider the server has, as named in a song's address (`<it>://track/<id>`):
     * the official one (`ytmusic`) or another, such as a free one (`ytmusic_free`); null for none.
     */
    suspend fun youTubeMusicProvider(): String? = null
    suspend fun hasYouTubeMusic(): Boolean = youTubeMusicProvider() != null
    /** The phone's address on the server's network, for it to fetch from the phone. */
    val localAddress: InetAddress? get() = null
    /** Done with it, for one user of it. */
    fun release() = Unit
}

/** What a server says first. */
data class MaServerInfo(val serverId: String, val version: String, val schema: Int, val minSchema: Int) {
    companion object {
        fun from(json: JSONObject) = MaServerInfo(
            (json.opt("server_id") as? String).orEmpty(), json.optString("server_version"),
            json.optInt("schema_version"), json.optInt("min_supported_schema_version"),
        )
    }
}

/**
 * One Music Assistant server, over its WebSocket API at `ws://<host>:8095/ws` on the home
 * network, or `wss://` anywhere ([secureEnough]): the token isn't sent over plain `ws://` to
 * a server that may be across the internet.
 * The server speaks first with its [MaServerInfo]; from schema 28 on (MA 2.7)
 * nothing else is answered until an `auth` command with a token has been
 * accepted. Replies come back with the `message_id` they answer; a long list
 * comes in `partial` pieces. Everything else is an event.
 *
 * A dropped connection is opened again with a doubling wait while anything
 * still uses it, except after the token was refused: then it stays shut, and
 * says why, until the token is changed.
 *
 * The token goes only to the server it was saved with: [serverId] is that server's own id, and a
 * server that says it's another (whatever holds the same address on another network) isn't sent
 * the token. Only an explicit Settings test may establish the initial server identity.
 */
class MaClient(
    val url: String,
    private val token: () -> String?,
    private val http: OkHttpClient = localClient,
    private val serverId: () -> String? = { null },
) : MaApi {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.w(TAG, "$url: ${e.message}") })
    private val ids = AtomicInteger(1)
    private val waiting = ConcurrentHashMap<String, CompletableDeferred<Any?>>()
    private val pieces = ConcurrentHashMap<String, JSONArray>()
    private val opening = Mutex()
    @Volatile private var socket: WebSocket? = null
    @Volatile private var ready: CompletableDeferred<MaServerInfo>? = null
    @Volatile private var users = 0
    @Volatile private var retry: Job? = null
    @Volatile private var providers: String? = null
    @Volatile private var providersRead = false
    /** The token the server turned down, or the reason it can't be used at all; no retrying until it changes. */
    @Volatile private var refusedToken: String? = null
    @Volatile private var refusal: MaException? = null
    /** Dropped by [forgetAll] (the settings changed): shut as soon as nothing uses it. */
    @Volatile private var retired = false

    private val _events = MutableSharedFlow<MaEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<MaEvent> = _events

    private val _link = MutableStateFlow(MaLink(MaLink.State.CLOSED))
    override val link: StateFlow<MaLink> = _link

    private val _problem = MutableStateFlow<String?>(null)
    /** Why the server can't be used, when it can't. */
    val problem: StateFlow<String?> = _problem

    /** The server's own report, once connected. */
    @Volatile var info: MaServerInfo? = null
        private set

    override val localAddress: InetAddress? by lazy {
        runCatching {
            val uri = URI(url)
            val port = if (uri.port > 0) uri.port else if (uri.scheme == "wss") 443 else PORT
            DatagramSocket().use { it.connect(InetAddress.getByName(uri.host), port); it.localAddress }
        }.getOrNull()
    }

    /** Closes the connection a while after its last user lets it go. */
    private var closing: Job? = null

    fun retain() = synchronized(this) {
        users++
        closing?.cancel()
        closing = null
    }

    /**
     * Done with it, for one user. The last user's release leaves the connection open for
     * [LINGER_MS]: the scan lets it go seconds before a speaker is picked, and opening it
     * again meant connecting and signing in twice.
     */
    override fun release() = synchronized(this) {
        users = (users - 1).coerceAtLeast(0)
        if (users > 0) return@synchronized
        closing?.cancel()
        if (retired) return@synchronized shut()
        closing = scope.launch {
            delay(LINGER_MS)
            synchronized(this@MaClient) { if (users == 0) shut() }
        }
    }

    /** Closes the connection now, whoever is using it (a one-off client, like Test connection's). */
    fun closeNow() = synchronized(this) {
        closing?.cancel()
        closing = null
        shut()
    }

    /**
     * Done with, after the settings changed: shut now if nothing uses it, or else when its last
     * user lets it go. A cast using it goes on until then, rather than being cut off.
     */
    fun retire() = synchronized(this) {
        retired = true
        if (users > 0) return@synchronized
        closing?.cancel()
        closing = null
        shut()
    }

    /** Opens the connection (signing in) if it isn't, and returns what the server said. */
    suspend fun connect(): MaServerInfo = opening.withLock {
        refusal?.let { if (it.code == UNSUPPORTED || refusedToken == token()?.trim()) throw it }
        if (!secureEnough(url)) {
            // Not even opened: the token would follow over plain ws://, maybe across the internet.
            val e = MaException(UNSUPPORTED, com.opentune.i18n.Tr.t("A server outside your home network needs a wss:// or https:// address"))
            refusal = e
            _problem.value = e.message
            throw e
        }
        ready?.takeIf { it.isCompleted && !it.isCancelled && socket != null }?.let { return@withLock it.await() }
        val handshake = CompletableDeferred<MaServerInfo>()
        ready = handshake
        val request = Request.Builder().url(url).build()
        socket = http.newWebSocket(request, Listener(handshake))
        try {
            try {
                withTimeout(CONNECT_MS) { handshake.await() }
            } catch (e: TimeoutCancellationException) {
                throw MaException(MaException.TIMED_OUT, "No answer from $url")
            }
        } catch (e: Exception) {
            handshake.cancel()
            socket?.cancel()
            socket = null
            throw e
        }
    }

    override suspend fun call(command: String, args: JSONObject): Any? {
        val ws = connect().let { socket } ?: throw MaException(0, "Not connected")
        return send(ws, command, args)
    }

    override suspend fun youTubeMusicProvider(): String? {
        if (providersRead) return providers
        val found = runCatching<String?> {
            val list = when (val all = call("providers")) {
                is JSONObject -> all.keys().asSequence().mapNotNull { all.optJSONObject(it) }.toList()
                is JSONArray -> (0 until all.length()).mapNotNull { all.optJSONObject(it) }
                else -> emptyList()
            }
            MusicAssistant.youTubeMusicOf(list)
        }
        // Not taken as known when the server couldn't be asked; asked again next time.
        if (found.isSuccess) {
            providers = found.getOrNull()
            providersRead = true
        }
        return found.getOrNull()
    }

    private suspend fun send(ws: WebSocket, command: String, args: JSONObject): Any? {
        val id = ids.getAndIncrement().toString()
        val reply = CompletableDeferred<Any?>()
        waiting[id] = reply
        try {
            val message = JSONObject().put("message_id", id).put("command", command).put("args", args)
            if (!ws.send(message.toString())) throw MaException(0, "Connection closed")
            // Songs can take a while to be looked up (MA's YouTube Music took 8 s for one).
            val limit = if (command == "player_queues/play_media") PLAY_MS else CALL_MS
            return try {
                withTimeout(limit) { reply.await() }
            } catch (e: TimeoutCancellationException) {
                throw MaException(MaException.TIMED_OUT, "No answer to $command")
            }
        } finally {
            waiting.remove(id)
            pieces.remove(id)
        }
    }

    private inner class Listener(private val handshake: CompletableDeferred<MaServerInfo>) : WebSocketListener() {
        /** The server's first message has come; everything after it (the `auth` reply too) is a reply or an event. */
        @Volatile private var greeted = false

        /**
         * Taken as the connection here, before anything the server says is read: on the home network its
         * first words can come before [connect] has the socket in hand, and they were dropped as another's.
         */
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (ready === handshake && !handshake.isCompleted) socket = webSocket
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== socket) return
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return
            if (!greeted) {
                // The first thing the server says is who it is; or, before setup, that it isn't ready.
                if (json.has("error_code") && !json.has("server_version")) { handshake.completeExceptionally(error(json)); return }
                greeted = true
                scope.launch { greet(webSocket, MaServerInfo.from(json), handshake) }
                return
            }
            when {
                json.has("event") -> _events.tryEmit(MaEvent(json.getString("event"), json.optString("object_id").ifBlank { null }, json.opt("data")))
                json.has("error_code") -> waiting[json.optString("message_id")]?.completeExceptionally(error(json))
                json.has("result") -> {
                    val id = json.optString("message_id")
                    val result = json.opt("result")
                    if (json.optBoolean("partial")) {
                        val got = pieces.getOrPut(id) { JSONArray() }
                        (result as? JSONArray)?.let { for (i in 0 until it.length()) got.put(it.get(i)) }
                    } else {
                        val earlier = pieces.remove(id)
                        val whole = if (earlier != null && result is JSONArray) earlier.also { for (i in 0 until result.length()) it.put(result.get(i)) } else earlier ?: result
                        waiting[id]?.complete(if (whole == JSONObject.NULL) null else whole)
                    }
                }
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, handshake, MaException(MaException.LOST, "Closed: $reason"))
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket, handshake, t)
    }

    private suspend fun greet(ws: WebSocket, server: MaServerInfo, handshake: CompletableDeferred<MaServerInfo>) {
        try {
            Log.i(TAG, "Music Assistant ${server.version} at $url: schema ${server.schema}, oldest client schema ${server.minSchema}")
            if (server.minSchema > SCHEMA) throw MaException(UNSUPPORTED, "This Music Assistant server (${server.version}) needs a newer NepTune")
            // A server that says nothing of its schema is let through: signing in tells.
            if (server.schema in 1 until MIN_SCHEMA) throw MaException(UNSUPPORTED, "Music Assistant 2.7 or newer is needed (this server is ${server.version.ifBlank { "older" }})")
            val key = token()?.trim().orEmpty()
            if (key.isEmpty()) throw MaException(20, "Music Assistant needs an access token")
            // Said before anything is sent to it: a server that isn't the one the token was saved
            // with (a stranger's at the same address on hotel Wi-Fi, say) isn't sent the token.
            val expected = serverId()
            if (expected != null && server.serverId != expected) {
                Log.w(TAG, "$url isn't the Music Assistant server the token was saved with; it isn't sent")
                throw MaException(WRONG_SERVER, com.opentune.i18n.Tr.t("This isn't the Music Assistant server you saved. If it was set up again, test it on your home Wi-Fi and save it in Settings."))
            }
            val ok = send(ws, "auth", JSONObject().put("token", key))
            if (ok !is JSONObject || ok.opt("authenticated") != true) {
                throw MaException(23, "Music Assistant didn't accept the token")
            }
            info = server
            _problem.value = null
            handshake.complete(server)
            // Anything that follows the server refreshes what it knows now.
            _link.update { MaLink(MaLink.State.OPEN, it.count + 1) }
        } catch (e: Exception) {
            if (e is MaException && (e.signIn || e.code == UNSUPPORTED)) {
                // A refused token, or a server this client can't talk to: no retrying until something changes.
                refusedToken = token()?.trim()
                refusal = e
                _problem.value = e.message
                // Turned away on reconnecting: whatever uses the connection can't any more.
                _link.update { it.copy(state = MaLink.State.REFUSED) }
            }
            handshake.completeExceptionally(e)
            ws.close(1000, null)
        }
    }

    private fun lost(ws: WebSocket, handshake: CompletableDeferred<MaServerInfo>, cause: Throwable) {
        // Told first: it can fail before [connect] has the socket in hand, which waits on this.
        if (!handshake.isCompleted) handshake.completeExceptionally(cause)
        if (ws !== socket) return
        socket = null
        waiting.values.forEach { it.completeExceptionally(MaException(MaException.LOST, "Connection lost")) }
        _link.update { if (it.state == MaLink.State.OPEN) it.copy(state = MaLink.State.LOST) else it }
        if (refusal != null || users == 0 || retry?.isActive == true) return
        Log.w(TAG, "connection to $url lost; trying again")
        retry = scope.launch {
            var wait = FIRST_RETRY_MS
            while (users > 0 && refusal == null) {
                delay(wait)
                val tried = runCatching { connect() }
                if (tried.isSuccess) return@launch
                Log.w(TAG, "reconnect to $url failed: ${tried.exceptionOrNull()?.message}")
                wait = (wait * 2).coerceAtMost(MAX_RETRY_MS)
            }
        }
    }

    private fun shut() {
        retry?.cancel()
        socket?.close(1000, null)
        socket = null
        _link.update { it.copy(state = MaLink.State.CLOSED) }
        ready = null
        providers = null
        providersRead = false
    }

    private fun error(json: JSONObject) = MaException(json.optInt("error_code"), json.optString("details").ifBlank { "Music Assistant error ${json.optInt("error_code")}" })

    companion object {
        private const val TAG = "Cast"
        const val PORT = 8095
        /**
         * The API this client speaks, checked against a server's oldest supported client
         * schema. It uses only commands from schema 28 on, which servers still accept
         * (MA's own client does the same with its newer number).
         */
        const val SCHEMA = 65
        /** Tokens, and so `auth`, came in with schema 28 (MA 2.7). */
        const val MIN_SCHEMA = 28
        private const val CONNECT_MS = 8_000L
        private const val CALL_MS = 10_000L
        /** How long `play_media` is given: MA looks the songs up before it answers. */
        const val PLAY_MS = 30_000L
        /** How long a connection nothing uses is kept open, for the next user. */
        private const val LINGER_MS = 30_000L
        /** Not an MA error code: a server this client can't speak to at all. */
        private const val UNSUPPORTED = -1
        /**
         * Not an MA error code: another server than the one the token was saved with. Not a
         * refusal: back on the home network, the right one answers at the address again.
         */
        const val WRONG_SERVER = -3
        private const val FIRST_RETRY_MS = 1_000L
        private const val MAX_RETRY_MS = 30_000L

        /**
         * Straight to the server, never through a proxy. Redirects aren't followed: one on the
         * WebSocket upgrade would take the `auth` message, and the token in it, to another host.
         */
        internal val localClient: OkHttpClient by lazy {
            Http.client.newBuilder().proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
                .pingInterval(30, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()
        }

        private val clients = ConcurrentHashMap<String, MaClient>()

        /** The one client for the server at [address], shared by every player on it; it signs in only if that's the server set. */
        fun forServer(address: String): MaClient = wsUrl(address).let { url ->
            clients.getOrPut(url) {
                MaClient(url, { MaServer.tokenFor(url) }, serverId = {
                    MaServer.serverIdFor(url) ?: throw MaException(WRONG_SERVER, com.opentune.i18n.Tr.t(
                        "Test and save Music Assistant on your home Wi-Fi before casting."
                    ))
                })
            }
        }

        /**
         * Drops every connection, after the token or server was changed: the next user opens a
         * new one. One a cast is using is shut once the cast lets it go ([retire]).
         */
        fun forgetAll() {
            clients.values.forEach { it.retire() }
            clients.clear()
        }

        /** [wsUrl], or null for an address that can't be one. */
        fun wsUrlOrNull(address: String): String? = runCatching { wsUrl(address) }.getOrNull()

        /**
         * The WebSocket address from what someone typed or the server announced: a host, host:port
         * or an http(s) or ws(s) address. A bare host is `ws://host:8095/ws` on the home network
         * and `wss://host/ws` anywhere else.
         */
        fun wsUrl(address: String): String {
            val a = address.trim()
            val rest = a.substringAfter("://").trimEnd('/')
            // In any case: a phone's keyboard starts a line with a capital.
            val uri = when (a.substringBefore("://", "").lowercase()) {
                "" -> URI("ws://$rest").let { bare -> if (bare.host != null && !onHomeNetwork(bare.host)) URI("wss://$rest") else bare }
                "ws", "http" -> URI("ws://$rest")
                "wss", "https" -> URI("wss://$rest")
                else -> throw IllegalArgumentException("Not a server's address")
            }
            val host = requireNotNull(uri.host) { "Not a server's address" }.lowercase()
            val port = if (uri.port > 0) ":${uri.port}" else if (uri.scheme == "ws") ":$PORT" else ""
            val path = uri.path.orEmpty().removeSuffix("/ws").trimEnd('/')
            return "${uri.scheme}://$host$port$path/ws"
        }

        /** Whether [url] (as [wsUrl] writes it) sends the token unencrypted: plain `ws://`. */
        fun cleartext(url: String): Boolean = url.startsWith("ws://")

        /** Whether the token may go to [url]: over `wss://` anywhere, over plain `ws://` only on the home network. */
        fun secureEnough(url: String): Boolean =
            !cleartext(url) || runCatching { URI(url).host }.getOrNull()?.let(::onHomeNetwork) == true

        /**
         * Whether [host] can only be on the home network: a private, link-local or loopback
         * address, or a name that can't be looked up on the internet (`localhost`, or one under
         * `.local`, `.home.arpa`, `.internal` or `.lan`). Read as written: nothing is looked up.
         * A name without a dot isn't taken as one: Android may add the network's own domain to
         * it (`ma` looked up as `ma.isp.example`), so on another network it can lead anywhere.
         */
        internal fun onHomeNetwork(host: String): Boolean {
            val h = host.lowercase().trimEnd('.')
            if (h.startsWith("[")) {
                // URI checked it's an IPv6 address, so reading it looks nothing up.
                val ip = runCatching { InetAddress.getByName(h.removePrefix("[").removeSuffix("]")) }.getOrNull() ?: return false
                val unique = (ip.address.firstOrNull()?.toInt()?.and(0xfe)) == 0xfc
                return ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isSiteLocalAddress || unique
            }
            val parts = h.split('.')
            // Every part a number: an address. Only a plain dotted quad is read here. Any other way
            // of writing one (134744072, 0x8080808, 010.0.0.1) a lookup may read as another address
            // than it seems, so it isn't taken as the home network.
            if (parts.all { NUMBER.matches(it) }) {
                if (parts.size != 4 || parts.any { it.length > 3 || it.length > 1 && it[0] == '0' || !it.all(Char::isDigit) }) return false
                val b = parts.map { it.toInt() }
                if (b.any { it > 255 }) return false
                return b[0] == 10 || b[0] == 127 || b[0] == 172 && b[1] in 16..31 || b[0] == 192 && b[1] == 168 || b[0] == 169 && b[1] == 254
            }
            if (h.isEmpty()) return false
            return h == "localhost" || HOME_SUFFIXES.any { h.endsWith(it) }
        }

        private val HOME_SUFFIXES = listOf(".local", ".home.arpa", ".internal", ".lan")
        /** One part of an address written as numbers: decimal, octal or hex. */
        private val NUMBER = Regex("0x[0-9a-f]*|[0-9]+")
    }
}

/** One song in a Music Assistant queue. */
data class MaItem(
    val id: String,
    val uri: String?,
    val title: String,
    val artist: String,
    val album: String?,
    val imageUrl: String?,
    val durationMs: Long,
    /** Its place in the whole queue: a long queue is read only around its current song. */
    val index: Int = 0,
) {
    /** Its YouTube id, for a song from a YouTube Music provider: one the phone can play itself. */
    val youTubeId: String? get() = MusicAssistant.youTubeIdOf(uri)
}

/**
 * A Music Assistant queue as it last said it was. [state] is "playing", "paused" or "idle";
 * the current song was at [positionMs] when the phone's clock (elapsedRealtime) read [at].
 */
data class MaQueue(
    val state: String = "idle",
    val index: Int = -1,
    val itemId: String? = null,
    val positionMs: Long = 0,
    val at: Long = 0,
    val shuffle: Boolean = false,
    val repeat: String = "off",
    val count: Int = 0,
) {
    val playing: Boolean get() = state == "playing"

    fun positionNow(now: Long = SystemClock.elapsedRealtime()): Long =
        if (playing) positionMs + (now - at).coerceAtLeast(0) else positionMs
}

/**
 * A Music Assistant player as a cast target. Its queue is Music Assistant's: the phone's
 * queue is handed over once ([handOff]), and from then on OpenTune shows what the queue says
 * and sends it commands, as Music Assistant's own apps do (the session's player while casting
 * is [MusicAssistantPlayer][com.opentune.playback.MusicAssistantPlayer]). Keeping the queue on
 * the phone as well, and sending the speaker one song at a time, raced it: songs started over,
 * plays and pauses arrived out of order, and the two drifted apart.
 */
class MusicAssistant(
    override val name: String,
    private val queueId: String,
    private val playerId: String,
    private val client: MaApi,
) : Receiver {
    // What MA sends is read as it comes: a reply nobody foresaw ends the work it was for, not the app.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> Log.w(TAG, "$name: ${e.message}") })
    private val _status = MutableStateFlow(RemoteStatus())
    override val status: StateFlow<RemoteStatus> = _status
    /** A single decision for this receiver. Stale taps cannot answer a later hand-off. */
    class HandOffPrompt internal constructor(val action: Action, internal val proceed: () -> Unit) {
        enum class Action { PLAY_NEXT, RETRY, NONE }
    }

    private val _handOffPrompt = MutableStateFlow<HandOffPrompt?>(null)
    val handOffPrompt: StateFlow<HandOffPrompt?> = _handOffPrompt

    internal fun offerHandOff(action: HandOffPrompt.Action, proceed: () -> Unit) {
        if (!closed) _handOffPrompt.value = HandOffPrompt(action, proceed)
    }

    internal fun clearHandOffPrompt() {
        _handOffPrompt.value = null
    }

    fun answerHandOff(prompt: HandOffPrompt, confirm: Boolean) {
        if (!_handOffPrompt.compareAndSet(prompt, null)) return
        if (confirm && !closed && prompt.action != HandOffPrompt.Action.NONE) prompt.proceed()
    }

    private val _queue = MutableStateFlow(MaQueue())
    /** The queue as it last said it was. */
    val queue: StateFlow<MaQueue> = _queue
    private val _items = MutableStateFlow<List<MaItem>>(emptyList())
    /**
     * The queue's songs, in the order they play: all of them, or for a long queue the
     * [ITEMS_MAX] around its current song ([MaItem.index] is each one's place in the whole).
     */
    val items: StateFlow<List<MaItem>> = _items
    private var listening: Job? = null
    private var itemsJob: Job? = null
    /** How long the queue was when its songs were last read; they're read again when that changes. */
    @Volatile private var itemsCount = -1
    // A fresh read can return identical rows, in which case StateFlow emits nothing.
    private val itemReads = AtomicInteger()
    internal val itemsRevision: Int get() = itemReads.get()
    /** One hand-off at a time: a second waits for the first to stop. */
    private val handing = Mutex()
    @Volatile private var closed = false

    val localAddress: InetAddress? get() = client.localAddress

    /** Set once MA's YouTube Music has failed to play songs here; songs come through the phone from then on. */
    @Volatile var youTubeMusicFailed = false
        private set

    /** The server's YouTube Music provider, to send a YouTube song to by its id; null to send it through the phone. */
    suspend fun youTubeMusic(): String? = if (youTubeMusicFailed) null else client.youTubeMusicProvider()

    /** Starts following the player's queue. */
    suspend fun attach() = withContext(Dispatchers.IO) {
        opened = client.link.value.count
        // Subscribed before going on, so nothing MA says from here on is missed.
        listening = scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            // The connection's state is followed apart from the events, so a burst of those can't push it out.
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { client.link.collect(::onLink) }
            // One event that can't be read is passed over; the ones after it are still followed.
            client.events.collect { e -> runCatching { onEvent(e) }.onFailure { Log.w(TAG, "couldn't read ${e.event} from $name: ${it.message}") } }
        }
        refresh()
    }

    /** Reads the queue, its songs and the player as they are now. */
    private suspend fun refresh() {
        // Anything in the lists that isn't an object is passed over.
        runCatching { client.call("player_queues/all") as? JSONArray }.getOrNull()
            ?.let { all -> (0 until all.length()).mapNotNull { all.optJSONObject(it) }.firstOrNull { it.optString("queue_id") == queueId } }
            ?.let(::onQueue)
        loadItems()
        runCatching { client.call("players/all") as? JSONArray }.getOrNull()
            ?.let { all -> (0 until all.length()).mapNotNull { all.optJSONObject(it) }.firstOrNull { it.optString("player_id") == playerId } }
            ?.let(::onPlayer)
    }

    /** Reads the queue's songs as they are now. */
    suspend fun reload() = withContext(Dispatchers.IO) { loadItems() }

    private suspend fun loadItems(): Boolean {
        val q = _queue.value
        // A long queue is read around its current song, a few before it and the rest after.
        val from = if (q.count <= ITEMS_MAX) 0 else (q.index - ITEMS_BEFORE).coerceIn(0, q.count - ITEMS_MAX)
        val rows = readItems(from, ITEMS_MAX) ?: return false
        itemsCount = q.count
        _items.value = rows
        itemReads.incrementAndGet()
        updateStatus()
        return true
    }

    /** Read an absolute range without replacing the window shown on the phone. */
    internal suspend fun readItems(from: Int, limit: Int): List<MaItem>? = withContext(Dispatchers.IO) {
        val all = try {
            client.call("player_queues/items", JSONObject().put("queue_id", queueId).put("limit", limit).put("offset", from)) as? JSONArray
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "couldn't read the queue on $name: ${e.message}")
            null
        } ?: return@withContext null
        (0 until all.length()).mapNotNull { i -> all.optJSONObject(i)?.let(::itemOf)?.copy(index = from + i) }
    }

    /** Reads the songs again in a moment; a hand-off changes them several times in a row. */
    private fun reloadItems() {
        itemsJob?.cancel()
        itemsJob = scope.launch {
            delay(ITEMS_SETTLE_MS)
            loadItems()
        }
    }

    /**
     * Hands [songs] to the speaker as its queue, the first starting at [positionMs]. The first
     * goes alone, as soon as it's ready, so it starts at once; the rest follow in batches as
     * they're ready. Songs for MA's YouTube Music come through the phone instead if it can't
     * play them ([CastMedia.fallbackUrl]). Cancelling it, or [close], stops it; a second one
     * waits for the first to stop, so the two never mix. Returns true once the transfer completes.
     */
    suspend fun handOff(songs: Flow<CastMedia>, positionMs: Long): Boolean = withContext(Dispatchers.IO) {
        handing.withLock {
            if (closed) return@withLock false
            forgetPlace()
            val before = _queue.value.itemId
            var started = false
            var stopped = false
            val batch = ArrayList<CastMedia>(BATCH)
            songs.takeWhile { !closed && !stopped }.collect { song ->
                if (!started) {
                    started = true
                    stopped = !start(song, before)
                    if (!stopped && positionMs >= SEEK_MIN_MS) seekWhenStarted(positionMs, before)
                } else {
                    batch += song
                    if (batch.size == BATCH) {
                        stopped = !queueUp(batch)
                        batch.clear()
                    }
                }
            }
            started && !closed && !stopped && (batch.isEmpty() || queueUp(batch))
        }
    }

    suspend fun handOff(songs: List<CastMedia>, positionMs: Long) = handOff(songs.asFlow(), positionMs)

    /** Starts [first] as the queue's only song; false if it didn't go, and so nothing more should. */
    private suspend fun start(first: CastMedia, before: String?): Boolean = try {
        send(listOf(first), "replace")
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (e is MaException && e.timedOut) {
            // MA may still be getting it (its YouTube Music can take a while): the rest go once
            // it's there, rather than into the queue it's about to replace.
            Log.w(TAG, "$name is slow to take ${first.title}; waiting for it")
            arrives { it.itemId != null && it.itemId != before }.also { if (!it) Log.w(TAG, "$name never started ${first.title}") }
        } else {
            Log.w(TAG, "$name wouldn't play ${first.title}: ${e.message}")
            if (e is MaException && e.signIn) gone()
            false
        }
    }

    /** Adds [batch] at the end of the queue; false if nothing more should go. */
    private suspend fun queueUp(batch: List<CastMedia>): Boolean {
        val count = _queue.value.count
        val taken = takenOut.get()
        return try {
            send(batch, "add")
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is MaException && e.timedOut) {
                // Maybe still being added: the next batch waits for these, so they stay in order.
                Log.w(TAG, "$name is slow to queue ${batch.size} songs; waiting for them")
                // Songs taken out meanwhile would hide them from the count.
                arrives { it.count + takenOut.get() - taken > count }
            } else {
                Log.w(TAG, "couldn't queue ${batch.size} songs on $name: ${e.message}")
                if (e is MaException && e.signIn) gone()
                !(e is MaException && e.signIn)
            }
        }
    }

    /** Waits, for as long as a `play_media` may take, for the queue to be as [check] says; false if it never is. */
    private suspend fun arrives(check: (MaQueue) -> Boolean): Boolean =
        withTimeoutOrNull(MaClient.PLAY_MS) { _queue.first(check) } != null

    /** Adds [songs] to the queue: straight after the current song, or at the end. */
    suspend fun add(songs: List<CastMedia>, next: Boolean): Boolean = tryCommand {
        if (songs.isNotEmpty()) send(songs, if (next) "next" else "add")
    }

    /** Whether [m] goes to MA's YouTube Music, with the phone's address as its backup. */
    private fun fromYouTubeMusic(m: CastMedia) = m.fallbackUrl != null && !m.url.startsWith("http")

    private fun throughPhone(m: CastMedia) = m.fallbackUrl?.let { m.copy(url = it, fallbackUrl = null) } ?: m

    /**
     * `play_media` with [songs]: by YouTube Music's addresses first, then the phone's for any MA
     * can't play. One song MA's YouTube Music can't get (taken down, or not in this country) fails
     * all those sent with it, so they're tried again one at a time and only those that fail come
     * through the phone. Only when it fails most of them is it taken as not working, and every
     * song comes through the phone from then on.
     */
    private suspend fun send(songs: List<CastMedia>, option: String) {
        if (youTubeMusicFailed || songs.none(::fromYouTubeMusic)) return playMedia(songs.map(::throughPhone), option)
        val refused = try {
            playMedia(songs, option)
            return
        } catch (e: MaException) {
            if (e.signIn || e.timedOut) throw e
            e
        }
        if (songs.size == 1) {
            youTubeMusicFails(refused)
            return playMedia(songs.map(::throughPhone), option)
        }
        Log.w(TAG, "$name turned down ${songs.size} songs from YouTube Music (${refused.message}); trying them one at a time")
        var failed = 0
        // "next" puts each straight after the current song, so they go last first to keep their order.
        val order = if (option == "next") songs.reversed() else songs
        order.forEachIndexed { i, song ->
            val each = if (option == "replace" && i > 0) "add" else option
            try {
                playMedia(listOf(song), each)
            } catch (e: MaException) {
                if (e.signIn || e.timedOut) throw e
                if (!fromYouTubeMusic(song)) {
                    Log.w(TAG, "$name wouldn't take ${song.title}: ${e.message}")
                    return@forEachIndexed
                }
                failed++
                Log.w(TAG, "$name couldn't get ${song.title} from YouTube Music (${e.message}); it comes through the phone")
                playMedia(listOf(throughPhone(song)), each)
            }
        }
        if (failed * 2 > songs.size) youTubeMusicFails(refused)
    }

    private fun youTubeMusicFails(e: MaException) {
        // MA's YouTube Music couldn't play them (signed out, or turned away by YouTube): through the phone, then.
        Log.w(TAG, "$name's YouTube Music isn't playing songs (${e.message}); they come through the phone from now on")
        youTubeMusicFailed = true
        Cast.say(com.opentune.i18n.Tr.t("Music Assistant's YouTube Music couldn't play this, so songs play through this phone"))
    }

    /** `play_media` with [songs] as they are: a phone's address as a whole track with its details, or alone if the server won't take those. */
    private suspend fun playMedia(songs: List<CastMedia>, option: String) {
        fun args(media: List<Any>) = JSONObject().put("queue_id", queueId).put("media", JSONArray(media)).put("option", option)
        fun address(m: CastMedia): Any = if (m.url.startsWith("http") && !m.live && !addressesOnly) builtinTrack(m) else m.url
        try {
            client.call("player_queues/play_media", args(songs.map(::address)))
        } catch (e: MaException) {
            if (e.signIn || e.timedOut || addressesOnly || songs.none { it.url.startsWith("http") && !it.live }) throw e
            Log.w(TAG, "$name wouldn't take songs with their details (${e.message}); sending the addresses alone")
            addressesOnly = true
            client.call("player_queues/play_media", args(songs.map { it.url }))
        }
    }

    /** Set once the server has turned down songs sent as whole tracks; addresses alone go from then on. */
    @Volatile private var addressesOnly = false

    /** A seek waiting for its song to get under way, and where to (the place, and when it was asked for). */
    @Volatile private var seeking: Job? = null
    @Volatile private var seekWanted: Pair<Long, Long>? = null

    /** Where the paused song starts when played (its queue item, and the place): MA's own seek would start it. */
    @Volatile private var cued: Pair<String, Long>? = null

    /**
     * Moves the song to [positionMs] once it's under way: MA turns a seek down (its catch-all
     * "invalid command") until then. After a hand-off, that's the first song that isn't [before];
     * otherwise the song playing now. The place moves on with the time spent waiting. A newer
     * seek, a pause or another song picked takes its place.
     */
    private fun seekWhenStarted(positionMs: Long, before: String?) {
        seeking?.cancel()
        val from = SystemClock.elapsedRealtime()
        seekWanted = positionMs to from
        var on: String? = if (before == null) _queue.value.itemId else null
        seeking = scope.launch {
            repeat(START_SEEK_TRIES) {
                delay(START_SEEK_GAP_MS)
                val now = _queue.value.itemId
                if (now == null || now == before) return@repeat
                // Moved on from that song (skipped meanwhile): its place no longer matters.
                if (on != null && now != on) return@launch
                on = now
                val done = try {
                    seekTo(positionMs + SystemClock.elapsedRealtime() - from)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "$name wouldn't seek: ${e.message}")
                    true
                }
                if (done) return@launch
            }
        }
    }

    private fun forgetPlace() {
        seeking?.cancel()
        cued = null
    }

    override suspend fun load(media: CastMedia, positionMs: Long, play: Boolean) {
        handOff(listOf(media), positionMs)
        if (!play) pause()
    }

    /** Plays on: from the place [cue]d, if the song was moved while paused. */
    override suspend fun play() = command {
        val place = cued
        cued = null
        if (place != null && place.first == _queue.value.itemId) {
            queue("player_queues/play_index", JSONObject().put("index", place.first).put("seek_position", place.second / 1000))
        } else {
            queue("player_queues/play")
        }
    }

    override suspend fun pause() = command {
        // A seek still waiting for the song would start it again: the place is kept for the next play instead.
        val wanted = seekWanted.takeIf { seeking?.isActive == true }
        seeking?.cancel()
        queue("player_queues/pause")
        val item = _queue.value.itemId
        if (wanted != null && item != null) cued = item to wanted.first + SystemClock.elapsedRealtime() - wanted.second
    }

    /** [next], [previous] and [playItem] are false only if the speaker turned them down: one that hasn't answered may yet do it. */
    suspend fun next(): Boolean = asked {
        forgetPlace()
        queue("player_queues/next")
    }

    suspend fun previous(): Boolean = asked {
        forgetPlace()
        queue("player_queues/previous")
    }

    /** Plays the queue's song [itemId], from [positionMs]. */
    suspend fun playItem(itemId: String, positionMs: Long = 0): Boolean = asked {
        forgetPlace()
        queue("player_queues/play_index", JSONObject().put("index", itemId).put("seek_position", positionMs / 1000))
    }

    /** Moves the playing song to [positionMs]; if MA turns it down for now, it's tried again once the song is under way. */
    override suspend fun seek(positionMs: Long) = command {
        forgetPlace()
        val done = seekTo(positionMs)
        if (done || !cantSeek) moved(positionMs)
        if (!done && !cantSeek) seekWhenStarted(positionMs, before = null)
    }

    /**
     * Moves the paused song to [positionMs] without starting it, as MA's seek would (it starts
     * the stream again there): it starts from there when played.
     */
    suspend fun cue(positionMs: Long) = command {
        seeking?.cancel()
        val item = _queue.value.itemId ?: return@command
        cued = item to positionMs
        moved(positionMs)
    }

    private fun moved(positionMs: Long) {
        _queue.value = _queue.value.copy(positionMs = positionMs, at = SystemClock.elapsedRealtime())
        updateStatus()
    }

    /** Takes the queue's song [itemId] out. */
    suspend fun remove(itemId: String) = command {
        // One already played it leaves where it is, without a word.
        val rows = _items.value
        val at = rows.indexOfFirst { it.id == itemId }
        val played = at >= 0 && at <= rows.indexOfFirst { it.id == _queue.value.itemId }
        queue("player_queues/delete_item", JSONObject().put("item_id_or_index", itemId))
        if (!played) takenOut.incrementAndGet()
    }

    /** How many songs have been taken out of the queue from here. */
    private val takenOut = java.util.concurrent.atomic.AtomicInteger()

    /** Moves the queue's song [itemId] [shift] places (later in the queue for more than 0). */
    suspend fun move(itemId: String, shift: Int) = command {
        queue("player_queues/move_item", JSONObject().put("queue_item_id", itemId).put("pos_shift", shift))
    }

    suspend fun shuffle(on: Boolean) = command { queue("player_queues/shuffle", JSONObject().put("shuffle_enabled", on)) }

    /** [mode]: "off", "one" or "all". */
    suspend fun repeat(mode: String) = command { queue("player_queues/repeat", JSONObject().put("repeat_mode", mode)) }

    override suspend fun setVolume(level: Float) = command {
        val percent = (level.coerceIn(0f, 1f) * 100).roundToInt()
        // A group's speakers all change, keeping their balance; to a leader, volume_set is its own alone.
        client.call(if (grouped) "players/cmd/group_volume" else "players/cmd/volume_set", JSONObject().put("player_id", playerId).put("volume_level", percent))
        _status.value = _status.value.copy(volume = percent / 100f)
    }

    /** Set once the player has turned a seek down as unsupported; none are sent after. */
    @Volatile private var cantSeek = false

    /**
     * Moves the song to [positionMs]; false if MA turned it down. MA seeks by starting the stream
     * again at the place, so any player can; it turns one down (12, "invalid command") while the
     * song isn't under way yet, which is no reason to stop trying.
     */
    private suspend fun seekTo(positionMs: Long): Boolean {
        if (cantSeek) return false
        return try {
            queue("player_queues/seek", JSONObject().put("position", positionMs / 1000))
            true
        } catch (e: MaException) {
            when (e.code) {
                9 -> { cantSeek = true; Log.w(TAG, "$name can't seek (${e.message})") }
                12 -> Log.i(TAG, "$name turned a seek down for now (${e.message})")
                else -> throw e
            }
            false
        }
    }

    override fun close() {
        closed = true
        clearHandOffPrompt()
        listening?.cancel()
        seeking?.cancel()
        unreachable?.cancel()
        // One gone (out of reach, removed, its token refused) has nothing to stop.
        val reachable = _status.value.state != RemoteState.GONE
        scope.launch {
            if (reachable) runCatching { queue("player_queues/stop") }
            client.release()
            scope.cancel()
        }
    }

    private suspend fun queue(command: String, args: JSONObject = JSONObject()) = client.call(command, args.put("queue_id", queueId))

    private suspend fun command(block: suspend () -> Unit) {
        tryCommand(block)
    }

    private suspend fun asked(block: suspend () -> Unit): Boolean {
        var unanswered = false
        val place = cued
        val done = tryCommand {
            try {
                block()
            } catch (e: MaException) {
                unanswered = e.timedOut || e.code == MaException.LOST
                throw e
            }
        }
        // Turned down, the song is still the one a place was marked on.
        return (done || unanswered).also { if (!it) cued = place }
    }

    private suspend fun tryCommand(block: suspend () -> Unit): Boolean = withContext(Dispatchers.IO) {
        try {
            block()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "command to $name failed: ${e.message}")
            if (e is MaException && e.signIn) gone()
            false
        }
    }

    /** Ends the cast once the server has been out of reach for [UNREACHABLE_MS]; a reconnect in time cancels it. */
    @Volatile private var unreachable: Job? = null
    /** [UNREACHABLE_MS], shorter in tests. */
    internal var unreachableMs = UNREACHABLE_MS
    /** The sign-in ([MaLink.count]) the speaker was last read after. */
    @Volatile private var opened = 0

    /** The player went away, or can't be used any more (its token refused, its server out of reach): the cast ends. */
    private fun gone() {
        _status.value = _status.value.copy(state = RemoteState.GONE, at = SystemClock.elapsedRealtime())
    }

    // ---- What it's doing ---------------------------------------------------------

    internal fun onLink(link: MaLink) {
        when (link.state) {
            MaLink.State.OPEN -> {
                unreachable?.cancel()
                unreachable = null
                // Signed in again: what changed while it was out is read afresh.
                if (link.count != opened) {
                    opened = link.count
                    scope.launch { refresh() }
                }
            }
            // The phone left home, or the server went down: the client keeps trying, and a moment's
            // gap (a Wi-Fi handover) is ridden out; past that the cast ends, as a Chromecast's does,
            // rather than showing a speaker playing that can't be reached.
            MaLink.State.LOST -> if (unreachable?.isActive != true) unreachable = scope.launch {
                delay(unreachableMs)
                Log.w(TAG, "$name's server has been out of reach for ${unreachableMs / 1000} s; the cast ends")
                gone()
            }
            MaLink.State.REFUSED -> gone()
            MaLink.State.CLOSED -> Unit
        }
    }

    internal fun onEvent(e: MaEvent) {
        when (e.event) {
            "player_updated" -> if (e.objectId == playerId) (e.data as? JSONObject)?.let(::onPlayer)
            "player_removed" -> if (e.objectId == playerId) gone()
            "queue_updated" -> if (e.objectId == queueId) (e.data as? JSONObject)?.let(::onQueue)
            "queue_items_updated" -> if (e.objectId == queueId) {
                (e.data as? JSONObject)?.let(::onQueue)
                reloadItems()
            }
            "queue_time_updated" -> if (e.objectId == queueId) (e.data as? Number)?.let { seconds ->
                val q = _queue.value
                // Stopped, or moved while paused: the place it's held at stands.
                if (q.state == "idle" || cued?.first == q.itemId) return
                _queue.value = q.copy(positionMs = (seconds.toDouble() * 1000).toLong(), at = SystemClock.elapsedRealtime())
                updateStatus()
            }
        }
    }

    /** A group of speakers, or one leading speakers synced to it: its volume is the group's. */
    @Volatile private var grouped = false

    private fun onPlayer(p: JSONObject) {
        if (p.has("type") || p.has("group_members")) {
            grouped = p.optString("type") == "group" || (p.optJSONArray("group_members")?.length() ?: 0) > 1
        }
        // A group's own volume_level isn't its volume: group_volume is, the loudest of its speakers.
        val key = if (grouped) "group_volume" else "volume_level"
        val volume = if (p.isNull(key)) _status.value.volume else p.optInt(key) / 100f
        _status.value = _status.value.copy(volume = volume)
        if (p.has("available") && !p.optBoolean("available", true)) gone()
    }

    internal fun onQueue(q: JSONObject) {
        val old = _queue.value
        val now = SystemClock.elapsedRealtime()
        val state = q.optString("state").ifBlank { "idle" }
        val itemId = q.optJSONObject("current_item")?.optString("queue_item_id")?.ifBlank { null }
        val elapsed = (q.optDouble("elapsed_time", 0.0) * 1000).toLong()
        // elapsed_time is as of elapsed_time_last_updated, in the server's unix seconds.
        val since = q.optDouble("elapsed_time_last_updated", 0.0).takeIf { it > 0 }
            ?.let { (System.currentTimeMillis() - it * 1000).toLong().coerceIn(0, 10_000) } ?: 0
        // A stopped queue (an Echo Show stops rather than pauses) reports 0:00; the song is held where it was.
        val stoppedHere = state == "idle" && elapsed == 0L && itemId != null && itemId == old.itemId
        // A place cued while paused holds until the song is played or another one is on.
        cued?.let { if (it.first != itemId || state == "playing") cued = null }
        val held = cued?.second
        _queue.value = MaQueue(
            state = state,
            index = if (q.isNull("current_index")) -1 else q.optInt("current_index", -1),
            itemId = itemId,
            positionMs = when {
                held != null -> held
                stoppedHere -> old.positionNow(now)
                state == "playing" -> elapsed + since
                else -> elapsed
            },
            at = now,
            shuffle = q.optBoolean("shuffle_enabled"),
            repeat = q.optString("repeat_mode").ifBlank { "off" },
            count = q.optInt("items", old.count),
        )
        // Songs it has that aren't read yet (or no longer has): read again.
        if (q.has("items") && q.optInt("items") != itemsCount || itemId != null && _items.value.none { it.id == itemId }) reloadItems()
        updateStatus()
    }

    /** The queue as the cast sheet sees it. */
    private fun updateStatus() {
        val q = _queue.value
        val item = _items.value.firstOrNull { it.id == q.itemId }
        _status.value = RemoteStatus(
            state = when {
                _status.value.state == RemoteState.GONE -> RemoteState.GONE
                q.state == "playing" -> RemoteState.PLAYING
                q.state == "paused" -> RemoteState.PAUSED
                else -> RemoteState.IDLE
            },
            positionMs = q.positionMs,
            at = q.at,
            volume = _status.value.volume,
            mediaId = item?.youTubeId ?: item?.uri,
        )
    }

    companion object {
        private const val TAG = "Cast"
        /** How far into a song the phone must be for it to start there on the speaker: a seek starts MA's stream over. */
        private const val SEEK_MIN_MS = 5_000L
        private const val START_SEEK_TRIES = 8
        private const val START_SEEK_GAP_MS = 1_000L
        /** How many songs go in each `play_media` after the first. */
        private const val BATCH = 25
        /** How many of the queue's songs are read: for a longer queue, those around its current song. */
        private const val ITEMS_MAX = 500
        /** How many songs before the current one are read, in a queue longer than [ITEMS_MAX]. */
        private const val ITEMS_BEFORE = 100
        private const val ITEMS_SETTLE_MS = 300L
        /** How long the server may be out of reach before the cast ends. */
        const val UNREACHABLE_MS = 20_000L

        /** How a YouTube song is handed to MA's YouTube Music provider, which fetches it itself. */
        fun youTubeUri(videoId: String, provider: String = "ytmusic") = "$provider://track/$videoId"

        /**
         * The provider, of [providers] as MA lists them, that a YouTube song goes to: one working
         * (available), whose domain is YouTube Music's own or one built on it (`ytmusic_free`),
         * the official one first. MA reads the address's scheme as a provider instance or a
         * domain, so the instance is named, which is the one that's working.
         */
        internal fun youTubeMusicOf(providers: List<JSONObject>): String? = providers
            .filter { it.optString("domain").startsWith("ytmusic") && it.optBoolean("available", true) }
            .sortedBy { if (it.optString("domain") == "ytmusic") 0 else 1 }
            .firstNotNullOfOrNull { p -> p.optString("instance_id").ifBlank { null } ?: p.optString("domain").ifBlank { null } }

        /** The YouTube id in a YouTube Music provider's address (`ytmusic_free--a1b2://track/<id>`), or null. */
        internal fun youTubeIdOf(uri: String?): String? =
            uri?.let { Regex("^ytmusic[a-z_]*(--[^:/]+)?://track/([A-Za-z0-9_-]{11})$").find(it) }?.groupValues?.get(2)

        /** A queue item as MA lists it. */
        internal fun itemOf(item: JSONObject): MaItem? {
            val id = item.optString("queue_item_id").ifBlank { null } ?: return null
            val track = item.optJSONObject("media_item")
            val artists = track?.optJSONArray("artists")
            val image = item.optJSONObject("image")?.optString("path")
                ?: track?.optJSONObject("metadata")?.optJSONArray("images")?.optJSONObject(0)?.optString("path")
            val seconds = item.optDouble("duration", 0.0).takeIf { it > 0 } ?: track?.optDouble("duration", 0.0) ?: 0.0
            return MaItem(
                id = id,
                uri = uriOf(item),
                title = track?.optString("name")?.ifBlank { null } ?: item.optString("name"),
                artist = artists?.let { a -> (0 until a.length()).mapNotNull { a.optJSONObject(it)?.optString("name")?.ifBlank { null } } }.orEmpty().joinToString(", "),
                album = track?.optJSONObject("album")?.optString("name")?.ifBlank { null },
                imageUrl = image?.takeIf { it.startsWith("http") },
                durationMs = (seconds * 1000).toLong(),
            )
        }

        /**
         * A song played from an address, as a whole track for MA's built-in provider. Given
         * only the address, MA names a track from the stream's own tags, and the phone's
         * streams have none, so the speaker showed the address. With an image, MA keeps
         * the title, artist and artwork sent here.
         */
        internal fun builtinTrack(media: CastMedia): JSONObject {
            fun mapping(type: String, name: String) = JSONObject()
                .put("item_id", name).put("provider", "builtin").put("name", name).put("media_type", type)
            val track = JSONObject()
                .put("item_id", media.url)
                .put("provider", "builtin")
                .put("name", media.title)
                .put("media_type", "track")
                .put("provider_mappings", JSONArray().put(JSONObject()
                    .put("item_id", media.url).put("provider_domain", "builtin").put("provider_instance", "builtin").put("available", true)))
            if (media.durationMs > 0) track.put("duration", media.durationMs / 1000)
            if (media.artist.isNotBlank()) track.put("artists", JSONArray().put(mapping("artist", media.artist)))
            media.album?.takeIf { it.isNotBlank() }?.let { track.put("album", mapping("album", it)) }
            media.imageUrl?.let { image ->
                track.put("metadata", JSONObject().put("images", JSONArray().put(JSONObject()
                    .put("type", "thumb").put("path", image).put("provider", "builtin").put("remotely_accessible", true))))
            }
            return track
        }

        /** The URI of a queue item, from its media item (or MA's own link for it). */
        internal fun uriOf(item: JSONObject): String? =
            item.optJSONObject("media_item")?.optString("uri")?.ifBlank { null }
                ?: item.optJSONObject("streamdetails")?.optString("uri")?.ifBlank { null }

        /**
         * Whether a queue item's [uri] is the song sent as [sent]. MA may name a provider
         * instance in the scheme (`ytmusic--a1b2://track/…`) and wraps a plain address as
         * one of its own, with the address inside, so the two are compared loosely.
         */
        internal fun sameMedia(uri: String, sent: String): Boolean {
            if (uri == sent) return true
            fun bare(u: String) = u.replaceFirst(Regex("^([a-z_]+)--[^:]+://"), "$1://")
            if (bare(uri) == bare(sent)) return true
            if (sent.startsWith("http")) {
                val decoded = runCatching { URLDecoder.decode(uri, "UTF-8") }.getOrDefault(uri)
                return sent in decoded || sent.substringAfterLast('/').let { it.length > 8 && it in decoded }
            }
            val track = sent.substringAfter("://track/", "").takeIf { it.isNotEmpty() } ?: return false
            return uri.endsWith("/track/$track")
        }
    }
}
