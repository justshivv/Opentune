package com.opentune.data

import android.content.Context
import com.opentune.data.model.Song
import com.opentune.playback.PlayerConnection
import java.lang.ref.WeakReference
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Local Wi-Fi client that discovers OpenTune Desktop on the home network and sends
 * the currently playing song, exact playback position, and upcoming queue to the PC.
 */
object PcHandoffClient {
    const val DEFAULT_PORT = 48721
    private const val DISCOVERY_PORT = 48722
    private const val DISCOVERY_MAGIC = "OPENTUNE_PC_DISCOVER"
    private const val PREFS_NAME = "opentune_pc_handoff_client"
    private const val KEY_HOST = "host"
    private const val KEY_PORT = "port"
    private const val KEY_PIN = "pin"
    private const val KEY_NAME = "name"
    private const val KEY_PAUSE = "pause_on_send"

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    enum class QueueMode(val wire: String) {
        PLAY_NOW("replace"),
        PLAY_NEXT("play_next"),
        ADD_TO_QUEUE("add_to_queue"),
    }

    @Volatile private var playerRef: WeakReference<PlayerConnection>? = null

    data class SavedPc(
        val host: String = "",
        val port: Int = DEFAULT_PORT,
        val pin: String = "",
        val name: String = "",
        val pauseOnSend: Boolean = true,
    ) {
        val isConfigured: Boolean get() = host.isNotBlank() && pin.length == 6
        val displayName: String get() = name.ifBlank { host.ifBlank { "Your PC" } }
    }

    @Serializable
    data class DiscoveredPc(
        val app: String = "OpenTune-PC",
        val name: String = "OpenTune PC",
        val ip: String = "",
        val port: Int = DEFAULT_PORT,
    )

    @Serializable
    data class PingResponse(
        val app: String = "",
        val name: String = "OpenTune PC",
        val port: Int = DEFAULT_PORT,
        val playing: Boolean = false,
        val title: String? = null,
        val artist: String? = null,
    )

    @Serializable
    private data class HandoffSong(
        val videoId: String,
        val title: String,
        val artist: String = "",
        val thumbnailUrl: String? = null,
        val durationText: String? = null,
    )

    @Serializable
    private data class HandoffRequest(
        val songs: List<HandoffSong>,
        val index: Int,
        val positionMs: Long,
        val play: Boolean = true,
        val mode: String = "replace",
    )

    @Serializable
    private data class ControlRequest(val action: String)

    @Serializable
    private data class StatusResponse(val ok: Boolean = false, val message: String = "")

    private val _saved = MutableStateFlow(SavedPc())
    val saved: StateFlow<SavedPc> = _saved.asStateFlow()

    fun bindPlayer(player: PlayerConnection) {
        playerRef = WeakReference(player)
    }

    fun load(context: Context): SavedPc {
        val p = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pc = SavedPc(
            host = p.getString(KEY_HOST, "")?.trim().orEmpty(),
            port = p.getInt(KEY_PORT, DEFAULT_PORT),
            pin = p.getString(KEY_PIN, "")?.trim().orEmpty(),
            name = p.getString(KEY_NAME, "")?.trim().orEmpty(),
            pauseOnSend = p.getBoolean(KEY_PAUSE, true),
        )
        _saved.value = pc
        return pc
    }

