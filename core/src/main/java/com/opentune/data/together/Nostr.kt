package com.opentune.data.together

import com.opentune.data.DebugLog as Log
import com.opentune.data.Http
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/**
 * What to ask a relay for to hear [kind] on [tags] from now on. `limit: 0` leaves out anything it
 * might have kept. Not `since` this device's own clock: relays hold live events to that too, by the
 * sender's clock, so a phone half a minute fast heard nothing at all while everyone heard it.
 */
internal fun liveFilter(kind: Int, tags: Collection<String>): JsonObject = buildJsonObject {
    put("kinds", buildJsonArray { add(JsonPrimitive(kind)) })
    put("#t", buildJsonArray { tags.forEach { add(JsonPrimitive(it)) } })
    put("limit", 0)
}

/**
 * The time as the relays have it, from the Date they answer a connection with. Most turn away a live
 * event stamped over a minute in the past or a quarter of an hour ahead, so a phone whose clock is set
 * wrong was refused everywhere. The middle one of what the relays say counts, and only when it's well
 * off this device's clock. Kept against the time since boot, so setting the clock right changes nothing.
 */
internal object RelayClock {
    /** Each relay's time less this device's time since boot, in ms. */
    private val bases = HashMap<String, Long>()
    /** Closer than this, the device's own clock is right: a Date has whole seconds and takes time to arrive. */
    private const val CLOSE_MS = 10_000L

    @Synchronized fun told(url: String, dateMs: Long, sinceBoot: Long = android.os.SystemClock.elapsedRealtime()) {
        bases[url] = dateMs - sinceBoot
    }

    @Synchronized fun nowMs(own: Long = System.currentTimeMillis(), sinceBoot: Long = android.os.SystemClock.elapsedRealtime()): Long {
        if (bases.isEmpty()) return own
        val theirs = bases.values.sorted().let { it[(it.size - 1) / 2] } + sinceBoot
        return if (kotlin.math.abs(theirs - own) > CLOSE_MS) theirs else own
    }

    fun nowSeconds(): Long = nowMs() / 1000

    /** For tests. */
    @Synchronized fun reset() = bases.clear()
}

/** One Nostr event (NIP-01), as relays pass them around. */
data class NostrEvent(
    val id: String,
    val pubkey: String,
    val createdAt: Long,
    val kind: Int,
    val tags: List<List<String>>,
    val content: String,
    val sig: String,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("id", id); put("pubkey", pubkey); put("created_at", createdAt); put("kind", kind)
        put("tags", buildJsonArray { tags.forEach { t -> add(buildJsonArray { t.forEach { add(JsonPrimitive(it)) } }) } })
        put("content", content); put("sig", sig)
    }

    companion object {
        /** Builds and signs an event; [privateKey] is the sender's session key. */
        fun signed(privateKey: ByteArray, kind: Int, tags: List<List<String>>, content: String, createdAt: Long = RelayClock.nowSeconds()): NostrEvent {
            val pubkey = Schnorr.publicKey(privateKey).toHex()
            val id = MessageDigest.getInstance("SHA-256").digest(serialize(pubkey, createdAt, kind, tags, content).toByteArray())
            return NostrEvent(id.toHex(), pubkey, createdAt, kind, tags, content, Schnorr.sign(id, privateKey).toHex())
        }

        /** The exact text an event id is the hash of: `[0,pubkey,created_at,kind,tags,content]`, NIP-01 escaping. */
        internal fun serialize(pubkey: String, createdAt: Long, kind: Int, tags: List<List<String>>, content: String): String = buildString {
            append("[0,\"").append(pubkey).append("\",").append(createdAt).append(',').append(kind).append(",[")
            tags.forEachIndexed { i, t ->
                if (i > 0) append(',')
                append('[')
                t.forEachIndexed { j, v -> if (j > 0) append(','); quote(v) }
                append(']')
            }
            append("],")
            quote(content)
            append(']')
        }

        private fun StringBuilder.quote(s: String) {
            append('"')
            for (c in s) when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
            append('"')
        }

        /** An event out of a relay's `["EVENT", sub, {...}]`, or null. */
        fun parse(o: JsonObject): NostrEvent? = runCatching {
            NostrEvent(
                id = (o["id"] as JsonPrimitive).content,
                pubkey = (o["pubkey"] as JsonPrimitive).content,
                createdAt = (o["created_at"] as JsonPrimitive).longOrNull ?: return null,
                kind = (o["kind"] as JsonPrimitive).intOrNull ?: return null,
                tags = (o["tags"] as JsonArray).map { t -> (t as JsonArray).map { (it as JsonPrimitive).content } },
                content = (o["content"] as JsonPrimitive).content,
                sig = (o["sig"] as JsonPrimitive).content,
            )
        }.getOrNull()
    }
}

