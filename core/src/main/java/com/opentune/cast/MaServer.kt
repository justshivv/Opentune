package com.opentune.cast

import android.content.Context
import android.content.SharedPreferences
import com.opentune.data.DebugLog as Log
import com.opentune.data.KeystoreSealer
import com.opentune.data.SecretSealer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import org.json.JSONArray

/**
 * The Music Assistant server to cast through: the address set in Settings and its access
 * token. The token is sealed with a key from the phone's keystore ([KeystoreSealer]), is sent
 * nowhere but the server it was saved with ([tokenFor]), and never shows in the log. Another
 * address needs its token typed again. The server's own id is kept with it ([serverIdFor]), so
 * whatever holds the same address on another network isn't sent the token either. Servers
 * found on the Wi-Fi are only offered there: anything on it can announce itself as one.
 */
object MaServer {
    private const val TAG = "Cast"
    /** The keystore key the token is sealed with. */
    const val KEY_ALIAS = "opentune.music-assistant.token"

    /** A server found on the Wi-Fi, from its `_mass._tcp` announcement; [address] as it would be typed. */
    data class Found(val address: String, val serverId: String?, val version: String?)

    /** What "Test connection" learned. */
    class Report internal constructor(
        val version: String,
        val players: Int,
        val youTubeMusic: Boolean,
        val serverId: String,
        internal val server: String,
    )

    /** Why an address and token weren't saved, or can't be tested. */
    enum class Problem(val message: String) {
        NOT_AN_ADDRESS("That address can't be read"),
        NEEDS_TOKEN("Enter the access token for this server"),
        NEEDS_WSS("A server outside your home network needs a wss:// or https:// address"),
    }

    /**
     * The token, the address of the server it's for (as [MaClient.wsUrl] writes it) and that
     * server's own id; held together, so one is never used with another's. [serverId] is null
     * until a successful Settings test is saved.
     */
    private class Key(val server: String, val token: String, val serverId: String?)

    @Volatile private var prefs: SharedPreferences? = null
    @Volatile private var sealer: SecretSealer? = null
    @Volatile private var key: Key? = null

    private val _address = MutableStateFlow<String?>(null)
    /** The address set in Settings, if one is. */
    val address: StateFlow<String?> = _address.asStateFlow()

    private val _found = MutableStateFlow<List<Found>>(emptyList())
    /** The servers found, to pick from in Settings. Nothing is sent to one until it's set. */
    val found: StateFlow<List<Found>> = _found.asStateFlow()

    private val _hasToken = MutableStateFlow(false)
    val hasToken: StateFlow<Boolean> = _hasToken.asStateFlow()

    fun init(context: Context, sealer: SecretSealer = KeystoreSealer(KEY_ALIAS)) {
        this.sealer = sealer
        key = null
        _hasToken.value = false
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs = p
        _address.value = p.getString("address", null)?.takeIf { MaClient.wsUrlOrNull(it) != null }
        val sealed = p.getString("token", null) ?: return
        // A token is only ever kept with its server: without one it's no use, and goes.
        val server = _address.value?.let(MaClient::wsUrlOrNull)
        val token = server?.let {
            runCatching { sealer.open(sealed) }.onFailure { Log.w(TAG, "couldn't read the saved Music Assistant token") }.getOrNull()
        }
        if (server == null || token == null) {
            p.edit().remove("token").apply()
            return
        }
        key = Key(server, token, p.getString("server_id", null)?.ifBlank { null })
        _hasToken.value = true
    }

    /** The token for the server at [url]: only the one set has it. Every connection gets it from here. */
    internal fun tokenFor(url: String): String? = key?.takeIf { it.server == MaClient.wsUrlOrNull(url) }?.token

    /** Only a successful Settings test can establish a server identity. */
    internal fun serverIdFor(url: String): String? = key?.takeIf { it.server == MaClient.wsUrlOrNull(url) }?.serverId

    /** Whether the saved token goes with [address]: only if it's the server the token was saved with. */
    fun keepsToken(address: String): Boolean = tokenFor(address) != null

    /** Whether [target] can be cast to as things are set: a Music Assistant player only if it's on the server set. */
    fun allows(target: CastTarget): Boolean = target.ma?.let { tokenFor(it.server) != null } ?: true

    /** A search starts: what was found before may have been on another Wi-Fi. */
    internal fun forgetFound() {
        _found.value = emptyList()
    }

    internal fun announce(server: Found) {
        _found.update { list -> list.filterNot { it.address == server.address } + server }
    }

