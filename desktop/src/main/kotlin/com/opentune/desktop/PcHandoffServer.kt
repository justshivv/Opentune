package com.opentune.desktop

import com.opentune.data.model.Song
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Local Wi-Fi receiver for phone-to-PC song handoff.
 * - HTTP server on port [HTTP_PORT] (default 48721) accepting `/ping`, `/handoff`, and `/control`.
 * - UDP discovery responder on port [DISCOVERY_PORT] (default 48722) so OpenTune Android finds
 *   this PC automatically on the same Wi-Fi without typing an IP.
 * - Protected by a 6-digit PIN persisted locally (can be regenerated anytime in Settings).
 */
object PcHandoffServer {
    const val HTTP_PORT = 48721
    const val DISCOVERY_PORT = 48722
    private const val DISCOVERY_MAGIC = "OPENTUNE_PC_DISCOVER"
    private const val PREFS_NAME = "opentune_pc_handoff"
    private const val KEY_PIN = "pin"
    private const val KEY_ENABLED = "enabled"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, 0) }
    private val random = SecureRandom()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _pin = MutableStateFlow("000000")
    val pin: StateFlow<String> = _pin.asStateFlow()

    private val _lastEvent = MutableStateFlow<String?>(null)
    val lastEvent: StateFlow<String?> = _lastEvent.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private var httpServer: HttpServer? = null
    private var udpSocket: DatagramSocket? = null
    @Volatile private var udpRunning = false

    @Serializable
    data class HandoffSong(
        val videoId: String,
        val title: String,
        val artist: String = "",
        val thumbnailUrl: String? = null,
        val durationText: String? = null,
    )

    @Serializable
    data class HandoffRequest(
        val songs: List<HandoffSong> = emptyList(),
        val index: Int = 0,
        val positionMs: Long = 0L,
        val play: Boolean = true,
        val mode: String = "replace",
    )

    @Serializable
    data class ControlRequest(
        val action: String,
    )

    @Serializable
    data class PingResponse(
        val app: String = "OpenTune-PC",
        val name: String,
        val port: Int = HTTP_PORT,
        val playing: Boolean = false,
        val title: String? = null,
        val artist: String? = null,
    )

    @Serializable
    data class DiscoveryReply(
        val app: String = "OpenTune-PC",
        val name: String,
        val ip: String,
        val port: Int = HTTP_PORT,
    )

    @Serializable
    data class StatusResponse(
        val ok: Boolean,
        val message: String,
    )

    fun start() {
        _enabled.value = prefs.getBoolean(KEY_ENABLED, true)
        val savedPin = prefs.getString(KEY_PIN, null)?.takeIf { it.length == 6 && it.all(Char::isDigit) }
        _pin.value = savedPin ?: generatePin().also { prefs.edit().putString(KEY_PIN, it).apply() }
        if (!_enabled.value) return
        startServers()
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs.edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) startServers() else stop()
    }

    fun regeneratePin(): String {
        val next = generatePin()
        _pin.value = next
        prefs.edit().putString(KEY_PIN, next).apply()
        return next
    }

    private fun generatePin(): String = "%06d".format(random.nextInt(1_000_000))

    fun localIps(): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (ifaces.hasMoreElements()) {
                val iface = ifaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        out.add(addr.hostAddress)
                    }
                }
            }
        }
        return out.distinct().sortedBy { ip ->
            when {
                ip.startsWith("192.168.") -> 0
                ip.startsWith("10.") -> 1
                else -> 2
            }
        }
    }

    fun pcName(): String = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("OpenTune PC")

    @Synchronized
    private fun startServers() {
        if (_running.value) return
        _error.value = null
        runCatching {
            val server = HttpServer.create(InetSocketAddress("0.0.0.0", HTTP_PORT), 16)
            server.executor = Executors.newCachedThreadPool { r -> Thread(r, "pc-handoff-http").apply { isDaemon = true } }
            server.createContext("/ping") { ex -> handle(ex, ::handlePing) }
            server.createContext("/handoff") { ex -> handle(ex, ::handleHandoff) }
            server.createContext("/control") { ex -> handle(ex, ::handleControl) }
            server.start()
            httpServer = server
            _running.value = true
        }.onFailure { err ->
            _error.value = "Could not open port $HTTP_PORT: ${err.message}"
            _running.value = false
            return
        }
        startUdpDiscovery()
    }

    private fun startUdpDiscovery() {
        if (udpRunning) return
        udpRunning = true
        Thread({
            runCatching {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", DISCOVERY_PORT))
                }
                udpSocket = sock
                val buf = ByteArray(512)
                while (udpRunning && !sock.isClosed) {
                    val packet = DatagramPacket(buf, buf.size)
                    runCatching { sock.receive(packet) }.onFailure { break }
                    val msg = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (msg == DISCOVERY_MAGIC) {
                        val ip = localIps().firstOrNull() ?: continue
                        val reply = json.encodeToString(DiscoveryReply(name = pcName(), ip = ip, port = HTTP_PORT))
                        val bytes = reply.toByteArray(Charsets.UTF_8)
                        val out = DatagramPacket(bytes, bytes.size, packet.address, packet.port)
                        runCatching { sock.send(out) }
                    }
                }
            }
            udpRunning = false
        }, "pc-handoff-udp").apply { isDaemon = true; start() }
    }

    @Synchronized
    fun stop() {
        udpRunning = false
        runCatching { udpSocket?.close() }
        udpSocket = null
        runCatching { httpServer?.stop(0) }
        httpServer = null
        _running.value = false
    }

    private fun handle(ex: HttpExchange, block: (HttpExchange) -> Unit) {
        try {
            ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            block(ex)
        } catch (t: Throwable) {
            runCatching { respond(ex, 500, StatusResponse(false, t.message ?: "Internal error")) }
        } finally {
            runCatching { ex.close() }
        }
    }

    private fun handlePing(ex: HttpExchange) {
        val current = Player.current
        val body = json.encodeToString(
            PingResponse(
                name = pcName(),
                port = HTTP_PORT,
                playing = Player.playing.value,
                title = current?.title,
                artist = current?.artist,
            ),
        )
        respondRaw(ex, 200, body)
    }

    private fun checkPin(ex: HttpExchange): Boolean {
        val sent = ex.requestHeaders.getFirst("X-OpenTune-Pin")?.trim().orEmpty()
        if (sent != _pin.value) {
            respond(ex, 403, StatusResponse(false, "Invalid PIN"))
            return false
        }
        return true
    }

    private fun handleHandoff(ex: HttpExchange) {
        if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
            respond(ex, 405, StatusResponse(false, "Use POST"))
            return
        }
        if (!checkPin(ex)) return
        val raw = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
        val req = runCatching { json.decodeFromString<HandoffRequest>(raw) }.getOrElse {
            respond(ex, 400, StatusResponse(false, "Invalid JSON"))
            return
        }
        val songs = req.songs
            .filter { it.videoId.isNotBlank() }
            .map { Song(videoId = it.videoId, title = it.title.ifBlank { "Untitled" }, artist = it.artist, thumbnailUrl = it.thumbnailUrl, durationText = it.durationText) }
        if (songs.isEmpty()) {
            respond(ex, 400, StatusResponse(false, "Empty song list"))
            return
        }
        val idx = req.index.coerceIn(songs.indices)
        val posMs = req.positionMs.coerceAtLeast(0L)
        val song = songs[idx]
        when (req.mode.lowercase()) {
            "play_next", "next" -> {
                Player.playNext(songs)
                _lastEvent.value = "Up next: ${song.title}"
                respond(ex, 200, StatusResponse(true, "Playing next on PC: ${song.title}"))
            }
            "add_to_queue", "queue" -> {
                Player.addToQueue(songs)
                _lastEvent.value = "Added to queue: ${song.title}"
                respond(ex, 200, StatusResponse(true, "Added to PC queue: ${song.title}"))
            }
            else -> {
                Player.playAll(songs, idx, startAtMs = posMs)
                _lastEvent.value = "Received: ${song.title}"
                respond(ex, 200, StatusResponse(true, "Playing ${song.title}"))
            }
        }
    }

    private fun handleControl(ex: HttpExchange) {
        if (!ex.requestMethod.equals("POST", ignoreCase = true)) {
            respond(ex, 405, StatusResponse(false, "Use POST"))
            return
        }
        if (!checkPin(ex)) return
        val raw = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
        val req = runCatching { json.decodeFromString<ControlRequest>(raw) }.getOrElse {
            respond(ex, 400, StatusResponse(false, "Invalid JSON"))
            return
        }
        when (req.action.lowercase()) {
            "play_pause", "toggle" -> Player.toggle()
            "next" -> Player.next()
            "previous", "prev" -> Player.previous()
            else -> {
                respond(ex, 400, StatusResponse(false, "Unknown action: ${req.action}"))
                return
            }
        }
        respond(ex, 200, StatusResponse(true, "OK"))
    }

    private fun respond(ex: HttpExchange, code: Int, payload: StatusResponse) {
        respondRaw(ex, code, json.encodeToString(payload))
    }

    private fun respondRaw(ex: HttpExchange, code: Int, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        ex.sendResponseHeaders(code, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }
}