/**
 * How long to wait before connecting to a relay again, doubling each time. Only a connection that
 * lasted starts over: on a network that opens connections and then carries nothing, each one died
 * within seconds and was made again at once, for as long as the network stayed like that.
 */
internal class RelayPause {
    private var pause = FIRST_MS
    private var unanswered = 0

    /** The wait after a connection that was open for [openMs], or null if it never opened. */
    fun next(openMs: Long?): Long {
        if (openMs != null && openMs >= HELD_MS) pause = FIRST_MS
        unanswered = if (openMs != null) 0 else unanswered + 1
        // A relay that keeps failing to answer (down, a 503) is tried far less often.
        val most = if (unanswered >= DOWN_AFTER) DOWN_MS else MOST_MS
        return pause.coerceAtMost(most).also { pause = (pause * 2).coerceAtMost(most) }
    }

    /** Cut short by a reason to think it works now. */
    fun woken() { pause = FIRST_MS }

    private companion object {
        const val FIRST_MS = 2_000L
        const val HELD_MS = 60_000L
        const val MOST_MS = 60_000L
        const val DOWN_AFTER = 6
        const val DOWN_MS = 15 * 60_000L
    }
}

/**
 * Connections to several public Nostr relays at once, all carrying one
 * subscription. Every event is sent to every connected relay and each
 * incoming event is handed on once, so a room keeps working as long as
 * any one relay does. Dropped connections come back with growing pauses.
 */
