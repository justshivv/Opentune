package com.opentune.data.discord

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import com.opentune.data.DebugLog as Log
import com.opentune.data.Http
import com.opentune.data.KeystoreSealer
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject

/**
 * "Playing on OpenTune" on the listener's Discord profile, from the phone.
 *
 * A phone has no Discord app socket to talk to, as the desktop does, and
 * Discord offers no API for another app to set someone's status. So, as on
 * the web player, the account's own token (read from Discord's sign-in page
 * in Settings, never typed) opens a gateway session that carries the card.
 * The token is kept encrypted with a key from the phone's keystore, and is
 * sent nowhere but discord.com. Signing out forgets it.
 *
 * The gateway client follows the web player's (web/extension/lib/discord.ts):
 * reconnect with a doubling back-off, a heartbeat watchdog, and the last card
 * replayed onto each new session. Paused or loading, the card stays and
 * waits frozen, without a clock; it comes down when nothing is loaded,
 * and the session dies with the app either way.
 */
object DiscordRpc {
    data class Account(val token: String, val id: String, val name: String, val username: String, val avatarUrl: String?)

    /** What's playing, for the card. */
    data class NowPlaying(
        val videoId: String,
        val title: String,
        val artist: String,
        val album: String?,
        val artworkUrl: String?,
        val durationMs: Long,
        val positionMs: Long,
        val rate: Float,
        val playing: Boolean,
        /** The stream's quality line ("Lossless · 16-bit · 44.1 kHz"), when known. */
        val quality: String? = null,
    )

    enum class Status { Off, Connecting, Ready, Error }

    /** Replaced in tests. */
    internal var gatewayUrl = "wss://gateway.discord.gg/?v=10&encoding=json"

    /**
     * One bounded account check after Discord refuses a sign-in: the HTTP
     * status of GET /users/@me, or null when Discord didn't answer. No
     * retry — a second ask teaches nothing the first didn't. Replaced in tests.
     */
    internal var probeMe: (String) -> Int? = { token ->
        runCatching {
            val client = Http.client.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
            val request = Request.Builder().url("$API/users/@me").header("Authorization", token).build()
            client.newCall(request).execute().use { it.code }
        }.getOrNull()
    }

    /**
     * SHA-256 of a token Discord turned away at the gateway (4004). While it
     * stands, that token never opens another gateway session — asking again
     * with a refused sign-in only risks the account. Kept across restarts,
     * cleared by a fresh sign-in or signing out. The hash, never the token.
     */
    @Volatile private var refusedHash: String? = null