    /**
     * Keeps [address] and [newToken], or the saved token when [newToken] is empty and [address]
     * is still its server. Null once saved; otherwise why not, with nothing changed: an address
     * that can't be one, one off the home network without wss, or another server with no token
     * typed for it. A token is never kept without the server it was typed for.
     *
     * Pass the completed test from this dialog only while its inputs are unchanged.
     */
    @Synchronized fun save(address: String, newToken: String?, report: Report? = null): Problem? {
        val server = MaClient.wsUrlOrNull(address) ?: return Problem.NOT_AN_ADDRESS
        if (!MaClient.secureEnough(server)) return Problem.NEEDS_WSS
        val typed = newToken?.trim()?.ifBlank { null }
        val t = typed ?: key?.takeIf { it.server == server }?.token ?: return Problem.NEEDS_TOKEN
        val sealed = if (typed != null) sealer?.let { s -> runCatching { s.seal(typed) }.onFailure { Log.w(TAG, "couldn't seal the Music Assistant token") }.getOrNull() } else null
        val id = report?.takeIf { it.server == server }?.serverId ?: key?.takeIf { it.server == server }?.serverId
        key = Key(server, t, id)
        _address.value = address.trim()
        _hasToken.value = true
        prefs?.edit()?.apply {
            putString("address", address.trim())
            // A new token that couldn't be sealed lasts until the app closes; the old one isn't
            // left behind under the new address.
            if (typed != null) { if (sealed != null) putString("token", sealed) else remove("token") }
            if (id != null) putString("server_id", id) else remove("server_id")
        }?.apply()
        MaClient.forgetAll()
        Cast.dropOtherServers()
        return null
    }

    @Synchronized fun forget() {
        key = null
        _hasToken.value = false
        _address.value = null
        prefs?.edit()?.remove("token")?.remove("address")?.remove("server_id")?.apply()
        sealer?.forget()
        // A cast through the server ends with it, rather than going on with commands that can't reach it.
        if (Cast.session.value?.target?.kind == CastTarget.Kind.MUSIC_ASSISTANT) Cast.disconnect()
        MaClient.forgetAll()
        Cast.dropOtherServers()
    }

    /**
     * Connects to [address], as typed, with [testToken] and reports what's there. With no token
     * typed, the saved one is used only if [address] is its server, and it's still that server
     * ([serverIdFor]); another isn't sent it. The id of the server that answered is kept for [save].
     */
    suspend fun test(address: String, testToken: String?): Result<Report> = withContext(Dispatchers.IO) {
        fun failure(p: Problem) = Result.failure<Report>(MaException(0, com.opentune.i18n.Tr.t(p.message)))
        val url = MaClient.wsUrlOrNull(address) ?: return@withContext failure(Problem.NOT_AN_ADDRESS)
        if (!MaClient.secureEnough(url)) return@withContext failure(Problem.NEEDS_WSS)
        val typed = testToken?.trim()?.ifBlank { null }
        val saved = key?.takeIf { typed == null && it.server == url }
        val token = typed ?: saved?.token ?: return@withContext failure(Problem.NEEDS_TOKEN)
        // A token typed for the test goes to whatever answers there, as asked; the saved one only to its server.
        val client = MaClient(url, { token }, serverId = { saved?.serverId })
        client.retain()
        try {
            runCatching {
                val info = client.connect()
                if (info.serverId.isBlank()) throw MaException(0, "Music Assistant returned no server ID")
                val players = client.call("players/all") as? JSONArray
                    ?: throw MaException(0, "Music Assistant returned an invalid player list")
                Report(info.version, MaPlayers.castable(players).size, client.hasYouTubeMusic(), info.serverId, url)
            }
        } finally {
            client.closeNow()
        }
    }

    private const val PREFS = "music_assistant"
}

/** A Music Assistant player, as the cast sheet lists it. */
data class MaPlayerRef(val server: String, val serverId: String?, val playerId: String, val queueId: String, val provider: String?)

internal object MaPlayers {
    /** The players worth casting to in a `players/all` reply: on, shown, and able to take a queue. */
    fun castable(all: JSONArray): List<org.json.JSONObject> = (0 until all.length()).mapNotNull { all.optJSONObject(it) }.filter { p ->
        p.optBoolean("available", true) && p.optBoolean("enabled", true) && !p.optBoolean("hide_in_ui", false) &&
            // A player inside a sync group is played through the group; protocol players sit under a real one.
            p.optString("synced_to").let { it.isBlank() || it == "null" } && p.optString("type") != "protocol"
    }

    fun target(p: org.json.JSONObject, server: String, serverId: String?): CastTarget {
        val id = p.getString("player_id")
        val name = p.optString("display_name").ifBlank { p.optString("name") }.ifBlank { id }
        val model = p.optJSONObject("device_info")?.optString("model")?.takeIf { it.isNotBlank() && it != "null" }
        val group = p.optString("type") == "group" || (p.optJSONArray("group_members")?.length() ?: 0) > 1
        // Every player has a queue of its own, by the same id; that's the one OpenTune fills.
        val queue = id
        return CastTarget(
            id = "ma:${serverId ?: server}:$id",
            name = name,
            kind = CastTarget.Kind.MUSIC_ASSISTANT,
            host = runCatching { java.net.URI(server).host }.getOrNull().orEmpty(),
            model = if (group) com.opentune.i18n.Tr.f("Group of {0}", p.optJSONArray("group_members")?.length() ?: 0) else model,
            ma = MaPlayerRef(server, serverId, id, queue, p.optString("provider").ifBlank { null }),
        )
    }

    /** A name as compared between lists: the same speaker found twice is written alike. */
    fun sameName(a: String, b: String): Boolean {
        fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
        return norm(a).isNotEmpty() && norm(a) == norm(b)
    }
}