class RelayPool(
    private val urls: List<String>,
    /** Every filter goes in the one subscription: an event matching any of them comes. */
    private val filters: List<JsonObject>,
    /**
     * What the relays that serve this device equally well are ordered by (see [RelayHealth.ranked]):
     * a Connect group's tag, so each group settles on relays of its own and no relay carries them all.
     */
    private val spread: String? = null,
    /** Seconds between checks that a connection still lives. Each wakes the phone's radio. */
    private val pingS: Long = PING_S,
) : RoomTransport {
    constructor(urls: List<String>, filter: JsonObject) : this(urls, listOf(filter))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client: OkHttpClient = Http.client.newBuilder()
        // A pong missed by the next ping drops the socket, so a connection lost
        // in a mobile handoff is noticed within two of these, well inside the
        // time a guest waits before giving up on the host.
        .pingInterval(pingS, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val json = Json { ignoreUnknownKeys = true }
    private val sockets = mutableMapOf<String, WebSocket>()
    private val open = mutableSetOf<String>()
    /** When each open relay last sent anything. */
    private val heard = mutableMapOf<String, Long>()
    /** Relays dropped on purpose by [refresh], to connect again without a pause. */
    private val hurry = mutableSetOf<String>()
    private val seen = object : LinkedHashMap<String, Unit>(256, .75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > 2000
    }
    private val jobs = mutableListOf<Job>()
    /** Relays whose subscription was closed on their side: open, but heard nothing on. */
    private val unsubscribed = mutableSetOf<String>()
    /** Each relay's last AUTH challenge (NIP-42), and the relays answered on their current connection. */
    private val challenges = mutableMapOf<String, String>()
    private val authed = mutableSetOf<String>()
    /** The events sent lately, by id: one a relay wanted a login for goes again once logged in. */
    private val recent = object : LinkedHashMap<String, String>(32, .75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 32
    }
    /** The events sent lately, by id: each relay sent to, and when, until it answers OK (under [recent]'s lock). */
    private val answering = object : LinkedHashMap<String, MutableMap<String, Long>>(32, .75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableMap<String, Long>>?) = size > 64
    }
    /**
     * The events sent lately that should come back (on a tag this pool listens on), by id: each relay
     * sent to, and when (under [recent]'s lock). One that doesn't pass it back in [ECHO_WAIT_MS] counts
     * as slow: a relay that takes events and stops passing them on must not look quick.
     */
    private val awaiting = object : LinkedHashMap<String, MutableMap<String, Long>>(32, .75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MutableMap<String, Long>>?) = size > 64
    }
    /** The tags this pool's subscription listens on: an event on one of them comes back. */
    private val heardTags: Set<String> = filters.flatMap { f -> (f["#t"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty() }.toSet()
    /** A key of this pool's own, to log in with where a relay asks. */
    private val authKey by lazy { Schnorr.newPrivateKey() }
    @Volatile private var closed = false
    /** Cuts short every relay's wait before its next try (see [wake]). */
    private val wakeups = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    private val replies = MutableSharedFlow<RelayReceipt>(extraBufferCapacity = 128)
    override val receipts: SharedFlow<RelayReceipt> = replies.asSharedFlow()
    private val _links = MutableSharedFlow<RelayLink>(extraBufferCapacity = 512)
    override val links: SharedFlow<RelayLink> = _links.asSharedFlow()
    private val _events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<NostrEvent> = _events.asSharedFlow()

    /** The open relays that have sent their EOSE since they opened. */
    private val through = mutableSetOf<String>()
    private val _catchUp = MutableStateFlow(CatchUp())
    override val catchUp: StateFlow<CatchUp> = _catchUp.asStateFlow()
    /** Called holding `open`. */
    private fun counted() { _catchUp.value = CatchUp(open.size, through.count { it in open }) }

    /** How many relays are connected right now. */
    private val _connected = MutableStateFlow(0)
    override val connected: StateFlow<Int> = _connected.asStateFlow()

    override fun start() {
        urls.forEach { url -> jobs += scope.launch { keepConnected(url) } }
    }

    private suspend fun keepConnected(url: String) {
        val pause = RelayPause()
        while (!closed) {
            // Banned, or not wanted there: no connection at all until it's worth trying again
            // (reading costs as much as sending, for nothing).
            val wait = RelayHealth.connectAfter(url) - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            if (closed) break
            var openedAt = 0L
            val done = kotlinx.coroutines.CompletableDeferred<Unit>()
            val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                private val cleanup = if (filters.isEmpty()) CleanupReplies(url) else null

                override fun onOpen(webSocket: WebSocket, response: Response) {
                    synchronized(open) { open += url; through -= url; heard[url] = System.currentTimeMillis(); _connected.value = open.size; counted() }
                    openedAt = android.os.SystemClock.elapsedRealtime()
                    response.headers.getDate("Date")?.let { RelayClock.told(url, it.time) }
                    _links.tryEmit(RelayLink.Opened(url))
                    // With no filters this is a write-only cleanup connection.
                    if (filters.isNotEmpty()) webSocket.send(subscription())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    synchronized(open) { heard[url] = System.currentTimeMillis() }
                    handle(url, text, cleanup, webSocket)
                }

                // The relay hung up: closed on this side too, or it counts as connected until a ping goes unanswered.
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    done.complete(Unit)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { done.complete(Unit) }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "$url: ${t.message}")
                    done.complete(Unit)
                }
            })
            synchronized(sockets) { sockets[url] = ws }
            done.await()
            _links.tryEmit(RelayLink.Closed(url))
            synchronized(open) { open -= url; through -= url; heard -= url; authed -= url; challenges -= url; unsubscribed -= url; _connected.value = open.size; counted() }
            if (closed) break
            if (synchronized(open) { hurry.remove(url) }) continue
            val before = pause.next(openedAt.takeIf { it > 0 }?.let { android.os.SystemClock.elapsedRealtime() - it })
            if (kotlinx.coroutines.withTimeoutOrNull(before) { wakeups.first() } != null) pause.woken()
        }
    }

    private fun handle(url: String, text: String, cleanup: CleanupReplies?, socket: WebSocket) {
        val msg = runCatching { json.parseToJsonElement(text) as? JsonArray }.getOrNull() ?: return
        when ((msg.getOrNull(0) as? JsonPrimitive)?.contentOrNull) {
            "EVENT" -> {
                if (filters.isEmpty()) return
                val event = (msg.getOrNull(2) as? JsonObject)?.let(NostrEvent::parse) ?: return
                // One of this pool's own, back: the relay passes events on (its speed is its OK's).
                if (synchronized(recent) { awaiting[event.id]?.remove(url) } != null) RelayHealth.delivered(url)
                if (event.kind in KEPT_KINDS) _links.tryEmit(RelayLink.Stored(url, event))
                val fresh = synchronized(seen) { seen.put(event.id, Unit) == null }
                if (fresh) _events.tryEmit(event)
            }
            "EOSE" -> {
                synchronized(open) { if (url in open && through.add(url)) counted() }
                _links.tryEmit(RelayLink.CaughtUp(url))
            }
            "OK" -> {
                val id = (msg.getOrNull(1) as? JsonPrimitive)?.contentOrNull.orEmpty()
                val reason = (msg.getOrNull(3) as? JsonPrimitive)?.contentOrNull.orEmpty()
                val accepted = (msg.getOrNull(2) as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: return
                if (cleanup != null) {
                    cleanup.answer(id, if (accepted) null else Refusal.of(reason),
                        synchronized(recent) { recent[id] }, socket::send)?.let { replies.tryEmit(it) }
                    return
                }
                when (accepted) {
                    true -> {
                        RelayHealth.accepted(url)
                        replies.tryEmit(RelayReceipt(url, id))
                        // How long the relay took to take it: its speed, measured on every event sent, as
                        // most no longer come back here (they go to the other devices' inboxes).
                        synchronized(recent) { answering[id]?.remove(url) }?.let { RelayHealth.passedOn(url, System.currentTimeMillis() - it) }
                    }
                    false -> {
                        val why = Refusal.of(reason)
                        refused(url, reason, resend = synchronized(recent) { recent[id] })
                        replies.tryEmit(RelayReceipt(url, id, why))
                    }
                }
            }
            "AUTH" -> (msg.getOrNull(1) as? JsonPrimitive)?.contentOrNull?.let {
                if (cleanup != null) cleanup.challenge = it else synchronized(open) { challenges[url] = it }
            }
            // The subscription itself turned away: what's said is read the same way.
            "CLOSED" -> {
                if (filters.isEmpty()) return
                val reason = (msg.getOrNull(2) as? JsonPrimitive)?.contentOrNull.orEmpty()
                synchronized(open) { unsubscribed += url }
                val handled = if (reason.isBlank()) { Log.w(TAG, "$url: $text"); false } else refused(url, reason, resend = subscription())
                // Closed for anything but a login it took, or a relay let go of: subscribed again in a
                // while, or nothing would be heard there until the next reconnect.
                if (!handled) resubscribeLater(url)
            }
            "NOTICE" -> Log.w(TAG, "$url: $text")
        }
    }

    private fun subscription() = buildJsonArray { add(JsonPrimitive("REQ")); add(JsonPrimitive(SUB)); filters.forEach { add(it) } }.toString()

    /**
     * [url] turned something away for [reason]: what it said decides what's done. A login it asks
     * for is given and [resend] (the event or subscription refused) goes again; anything else is
     * left to [RelayHealth], and a relay that won't have this device is let go of altogether.
     */
    private fun refused(url: String, reason: String, resend: String?): Boolean {
        val why = Refusal.of(reason)
        if (why == Refusal.Duplicate) return false
        if (why == Refusal.AuthRequired) {
            val challenge = synchronized(open) { challenges[url]?.takeIf { authed.add(url) } }
            val ws = synchronized(sockets) { sockets[url] }
            if (challenge != null && ws != null) {
                val auth = NostrEvent.signed(authKey, AUTH_KIND, listOf(listOf("relay", url), listOf("challenge", challenge)), "")
                ws.send(buildJsonArray { add(JsonPrimitive("AUTH")); add(auth.toJson()) }.toString())
                if (resend != null) {
                    // The subscription asked for again: heard on once more.
                    if (resend == subscription()) synchronized(open) { unsubscribed -= url }
                    ws.send(resend)
                }
                Log.i(TAG, "$url asked for a login: given, and sent again")
                return true
            }
        }
        // A login already given (or none possible) and still refused: it doesn't want this device.
        val mark = RelayHealth.refused(url, if (why == Refusal.AuthRequired) Refusal.Unwelcome else why, Refusal.retryAfter(reason)) ?: return false
        val next = if (mark.pauseMs > 0) "; tried again in ${mark.pauseMs / 1000} s" else ""
        Log.w(TAG, "$url refused (${why.name}): \"$reason\"$next")
        if (mark.disconnect) synchronized(sockets) { sockets[url] }?.close(1000, null)
        return mark.disconnect
    }

    /** Asks [url] for the group's events again in a while, on the same connection if it's still open. */
    private fun resubscribeLater(url: String) {
        val ws = synchronized(sockets) { sockets[url] } ?: return
        scope.launch {
            delay(RESUBSCRIBE_MS)
            val still = synchronized(sockets) { sockets[url] } === ws && synchronized(open) { url in open }
            if (still && !closed) {
                ws.send(subscription())
                synchronized(open) { unsubscribed -= url }
            }
        }
    }

    /** The relays heard on now, the best of them (by [RelayHealth.ranked]) first. */
    override fun hearing(): List<String> = RelayHealth.ranked(synchronized(open) { urls.filter { it in open && it !in unsubscribed } }, spread = spread)

    override fun reachable(): List<String> {
        val now = System.currentTimeMillis()
        val opened = synchronized(open) { urls.filter { it in open } }
        return RelayHealth.ranked(opened.filter { RelayHealth.mayPublish(it, now) }, now, spread)
    }

    override fun publish(event: NostrEvent, relays: Collection<String>) = sendTo(event, relays, fallback = true)

    override fun publishOnly(event: NostrEvent, relays: Collection<String>) = sendTo(event, relays, fallback = false)

    private fun sendTo(event: NostrEvent, relays: Collection<String>, fallback: Boolean): Boolean {
        val now = System.currentTimeMillis()
        val chosen = synchronized(open) { relays.filter { it in open } }.filter { RelayHealth.mayPublish(it, now) }
        val targets = chosen.mapNotNull { synchronized(sockets) { sockets[it] } }
        if (targets.isEmpty()) return fallback && publish(event)
        synchronized(seen) { seen[event.id] = Unit } // our own copy coming back isn't news
        val frame = buildJsonArray { add(JsonPrimitive("EVENT")); add(event.toJson()) }.toString()
        synchronized(recent) { recent[event.id] = frame }
        if (filters.isNotEmpty()) await(event, chosen, now)
        var sent = 0
        targets.forEach { if (it.send(frame)) sent++ }
        return if (fallback) true else sent == relays.size
    }

    /** Notes that [event], sent to [to] at [now], should come back from each, and counts the ones overdue. */
    private fun await(event: NostrEvent, to: Collection<String>, now: Long) {
        val overdue = ArrayList<String>()
        synchronized(recent) {
            val it = awaiting.values.iterator()
            while (it.hasNext()) {
                val sent = it.next()
                sent.entries.removeAll { (url, at) -> (now - at > ECHO_WAIT_MS).also { late -> if (late) overdue += url } }
                if (sent.isEmpty()) it.remove()
            }
            if (to.isNotEmpty()) answering[event.id] = to.associateWithTo(HashMap()) { now }
            val comesBack = event.tags.any { t -> t.size >= 2 && t[0] == "t" && t[1] in heardTags }
            if (comesBack && to.isNotEmpty()) awaiting[event.id] = to.associateWithTo(HashMap()) { now }
        }
        overdue.forEach { RelayHealth.missed(it, now) }
    }

    /** Sends [event] to every connected relay that takes it; false if none is connected. */
    override fun publish(event: NostrEvent): Boolean {
        synchronized(seen) { seen[event.id] = Unit } // our own copy coming back isn't news
        val frame = buildJsonArray { add(JsonPrimitive("EVENT")); add(event.toJson()) }.toString()
        val now = System.currentTimeMillis()
        synchronized(recent) { recent[event.id] = frame }
        val chosen = synchronized(open) { open.toList() }.filter { RelayHealth.mayPublish(it, now) }
        val targets = chosen.mapNotNull { synchronized(sockets) { sockets[it] } }
        if (filters.isNotEmpty()) await(event, chosen, now)
        targets.forEach { it.send(frame) }
        return targets.isNotEmpty()
    }

    /** The device is back in use (its screen on): relays dropped meanwhile are tried again now. */
    override fun wake() {
        wakeups.tryEmit(Unit)
    }

    /**
     * Drops the relays that have sent nothing for [quietMs] and connects to
     * them again at once. A connection can die without a word (a phone moving
     * between cell towers); it would otherwise stay open until its ping fails.
     */
    override fun refresh(quietMs: Long) {
        val now = System.currentTimeMillis()
        val stale = synchronized(open) { open.filter { now - (heard[it] ?: 0L) > quietMs } }
        if (stale.isEmpty()) return
        Log.i(TAG, "reconnecting ${stale.size} quiet relays")
        synchronized(open) { hurry += stale }
        stale.forEach { url -> synchronized(sockets) { sockets[url] }?.cancel() }
    }

    override fun close() {
        closed = true
        synchronized(sockets) { sockets.values.forEach { it.close(1000, null) }; sockets.clear() }
        scope.cancel()
        _connected.value = 0
        _catchUp.value = CatchUp()
    }

    companion object {
        private const val TAG = "RelayPool"
        private const val PING_S = 8L
        private const val SUB = "room"
        internal const val AUTH_KIND = 22242
        /** Kinds a relay keeps the newest of, by author and "d" tag. */
        private val KEPT_KINDS = 30000..39999
        /** Failed connections in a row after which a relay counts as down, and its pause then. */
        /** How long after a relay closes the subscription it is asked again. */
        private const val RESUBSCRIBE_MS = 30_000L
        /** How long a relay has to pass one of this device's events back before it counts as missed. */
        private const val ECHO_WAIT_MS = 8_000L
    }
}