    private fun hashOf(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun isRefused(token: String): Boolean = refusedHash != null && refusedHash == hashOf(token)

    internal fun forgetRefused() {
        refusedHash = null
        prefs?.edit()?.remove("refused")?.apply()
    }

    /**
     * Discord hung up with 4004: this sign-in was refused. Latch the token
     * first, so nothing rebuilds the gateway with it, then ask once whether
     * the account itself is dead (401: forget it honestly) or alive but
     * refused here (200: keep the name, never ask the gateway again). No
     * answer either way keeps the account as it was.
     */
    private fun onRefused(token: String) {
        val hash = hashOf(token)
        _status.value = Status.Error
        _problem.value = "Discord turned this sign-in away, so nothing shows on your profile. Connecting again may not help."
        if (refusedHash == hash) return
        refusedHash = hash
        prefs?.edit()?.putString("refused", hash)?.apply()
        scope.launch {
            val code = probeMe(token)
            Log.w(TAG, "Discord refused the sign-in (4004); account check: ${code ?: "no answer"}")
            if (code == 401 && _account.value?.token == token) {
                gateway = null
                _account.value = null
                _problem.value = "This Discord sign-in is no longer valid, so nothing shows on your profile. Connect again to keep showing your song."
                prefs?.edit()?.remove("account")?.apply()
            }
        }
    }
    private const val API = "https://discord.com/api/v10"
    /** The "Get OpenTune" button's page: the repository link the dashboard last set. */
    private val PROJECT_URL get() = com.opentune.data.config.RemoteConfig.current.github
    private const val APP_NAME = "NepTune"
    /**
     * The app's mark for the card's badge: a hosted copy of the logo. Discord
     * resolves https URLs in the image slots, while Rich Presence asset keys
     * are not resolved for a gateway presence and render as a broken badge.
     */
    private const val LOGO_URL = "https://raw.githubusercontent.com/justshivv/Opentune/main/site/icon-512.png"
    private const val LABEL_MAX = 32
    private const val TEXT_MAX = 128
    private const val MIN_RETRY_MS = 1_000L
    private const val MAX_RETRY_MS = 60_000L
    /** A card cleared this long with nothing new: the session closes too. */
    private const val IDLE_CLOSE_MS = 5 * 60_000L
    private const val KEY_ALIAS = "opentune.discord"
    private val APP_ID = Regex("[0-9]{17,20}")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var prefs: SharedPreferences? = null

    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account.asStateFlow()
    private val _enabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    private val _status = MutableStateFlow(Status.Off)
    val status: StateFlow<Status> = _status.asStateFlow()
    private val _problem = MutableStateFlow<String?>(null)
    private val _card = MutableStateFlow(DiscordCard.DEFAULT)
    /** How the listener's card reads; the app's mark is never part of the choice. */
    val card: StateFlow<DiscordCard> = _card.asStateFlow()
    private val _now = MutableStateFlow<NowPlaying?>(null)
    /** The song on the card right now, for the design page's live example. */
    val now: StateFlow<NowPlaying?> = _now.asStateFlow()

    fun setCard(card: DiscordCard) {
        _card.value = card
        prefs?.edit()?.putString("card", JSONObject().apply {
            put("heading", card.heading); put("details", card.details); put("state", card.state)
            put("quality", card.showQuality); put("album", card.showAlbum)
            put("buttons", card.showButtons); put("progress", card.showProgress)
            put("paused", card.pausedText)
        }.toString())?.apply()
        last?.let { update(it) }
    }
    val problem: StateFlow<String?> = _problem.asStateFlow()

    /** OpenTune's own Discord application, from the build; empty in a build without one. */
    private val applicationId: String get() = com.opentune.core.BuildConfig.DISCORD_APP_ID.takeIf { it.matches(APP_ID) }.orEmpty()

    fun init(context: Context) {
        val p = context.getSharedPreferences("discord", Context.MODE_PRIVATE)
        prefs = p
        _enabled.value = p.getBoolean("enabled", true)
        refusedHash = p.getString("refused", null)
        p.getString("card", null)?.let { saved ->
            runCatching {
                val j = JSONObject(saved)
                _card.value = DiscordCard(
                    heading = j.optString("heading", DiscordCard.DEFAULT.heading),
                    details = j.optString("details", DiscordCard.DEFAULT.details),
                    state = j.optString("state", DiscordCard.DEFAULT.state),
                    showQuality = j.optBoolean("quality", true),
                    showAlbum = j.optBoolean("album", true),
                    showButtons = j.optBoolean("buttons", true),
                    showProgress = j.optBoolean("progress", true),
                    pausedText = j.optString("paused", DiscordCard.DEFAULT.pausedText),
                )
            }
        }
        val sealed = p.getString("account", null) ?: return
        // Off the main thread: the phone's keystore can take long to answer.
        scope.launch(Dispatchers.IO) {
            val saved = runCatching {
                val json = JSONObject(sealer.open(sealed))
                Account(
                    json.getString("token"), json.getString("id"), json.getString("name"),
                    json.getString("username"), json.optString("avatar").takeIf { it.isNotBlank() },
                )
            }.onFailure { Log.w(TAG, "Couldn't read the saved Discord account", it) }.getOrNull()
            withContext(Dispatchers.Main) {
                // Signed in again, or out, meanwhile: that stands.
                if (p.getString("account", null) != sealed || _account.value != null) return@withContext
                if (saved == null) p.edit().remove("account").apply()
                else {
                    _account.value = saved
                    if (isRefused(saved.token)) {
                        _status.value = Status.Error
                        _problem.value = "Discord turned this sign-in away, so nothing shows on your profile. Connecting again may not help."
                    }
                    // The song that started before the account was read.
                    last?.let { update(it) }
                }
            }
        }
    }

    /** Checks [token] with Discord and keeps it with the account it belongs to. */
    suspend fun signIn(token: String): Result<Account> = withContext(Dispatchers.IO) {
        runCatching {
            val clean = token.trim().removeSurrounding("\"")
            require(clean.length > 20) { "That isn't a Discord token" }
            val me = JSONObject(api(clean, "/users/@me"))
            val id = me.getString("id")
            val avatar = me.optString("avatar").takeIf { it.isNotBlank() && it != "null" }
            val account = Account(
                token = clean,
                id = id,
                name = me.optString("global_name").takeIf { it.isNotBlank() && it != "null" } ?: me.getString("username"),
                username = me.getString("username"),
                avatarUrl = avatar?.let { "https://cdn.discordapp.com/avatars/$id/$it.png" },
            )
            val json = JSONObject().put("token", account.token).put("id", account.id).put("name", account.name)
                .put("username", account.username).put("avatar", account.avatarUrl.orEmpty())
            prefs?.edit()?.putString("account", sealer.seal(json.toString()))?.apply()
            _account.value = account
            _problem.value = null
            forgetRefused()
            gateway?.close()
            gateway = null
            last?.let { update(it) }
            account
        }
    }

    fun signOut() {
        gateway?.close()
        gateway = null
        _account.value = null
        _status.value = Status.Off
        _problem.value = null
        forgetRefused()
        prefs?.edit()?.remove("account")?.apply()
        sealer.forget()
    }

    fun setEnabled(on: Boolean) {
        _enabled.value = on
        prefs?.edit()?.putBoolean("enabled", on)?.apply()
        if (!on) {
            gateway?.clear()
            gateway?.close()
            gateway = null
            _status.value = Status.Off
        } else last?.let { update(it) }
    }
    /** The app is going away: the card comes down and the session closes at once. */
    fun closeSession() {
        pending?.cancel()
        idle?.cancel()
        gateway?.clear()
        gateway?.close()
        gateway = null
        _status.value = Status.Off
    }

    private var last: NowPlaying? = null
    private var gateway: Gateway? = null
    private var idle: Job? = null
    private var pending: Job? = null

    /** The song playing now, or null when nothing is; the card follows it. */
    fun update(now: NowPlaying?) {
        last = now
        _now.value = now
        val account = _account.value ?: return
        if (!_enabled.value) return
        // A sign-in Discord turned away never opens another session.
        if (isRefused(account.token)) return
        pending?.cancel()
        pending = scope.launch {
            // Nothing loaded at all: the card comes down, and the session
            // follows it after a while. A loaded song, playing or not, keeps
            // its card — presence() leaves the clock off a paused one.
            if (now == null) {
                gateway?.clear()
                idle?.cancel()
                idle = scope.launch {
                    delay(IDLE_CLOSE_MS)
                    gateway?.close()
                    gateway = null
                    _status.value = Status.Off
                }
                return@launch
            }
            idle?.cancel()
            val g = gateway ?: Gateway(account.token).also { gateway = it }
            val presence = runCatching { presence(account.token, now) }.getOrElse {
                Log.w(TAG, "Couldn't build the Discord card", it)
                return@launch
            }
            g.send(presence)
        }
    }

    // ---- The card -----------------------------------------------------------------

    private fun fit(text: String, max: Int): String {
        val t = text.trim()
        val clipped = if (t.length > max) t.take(max - 1).trimEnd() + "…" else t
        return clipped.padEnd(2, ' ')
    }

    private val artwork = object : LinkedHashMap<String, String?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?) = size > 50
    }

    /** Discord's own copy of an image on the web, as an `mp:` asset, so the card shows it. */
    private fun externalAsset(token: String, url: String): String? {
        val app = applicationId.ifEmpty { return null }
        synchronized(artwork) { if (artwork.containsKey(url)) return artwork[url] }
        val asset = runCatching {
            val body = JSONObject().put("urls", JSONArray().put(url)).toString()
            val list = JSONArray(api(token, "/applications/$app/external-assets", body))
            list.optJSONObject(0)?.optString("external_asset_path")?.takeIf { it.isNotBlank() }?.let { "mp:$it" }
        }.getOrNull()
        synchronized(artwork) { artwork[url] = asset }
        return asset
    }

    /** "Paused · 3:39 / 8:27": where a paused song stands, and its length when known. */
    fun pausedState(now: NowPlaying, word: String = "Paused"): String {
        val at = com.opentune.data.connect.lengthText(now.positionMs.coerceAtLeast(0))
        val label = word.ifBlank { "Paused" }
        return if (now.durationMs > 0) "$label · $at / ${com.opentune.data.connect.lengthText(now.durationMs)}" else "$label · $at"
    }

    internal fun presence(token: String, now: NowPlaying): JSONObject {
        val wall = System.currentTimeMillis()
        val rate = if (now.rate > 0f) now.rate else 1f
        val watch = "https://music.youtube.com/watch?v=${now.videoId}"
        val art = now.artworkUrl?.takeIf { it.startsWith("http") }
        val image = art?.let { externalAsset(token, it) ?: it }
        // Discord heads the card with the activity's name, so the name carries the
        // song after the app's: "Listening to OpenTune · <title>", as LastWave's does.
        val card = _card.value
        val heading = fit(card.fill(card.heading, now).ifBlank { APP_NAME }, TEXT_MAX)
        val activity = JSONObject()
            // A type-2 (Listening) activity, the way BitChord shows it: Discord heads
            // the card "Listening to OpenTune", draws the song's progress as a bar
            // from the timestamps, and puts details over state under the artwork.
            .put("name", heading)
            .put("type", 2)
            .put("details", fit(card.fill(card.details, now).let { if (rate != 1f) "$it [${"%.2f".format(rate)}x]" else it }, TEXT_MAX))
            // The artist, with the stream's quality after them when it's known —
            // or, while the song stands still, that it is paused and where:
            // "Paused · 3:39 / 8:27", the place it will go on from.
            .put("state", fit(
                if (now.playing) card.fill(card.state, now) else pausedState(now, card.pausedText),
                TEXT_MAX,
            ))
            // 0 names the activity itself: the status line reads the name,
            // "OpenTune · <song>", so the compact line leads with the app
            // first, the same order the card's head shows.
            .put("status_display_type", 0)
            .put("assets", JSONObject().apply {
                // The app's mark is never a choice: it badges the cover's
                // corner on every card, and a song with no cover of its own
                // wears the mark as its cover rather than going bare.
                val logo = externalAsset(token, LOGO_URL) ?: LOGO_URL
                put("large_image", image ?: logo)
                put("small_image", logo)
                put("small_text", APP_NAME)
                if (now.playing && card.showAlbum) now.album?.takeIf { it.isNotBlank() }?.let { put("large_text", fit(it, TEXT_MAX)) }
            })
        // The timestamps are the card's clock: Discord runs the bar and the
        // counter from them. A song that is not playing — paused, or loading —
        // gets none, so its card stands still at the song instead of ticking
        // on without it or coming down.
        if (now.playing && now.durationMs > 0 && card.showProgress) {
            activity.put("timestamps", JSONObject()
                .put("start", wall - (now.positionMs / rate).toLong())
                .put("end", wall + ((now.durationMs - now.positionMs).coerceAtLeast(0) / rate).toLong()))
        }
        if (card.showButtons && com.opentune.data.isYouTubeId(now.videoId)) {
            activity.put("buttons", JSONArray().put(fit("Listen on YouTube Music", LABEL_MAX)).put(fit("Get NepTune", LABEL_MAX)))
            activity.put("metadata", JSONObject().put("button_urls", JSONArray().put(watch).put(PROJECT_URL)))
        }
        applicationId.takeIf { it.isNotEmpty() }?.let { activity.put("application_id", it) }
        return JSONObject()
            .put("activities", JSONArray().put(activity))
            .put("afk", true)
            .put("since", wall)
            .put("status", "online")
    }

    private fun api(token: String, path: String, body: String? = null): String {
        val request = Request.Builder().url(API + path)
            .header("Authorization", token)
            .apply { if (body != null) post(body.toRequestBody("application/json".toMediaType())) }
            .build()
        Http.client.newCall(request).execute().use { r ->
            if (r.code == 401) throw IllegalStateException("Discord didn't accept the sign-in. Connect again.")
            if (!r.isSuccessful) throw IllegalStateException(com.opentune.i18n.Tr.f("Discord said {0}", r.code))
            return r.body?.string().orEmpty()
        }
    }

    // ---- The gateway ------------------------------------------------------------------

    private class Gateway(private val token: String) {
        private var socket: WebSocket? = null
        private var sequence = 0
        private var sessionId: String? = null
        private var resumeUrl: String? = null
        private var ready = false
        private var closed = false
        private var backoff = MIN_RETRY_MS
        private var beats: Job? = null
        private var acked = true
        /** Replayed onto every new session: Discord drops a card with the session that set it. */
        private var presence: JSONObject? = null
        private var delivered: String? = null

        init {
            open()
        }

        @Synchronized
        fun send(p: JSONObject) {
            presence = p
            if (closed) return
            if (socket == null) open() else deliver()
        }

        @Synchronized
        fun clear() {
            presence = JSONObject().put("activities", JSONArray()).put("afk", true).put("since", 0).put("status", "online")
            deliver()
        }

        @Synchronized
        fun close() {
            closed = true
            beats?.cancel()
            socket?.close(1000, null)
            socket = null
        }

        @Synchronized
        private fun deliver() {
            val p = presence ?: return
            if (!ready) return
            val text = p.toString()
            if (text == delivered) return
            if (socket?.send(JSONObject().put("op", 3).put("d", p).toString()) == true) {
                if (delivered == null) Log.i(TAG, "First card sent on this connection")
                delivered = text
            }
        }

        @Synchronized
        private fun open() {
            if (closed) return
            _status.value = Status.Connecting
            val request = Request.Builder().url(resumeUrl ?: gatewayUrl).build()
            socket = Http.client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    backoff = MIN_RETRY_MS
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    runCatching { onPayload(webSocket, JSONObject(text)) }.onFailure { Log.w(TAG, "Discord gateway payload", it) }
                }

                // Discord hung up. Taken at once: the socket only counts as closed when this side
                // closes too, and until then the card seemed to be showing for up to a minute and a half.
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(if (code in 4000..4999) code else 1000, null)
                    lost(webSocket, code, reason)
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost(webSocket, code, reason)
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                    lost(webSocket, -1, listOfNotNull(t.javaClass.simpleName, response?.code?.let { "HTTP $it" }).joinToString(", "))
            })
        }

        @Synchronized
        private fun onPayload(ws: WebSocket, p: JSONObject) {
            if (ws !== socket) return
            if (!p.isNull("s")) sequence = p.optInt("s", sequence)
            when (p.optInt("op", -1)) {
                0 -> when (p.optString("t")) {
                    "READY" -> {
                        val d = p.getJSONObject("d")
                        sessionId = d.optString("session_id")
                        resumeUrl = d.optString("resume_gateway_url").takeIf { it.isNotBlank() }?.let { "$it/?v=10&encoding=json" }
                        sessionReady()
                    }
                    "RESUMED" -> sessionReady()
                }
                1 -> ws.send(JSONObject().put("op", 1).put("d", sequence.takeIf { it > 0 } ?: JSONObject.NULL).toString())
                11 -> acked = true
                7 -> ws.close(4000, "Reconnect asked")
                9 -> {
                    forget()
                    scope.launch { delay(500); identify(ws) }
                }
                10 -> {
                    val interval = p.getJSONObject("d").getLong("heartbeat_interval")
                    val session = sessionId
                    if (session != null && sequence > 0) {
                        ws.send(JSONObject().put("op", 6).put("d", JSONObject().put("token", token).put("session_id", session).put("seq", sequence)).toString())
                    } else identify(ws)
                    beat(ws, interval)
                }
            }
        }

        private fun identify(ws: WebSocket) {
            val d = JSONObject()
                .put("token", token)
                .put("capabilities", 65)
                .put("properties", JSONObject().put("os", "Android").put("browser", "Discord Android").put("device", Build.MODEL ?: "Android"))
                .put("presence", JSONObject().put("status", "online").put("since", 0).put("activities", JSONArray()).put("afk", true))
                .put("compress", false)
            ws.send(JSONObject().put("op", 2).put("d", d).toString())
        }

        private fun beat(ws: WebSocket, interval: Long) {
            beats?.cancel()
            acked = true
            beats = scope.launch {
                delay((interval * Math.random()).toLong())
                while (true) {
                    synchronized(this@Gateway) {
                        if (ws !== socket) return@launch
                        // A heartbeat unanswered for a whole interval: the socket is gone.
                        if (!acked) { ws.close(4000, "Heartbeat unanswered"); return@launch }
                        acked = false
                        ws.send(JSONObject().put("op", 1).put("d", sequence.takeIf { it > 0 } ?: JSONObject.NULL).toString())
                    }
                    delay(interval)
                }
            }
        }

        private fun sessionReady() {
            Log.i(TAG, "Discord took the sign-in; the card can show")
            ready = true
            delivered = null
            _status.value = Status.Ready
            _problem.value = null
            deliver()
        }

        private fun forget() {
            sessionId = null
            resumeUrl = null
            sequence = 0
        }

        @Synchronized
        private fun lost(ws: WebSocket, code: Int, why: String) {
            if (ws !== socket) return
            // Discord's own number and words for it: without them nobody can tell why a card doesn't show.
            Log.w(TAG, "Discord closed the connection: ${if (code == -1) "no answer" else code.toString()}${if (why.isBlank()) "" else " ($why)"}")
            socket = null
            ready = false
            beats?.cancel()
            if (closed) return
            if (code == 4004) {
                // The token was refused: retrying with it never helps.
                closed = true
                onRefused(token)
                return
            }
            if (code == -1) forget()
            _status.value = Status.Connecting
            val wait = backoff
            backoff = (backoff * 2).coerceAtMost(MAX_RETRY_MS)
            scope.launch { delay(wait); open() }
        }
    }

    // ---- Keeping the token ---------------------------------------------------------------

    private val sealer = KeystoreSealer(KEY_ALIAS)

    private const val TAG = "Discord"
}