    fun save(context: Context, pc: SavedPc) {
        val clean = pc.copy(
            host = pc.host.trim(),
            pin = pc.pin.trim(),
            name = pc.name.trim(),
            port = if (pc.port in 1..65535) pc.port else DEFAULT_PORT,
        )
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_HOST, clean.host)
            .putInt(KEY_PORT, clean.port)
            .putString(KEY_PIN, clean.pin)
            .putString(KEY_NAME, clean.name)
            .putBoolean(KEY_PAUSE, clean.pauseOnSend)
            .apply()
        _saved.value = clean
    }

    suspend fun discover(timeoutMs: Int = 1500): List<DiscoveredPc> = withContext(Dispatchers.IO) {
        val found = linkedMapOf<String, DiscoveredPc>()
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 350
                val payload = DISCOVERY_MAGIC.toByteArray(Charsets.UTF_8)
                val targets = buildSet {
                    add(InetAddress.getByName("255.255.255.255"))
                    runCatching {
                        val ifaces = NetworkInterface.getNetworkInterfaces()
                        while (ifaces != null && ifaces.hasMoreElements()) {
                            val iface = ifaces.nextElement()
                            if (!iface.isUp || iface.isLoopback) continue
                            for (ia in iface.interfaceAddresses) {
                                val bcast = ia.broadcast
                                if (bcast is Inet4Address) add(bcast)
                            }
                        }
                    }
                }
                for (addr in targets) {
                    runCatching {
                        socket.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                    }
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buf, buf.size)
                    val ok = runCatching { socket.receive(packet); true }.getOrDefault(false)
                    if (!ok) continue
                    val raw = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    runCatching { json.decodeFromString<DiscoveredPc>(raw) }.onSuccess { reply ->
                        val ip = reply.ip.ifBlank { packet.address.hostAddress.orEmpty() }
                        if (ip.isNotBlank()) found[ip] = reply.copy(ip = ip)
                    }
                }
            }
        }
        found.values.toList()
    }

    suspend fun ping(host: String, port: Int = DEFAULT_PORT): Result<PingResponse> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "http://${host.trim()}:$port/ping"
            val req = Request.Builder().url(url).get().build()
            http.newCall(req).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) error("HTTP ${res.code}")
                json.decodeFromString<PingResponse>(body)
            }
        }
    }

    suspend fun sendCurrentPlayback(context: Context): Result<String> {
        val pc = load(context)
        if (!pc.isConfigured) return Result.failure(IllegalStateException("Set up your PC IP and PIN first."))
        val player = playerRef?.get() ?: return Result.failure(IllegalStateException("Player unavailable."))

        val currentSong: Song = player.currentSong.value
            ?: return Result.failure(IllegalStateException("No song selected."))
        val fullQueue = player.queue.value.ifEmpty { listOf(currentSong) }
        val currentIdx = player.currentIndex.value.coerceIn(fullQueue.indices)
        // Send a window around the current song so large queues stay fast.
        val windowStart = (currentIdx - 5).coerceAtLeast(0)
        val windowEnd = (currentIdx + 35).coerceAtMost(fullQueue.size)
        val slice = fullQueue.subList(windowStart, windowEnd)
        val relativeIndex = (currentIdx - windowStart).coerceIn(slice.indices)
        val positionMs = withContext(Dispatchers.Main) { player.currentPositionMs().coerceAtLeast(0L) }

        val payload = HandoffRequest(
            songs = slice.map {
                HandoffSong(
                    videoId = it.videoId,
                    title = it.title,
                    artist = it.artist,
                    thumbnailUrl = it.thumbnailUrl,
                    durationText = it.durationText,
                )
            },
            index = relativeIndex,
            positionMs = positionMs,
            play = true,
        )

        var result = postHandoff(pc.host, pc.port, pc.pin, payload)
        // If the saved IP didn't answer (e.g. router reassigned DHCP IP), try auto-discovery once.
        if (result.isFailure) {
            val discovered = discover(timeoutMs = 1000)
            val match = discovered.firstOrNull { it.name.equals(pc.name, ignoreCase = true) } ?: discovered.firstOrNull()
            if (match != null && match.ip != pc.host) {
                val retry = postHandoff(match.ip, match.port, pc.pin, payload)
                if (retry.isSuccess) {
                    save(context, pc.copy(host = match.ip, port = match.port, name = match.name))
                    result = retry
                }
            }
        }

        if (result.isSuccess && pc.pauseOnSend) {
            withContext(Dispatchers.Main) { player.pause() }
        }
        return result
    }

    /** Sends one or more [songs] to the paired PC to play now, play next, or append to its queue. */
    suspend fun sendSongs(context: Context, songs: List<Song>, mode: QueueMode): Result<String> {
        val pc = load(context)
        if (!pc.isConfigured) return Result.failure(IllegalStateException("Set up your PC IP and PIN first."))
        val valid = songs.filter { it.videoId.isNotBlank() }
        if (valid.isEmpty()) return Result.failure(IllegalStateException("No songs to send."))

        val payload = HandoffRequest(
            songs = valid.map {
                HandoffSong(
                    videoId = it.videoId,
                    title = it.title,
                    artist = it.artist,
                    thumbnailUrl = it.thumbnailUrl,
                    durationText = it.durationText,
                )
            },
            index = 0,
            positionMs = 0L,
            play = true,
            mode = mode.wire,
        )

        var result = postHandoff(pc.host, pc.port, pc.pin, payload)
        if (result.isFailure) {
            val discovered = discover(timeoutMs = 1000)
            val match = discovered.firstOrNull { it.name.equals(pc.name, ignoreCase = true) } ?: discovered.firstOrNull()
            if (match != null && match.ip != pc.host) {
                val retry = postHandoff(match.ip, match.port, pc.pin, payload)
                if (retry.isSuccess) {
                    save(context, pc.copy(host = match.ip, port = match.port, name = match.name))
                    result = retry
                }
            }
        }
        return result
    }

    /** Fire-and-forget helper for menus that close immediately on tap; reports outcome via [Pills]. */
    fun sendSongsAsync(context: Context, songs: List<Song>, mode: QueueMode) {
        val appCtx = context.applicationContext
        bgScope.launch {
            sendSongs(appCtx, songs, mode)
                .onSuccess { msg -> Pills.info(msg, appCtx) }
                .onFailure { err -> Pills.error(err.message ?: "Could not connect to PC", appCtx) }
        }
    }

    private suspend fun postHandoff(host: String, port: Int, pin: String, payload: HandoffRequest): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "http://${host.trim()}:$port/handoff"
            val body = json.encodeToString(payload).toRequestBody(jsonMediaType)
            val req = Request.Builder()
                .url(url)
                .header("X-OpenTune-Pin", pin.trim())
                .post(body)
                .build()
            http.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                val parsed = runCatching { json.decodeFromString<StatusResponse>(raw) }.getOrNull()
                if (!res.isSuccessful) {
                    error(parsed?.message?.ifBlank { "Error HTTP ${res.code}" } ?: "Error HTTP ${res.code}")
                }
                parsed?.message?.ifBlank { "Sent to your PC" } ?: "Sent to your PC"
            }
        }
    }

    suspend fun sendControl(context: Context, action: String): Result<String> = withContext(Dispatchers.IO) {
        val pc = load(context)
        if (!pc.isConfigured) return@withContext Result.failure(IllegalStateException("Set up your PC first."))
        runCatching {
            val url = "http://${pc.host.trim()}:${pc.port}/control"
            val body = json.encodeToString(ControlRequest(action)).toRequestBody(jsonMediaType)
            val req = Request.Builder()
                .url(url)
                .header("X-OpenTune-Pin", pc.pin.trim())
                .post(body)
                .build()
            http.newCall(req).execute().use { res ->
                val raw = res.body?.string().orEmpty()
                val parsed = runCatching { json.decodeFromString<StatusResponse>(raw) }.getOrNull()
                if (!res.isSuccessful) error(parsed?.message ?: "Error HTTP ${res.code}")
                parsed?.message ?: "OK"
            }
        }
    }
}