/** One cleanup socket, one outstanding replacement. Never subscribe or change shared relay health. */
internal class CleanupReplies(private val url: String) {
    var challenge: String? = null
    private var loginId: String? = null
    private var pending: Pair<String, String>? = null
    private var loggedIn = false

    fun answer(id: String, refusal: Refusal?, frame: String?, send: (String) -> Boolean): RelayReceipt? {
        if (id == loginId) {
            val (original, retry) = pending ?: return null
            pending = null
            loggedIn = refusal == null
            if (loggedIn && send(retry)) return null
            return RelayReceipt(url, original, if (loggedIn) Refusal.Other else Refusal.AuthRequired)
        }
        if (refusal != Refusal.AuthRequired || loggedIn) return RelayReceipt(url, id, refusal)
        // A missing challenge or unsent frame is transient. Only a rejected login (or a
        // rejection after it) merits the long cooldown.
        val token = challenge
        if (token == null || frame == null || loginId != null) return RelayReceipt(url, id, Refusal.Other)
        val auth = NostrEvent.signed(Schnorr.newPrivateKey(), RelayPool.AUTH_KIND,
            listOf(listOf("relay", url), listOf("challenge", token)), "")
        loginId = auth.id
        pending = id to frame
        val request = buildJsonArray { add(JsonPrimitive("AUTH")); add(auth.toJson()) }.toString()
        if (send(request)) return null
        pending = null
        return RelayReceipt(url, id, Refusal.Other)
    }
}

/**
 * Why a relay turned an event or a subscription away, read from what it said: NIP-01's
 * machine-readable prefixes ("rate-limited:", "blocked:", "auth-required:"...), and the ways
 * relays say the same without them ("banned: too many rate-limit violations", "pubkey is not in
 * our web of trust").
 */
enum class Refusal {
    /** Already there: another copy got in first. Not a refusal at all. */
    Duplicate,
    /** Too much, too fast: send less often for a while. */
    RateLimited,
    /** This device (its address or key) is banned there for a while. */
    Banned,
    /** Wants a login (NIP-42) first. */
    AuthRequired,
    /** Won't take this device's events at all: a web of trust, a paid relay, proof of work, a kind it doesn't keep. */
    Unwelcome,
    /** Something about one event (too big, too old): the next ones are sent as usual. */
    Invalid,
    /** Anything else: a short pause. */
    Other;

    companion object {
        fun of(reason: String): Refusal {
            val r = reason.lowercase()
            val prefix = r.substringBefore(':', "").trim()
            fun has(vararg words: String) = words.any { it in r }
            return when {
                // "mute:": nobody was listening for an ephemeral event, as is usual for Connect's: no fault.
                prefix == "duplicate" || prefix == "mute" -> Duplicate
                prefix == "auth-required" -> AuthRequired
                prefix == "blocked" || prefix == "banned" || has("banned", "blocked", "blacklist") -> Banned
                prefix == "rate-limited" || has("rate-limit", "rate limit", "ratelimit", "too many", "too fast", "slow down") -> RateLimited
                prefix == "pow" || prefix == "restricted" ||
                    has("web of trust", "wot", "not allowed", "whitelist", "allowlist", "paid", "payment", "policy", "proof of work", "not accepted", "unauthorized") -> Unwelcome
                has("auth") -> AuthRequired
                prefix == "invalid" || has("too large", "too big", "too old", "in the future", "expired") -> Invalid
                else -> Other
            }
        }

        /** The wait a relay asked for ("try again in 30 seconds", "retry after 5 min"), in ms; null when it named none. */
        fun retryAfter(reason: String): Long? {
            val m = Regex("""(?:again in|after|wait)\s+(\d+)\s*(ms|s|sec|second|m|min|minute|h|hour)?""", RegexOption.IGNORE_CASE).find(reason) ?: return null
            val n = m.groupValues[1].toLongOrNull() ?: return null
            val unit = m.groupValues[2].lowercase()
            return when {
                unit == "ms" -> n
                unit.startsWith("m") -> n * 60_000
                unit.startsWith("h") -> n * 3_600_000
                else -> n * 1_000
            }.coerceIn(1_000, RelayHealth.MAX_MS)
        }
    }
}

/**
 * What the relays have said about this device, kept for as long as the app runs and shared by
 * every pool (Connect, Listen Together, pairing): one that banned it isn't reached again by the
 * next pool to start. A relay that refuses again after its pause waits twice as long; one that
 * takes an event is forgiven.
 */
object RelayHealth {
    class Mark(val until: Long, val pauseMs: Long, val disconnect: Boolean, val why: Refusal)

    private val marks = HashMap<String, Mark>()
    /** When each relay last turned something away: one that did lately is picked after the others. */
    private val lastRefused = HashMap<String, Long>()
    /** How long each relay takes to pass an event on, as measured here (smoothed), in ms, and when last measured. */
    private val delay = HashMap<String, Double>()
    private val measuredAt = HashMap<String, Long>()
    /**
     * When each relay last kept one of this device's events from coming back: it takes events (its OK
     * may be quick) and doesn't pass them on. Kept apart from its speed, and until one comes back.
     */
    private val missedAt = HashMap<String, Long>()
    /** A measurement this old says nothing any more: the relay counts as not yet measured. */
    private const val STALE_MS = 10 * 60_000L
    const val MAX_MS = 6 * 3_600_000L
    private const val TROUBLE_MS = 3_600_000L
    /** Up to this, a relay counts as quick: differences below it (where in the world a device is) change nothing. */
    private const val QUICK_MS = 1_500.0
    /** Up to this, slow; beyond it, very slow. */
    private const val SLOW_MS = 5_000.0

    /** [url] passed one of this device's events back after [ms]. */
    @Synchronized fun passedOn(url: String, ms: Long, now: Long = System.currentTimeMillis()) {
        val m = ms.coerceIn(0, 60_000).toDouble()
        // An old measurement weighs less the older it is: a relay that changed is seen for what it is now.
        val before = delay[url]?.takeIf { now - (measuredAt[url] ?: 0) < STALE_MS }
        delay[url] = before?.let { it * 0.7 + m * 0.3 } ?: m
        measuredAt[url] = now
    }

    /**
     * [url] didn't pass one of this device's events back in time: it's put after the relays that do,
     * whatever its OKs say, until an event comes back from it ([delivered]) or the mark grows stale.
     */
    @Synchronized fun missed(url: String, now: Long = System.currentTimeMillis()) { missedAt[url] = now }

    /** One of this device's events came back from [url]: it passes them on. */
    @Synchronized fun delivered(url: String) { missedAt.remove(url) }

    /**
     * [urls] best first, as met here: those that refused something in the last hour last, then
     * those that kept an event from coming back ([missed]), then those slow to take an event
     * (their OK over [QUICK_MS], and over [SLOW_MS] after those), and among
     * the rest the order they came in (the least likely to be out of reach first). Speed only
     * counts in those broad steps: a relay a little quicker from here isn't better for it.
     *
     * With [spread], the rest come in an order of that text's own instead ([spot]): the same on every
     * device that has the same text, another for the next one. Everyone picking from the top of one
     * list put nearly all of the traffic on the first two relays.
     */
    @Synchronized fun ranked(urls: List<String>, now: Long = System.currentTimeMillis(), spread: String? = null): List<String> =
        urls.withIndex().sortedWith(compareBy(
            { (_, u) -> lastRefused[u]?.let { now - it < TROUBLE_MS } == true },
            { (_, u) -> missedAt[u]?.let { now - it < STALE_MS } == true },
            { (_, u) -> delay[u]?.takeIf { now - (measuredAt[u] ?: 0) < STALE_MS }?.let { if (it <= QUICK_MS) 0 else if (it <= SLOW_MS) 1 else 2 } ?: 0 },
            { (_, u) -> if (spread == null) 0L else spot(spread, u) },
            { it.index },
        )).map { it.value }

    /** Where [url] comes for [spread], the lowest first; the web player works out the same number. */
    internal fun spot(spread: String, url: String): Long {
        var h = 0x811c9dc5.toInt()
        for (c in "$url|$spread") h = (h xor c.code) * 0x01000193
        h = (h xor (h ushr 16)) * 0x85ebca6b.toInt()
        h = (h xor (h ushr 13)) * 0xc2b2ae35.toInt()
        return (h xor (h ushr 16)).toLong() and 0xffffffffL
    }

    /** Whether an event may go to [url] now. */
    @Synchronized fun mayPublish(url: String, now: Long = System.currentTimeMillis()): Boolean = marks[url]?.let { now >= it.until } ?: true

    /** When [url] may be connected to again; 0 when it may now. */
    @Synchronized fun connectAfter(url: String): Long = marks[url]?.takeIf { it.disconnect }?.until ?: 0

    @Synchronized fun accepted(url: String) { marks.remove(url) }

    /** Notes [why] from [url]; the new mark, or null when it's still within the last one (a refusal of events already on their way). */
    @Synchronized fun refused(url: String, why: Refusal, askedMs: Long? = null, now: Long = System.currentTimeMillis()): Mark? {
        if (why == Refusal.Duplicate) return null
        if (why != Refusal.Invalid) lastRefused[url] = now
        val before = marks[url]
        if (before != null && now < before.until) return null
        val again = before?.takeIf { it.why == why }?.pauseMs
        val (pause, disconnect) = when (why) {
            Refusal.Invalid -> return Mark(0, 0, false, why)
            Refusal.RateLimited -> (askedMs ?: again?.times(2) ?: 30_000L).coerceAtMost(10 * 60_000L) to false
            Refusal.Banned -> (askedMs ?: again?.times(2) ?: 30 * 60_000L).coerceAtMost(MAX_MS) to true
            Refusal.Unwelcome, Refusal.AuthRequired -> (again?.times(4) ?: 3_600_000L).coerceAtMost(MAX_MS) to true
            else -> (askedMs ?: again?.times(2) ?: 60_000L).coerceAtMost(10 * 60_000L) to false
        }
        return Mark(now + pause, pause, disconnect, why).also { marks[url] = it }
    }

    /** For tests. */
    @Synchronized fun reset() { marks.clear(); lastRefused.clear(); delay.clear(); measuredAt.clear(); missedAt.clear() }
}
