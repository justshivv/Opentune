package com.opentune.data.connect

import com.opentune.data.account.PairingCrypto
import com.opentune.data.account.ShareCrypto
import com.opentune.data.together.AdmitKem
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RelayPool
import com.opentune.data.together.RoomTransport
import com.opentune.data.together.Schnorr
import com.opentune.data.together.Together
import com.opentune.data.together.toHex
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.text.Charsets.UTF_8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * A way into a person's Connect group that doesn't carry the group's secret: a link sent
 * to another device, or what the YouTube account keeps for the devices signed in to it.
 *
 * The invite is 32 random bytes (or, for the account, bytes the group's secret derives
 * one way). A new device holding it knocks at the invite's door on the relays with one-use
 * keys of its own, P-256 and ML-KEM-768; a device of the group answers with the group's
 * secret sealed under both. So someone who only ever saw the invite (a chat that kept the
 * link, or the account's playlist) and recorded the relays still can't read the secret,
 * even with ECDH broken: they'd also need ML-KEM's. Taking the invite to knock themselves
 * is what it can still do, which a link allows once and the group's devices tell about.
 */
class ConnectInvite(internal val token: ByteArray) {
    init { require(token.size == SIZE) }

    val encoded: String get() = PairingCrypto.encode(token)

    /** What the relays file the door's knocks and answers under. */
    val tag: String by lazy { ConnectGroup.hkdf(token, "opentune/connect/invite/tag", 16).toHex() }

    /** The key knocks and answers are sealed in, so the relays don't see who knocks. */
    internal fun doorKey(): ByteArray = ConnectGroup.hkdf(token, "opentune/connect/invite/door", 32)

    val appLink: String get() = "$APP_LINK$encoded"
    val webLink: String get() = "${ConnectGroup.WEB_PLAYER}#/settings/devices?invite=$encoded"

    override fun equals(other: Any?) = other is ConnectInvite && MessageDigest.isEqual(token, other.token)
    override fun hashCode() = token.contentHashCode()

    companion object {
        const val SIZE = 32
        const val APP_LINK = "opentune://connect/invite#"
        private val ENCODED = Regex("[A-Za-z0-9_-]{43}")
        private val WEB_INVITE = Regex("[?&#]invite=([A-Za-z0-9_-]{43})")
        private val random = SecureRandom()

        fun generate() = ConnectInvite(ByteArray(SIZE).also(random::nextBytes))

        /** The invite the YouTube account keeps for [group]: the same on each of its devices, and the secret isn't in it. */
        fun forAccount(group: ConnectGroup) = ConnectInvite(ConnectGroup.hkdf(group.secret, "opentune/connect/account-invite", SIZE))

        /** An invite from its link (the app's or the web player's), or null. */
        fun parse(text: String?): ConnectInvite? {
            val value = text?.trim() ?: return null
            val raw = when {
                value.startsWith(APP_LINK) -> value.removePrefix(APP_LINK)
                value.startsWith(ConnectGroup.WEB_PLAYER) -> WEB_INVITE.find(value)?.groupValues?.get(1).orEmpty()
                else -> return null
            }
            if (!raw.matches(ENCODED)) return null
            return runCatching { ConnectInvite(PairingCrypto.decode(raw)) }.getOrNull()
        }
    }
}

/** A device knocking: its name and the one-use keys the answer is sealed for. */
class Knock internal constructor(val id: String, val name: String, internal val ecdh: ByteArray, internal val kem: ByteArray)

/** What a knock got: the group, and the name of the device that let this one in. */
class Joined(val group: ConnectGroup, val by: String)

/**
 * The knocking and the answering at a [ConnectInvite]'s door. The web player does the same (invite.ts).
 *
 * Knock, sealed in the door's key: `{id, name, e: P-256 key, m: ML-KEM-768 key}`.
 * Answer, sealed in it too: `{to: id, name, e: P-256 key, c: ML-KEM ciphertext, s: secret}`,
 * where `s` is the group's secret sealed in HKDF-SHA256(salt: the knock's P-256 key then
 * the answer's, input: ECDH's x, then ML-KEM's secret, then the invite, info [INFO]).
 */
object ConnectDoor {
    private const val KNOCK = "connect/knock"
    private const val ANSWER = "connect/answer"
    private const val GROUP = "connect/group"
    internal const val INFO = "OpenTune connect invite v1"

    /** How long a device knocks before giving up: the others may be asleep. */
    const val KNOCK_MS = 90_000L
    private const val RESEND_MS = 3_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    internal fun transportFor(tags: List<String>): RoomTransport = RelayPool(Together.RELAYS, filter(tags))

    internal fun filter(tags: List<String>) = buildJsonObject {
        put("kinds", JsonArray(listOf(JsonPrimitive(ConnectSession.KIND))))
        put("#t", JsonArray(tags.map(::JsonPrimitive)))
        put("since", System.currentTimeMillis() / 1000 - 10)
    }

    private fun event(invite: ConnectInvite, signer: ByteArray, content: String) =
        NostrEvent.signed(signer, ConnectSession.KIND, listOf(listOf("t", invite.tag)), content)

    internal fun tagOf(event: NostrEvent): String? = event.tags.firstOrNull { it.size >= 2 && it[0] == "t" }?.get(1)

    /** The key the group's secret is sealed in, from one side's ECDH key and both public keys. */
    internal fun groupKey(mine: PrivateKey, theirs: ByteArray, knocker: ByteArray, answerer: ByteArray, kemSecret: ByteArray, invite: ConnectInvite): ByteArray {
        val agreed = KeyAgreement.getInstance("ECDH").run { init(mine); doPhase(ShareCrypto.publicKey(theirs), true); generateSecret() }
        val input = agreed + kemSecret + invite.token
        try {
            val prk = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(knocker + answerer, "HmacSHA256")); doFinal(input) }
            return Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(prk, "HmacSHA256")); doFinal(INFO.toByteArray(UTF_8) + 1) }
                .also { prk.fill(0) }
        } finally { agreed.fill(0); input.fill(0) }
    }

    private fun seal(invite: ConnectInvite, field: String, text: String, purpose: String): String {
        val key = invite.doorKey()
        try {
            return buildJsonObject { put(field, PairingCrypto.encode(ShareCrypto.seal(key, text.toByteArray(UTF_8), purpose))) }.toString()
        } finally { key.fill(0) }
    }

    private fun open(invite: ConnectInvite, content: String, field: String, purpose: String): JsonObject? = runCatching {
        val sealed = (json.parseToJsonElement(content) as JsonObject)[field]?.jsonPrimitive?.contentOrNull ?: return null
        val key = invite.doorKey()
        try {
            json.parseToJsonElement(String(ShareCrypto.open(key, PairingCrypto.decode(sealed), purpose), UTF_8)) as JsonObject
        } finally { key.fill(0) }
    }.getOrNull()

    private fun JsonObject.text(name: String) = this[name]?.jsonPrimitive?.contentOrNull

    /** The knock in an event's [content] at [invite]'s door, or null for anything else (an answer, someone else's door). */
    internal fun readKnock(invite: ConnectInvite, content: String): Knock? {
        val o = open(invite, content, "k", KNOCK) ?: return null
        val id = o.text("id")?.takeIf { it.length in 16..64 } ?: return null
        val ecdh = o.text("e")?.let { runCatching { PairingCrypto.decode(it) }.getOrNull() }?.takeIf { it.size == 65 && it[0] == 4.toByte() } ?: return null
        val kem = o.text("m")?.let { runCatching { PairingCrypto.decode(it) }.getOrNull() }?.takeIf { it.size == AdmitKem.PUBLIC_SIZE } ?: return null
        return Knock(id, o.text("name").orEmpty().take(60), ecdh, kem)
    }

    /** The answer letting [knock] into [group], as an event at [invite]'s door; null when its keys aren't usable. */
    internal fun answer(invite: ConnectInvite, knock: Knock, group: ConnectGroup, myName: String, signer: ByteArray): NostrEvent? {
        val (ciphertext, kemSecret) = AdmitKem.encapsulate(knock.kem) ?: return null
        val pair = ShareCrypto.keyPair()
        val mine = ShareCrypto.raw(pair.public as ECPublicKey)
        val key = runCatching { groupKey(pair.private, knock.ecdh, knock.ecdh, mine, kemSecret, invite) }.getOrNull()
        kemSecret.fill(0)
        key ?: return null
        val sealed = try { ShareCrypto.seal(key, group.secret, GROUP) } finally { key.fill(0) }
        val text = buildJsonObject {
            put("to", knock.id)
            put("name", myName)
            put("e", PairingCrypto.encode(mine))
            put("c", PairingCrypto.encode(ciphertext))
            put("s", PairingCrypto.encode(sealed))
        }.toString()
        return event(invite, signer, seal(invite, "a", text, ANSWER))
    }

    /** A knock made: what's sent, and the one-use keys only this device holds. */
    internal class Knocking(val id: String, val ecdh: java.security.KeyPair, val ecdhPublic: ByteArray, val kem: AdmitKem, val content: String)

    internal fun knocking(invite: ConnectInvite, myName: String): Knocking {
        val id = PairingCrypto.encode(ByteArray(16).also(random::nextBytes))
        val ecdh = ShareCrypto.keyPair()
        val pub = ShareCrypto.raw(ecdh.public as ECPublicKey)
        val kem = AdmitKem.generate()
        val text = buildJsonObject {
            put("id", id)
            put("name", myName)
            put("e", PairingCrypto.encode(pub))
            put("m", PairingCrypto.encode(kem.public))
        }.toString()
        return Knocking(id, ecdh, pub, kem, seal(invite, "k", text, KNOCK))
    }

    /** The group in an answer's [content] to [knock], or null for anything else. */
    internal fun readAnswer(invite: ConnectInvite, knock: Knocking, content: String): Joined? {
        val o = open(invite, content, "a", ANSWER) ?: return null
        if (o.text("to") != knock.id) return null
        return runCatching {
            val theirs = PairingCrypto.decode(o.text("e")!!)
            val kemSecret = knock.kem.open(PairingCrypto.decode(o.text("c")!!)) ?: return null
            val key = try { groupKey(knock.ecdh.private, theirs, knock.ecdhPublic, theirs, kemSecret, invite) } finally { kemSecret.fill(0) }
            val secret = try { ShareCrypto.open(key, PairingCrypto.decode(o.text("s")!!), GROUP) } finally { key.fill(0) }
            Joined(ConnectGroup(secret), o.text("name").orEmpty().take(60))
        }.getOrNull()
    }

    /**
     * A new device's side: knocks at [invite]'s door until a device of the group answers,
     * for up to [waitMs]. The group and who let this one in, or null when nobody did.
     */
    suspend fun knock(invite: ConnectInvite, myName: String): Joined? = knock(invite, myName, transportFor(listOf(invite.tag)), KNOCK_MS)

    internal suspend fun knock(invite: ConnectInvite, myName: String, transport: RoomTransport, waitMs: Long): Joined? {
        // Off the main thread: on a watch the first elliptic-curve key takes seconds.
        val (knock, signer) = withContext(Dispatchers.Default) { knocking(invite, myName) to Schnorr.newPrivateKey() }
        transport.start()
        try {
            return coroutineScope {
                val got = CompletableDeferred<Joined>()
                val listen = launch(Dispatchers.Default) {
                    transport.events.collect { e -> if (!got.isCompleted) readAnswer(invite, knock, e.content)?.let { got.complete(it) } }
                }
                val resend = launch { while (true) { transport.publish(event(invite, signer, knock.content)); delay(RESEND_MS) } }
                val joined = withTimeoutOrNull(waitMs) { got.await() }
                listen.cancel(); resend.cancel()
                joined
            }
        } finally {
            transport.close()
        }
    }
}

/**
 * Answers knocks at the doors of [invites], on [transport]: a pool of its own, or Connect's.
 * [admit] decides each new knock (it says who's coming in); a knock said again gets the same
 * answer, so a device that missed it still gets in without being let in twice.
 */
internal class ConnectDoors(
    private val transport: RoomTransport,
    private val invites: () -> List<ConnectInvite>,
    private val group: () -> ConnectGroup?,
    private val myName: () -> String,
    private val admit: (ConnectInvite, Knock) -> Boolean,
) {
    private val answered = object : LinkedHashMap<String, NostrEvent>(16, .75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, NostrEvent>?) = size > 32
    }
    private val signer by lazy { Schnorr.newPrivateKey() }

    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.Default) {
        transport.events.collect { e -> runCatching { handle(e) } }
    }

    private fun handle(e: NostrEvent) {
        val tag = ConnectDoor.tagOf(e) ?: return
        val invite = invites().firstOrNull { it.tag == tag } ?: return
        val knock = ConnectDoor.readKnock(invite, e.content) ?: return
        synchronized(answered) { answered[knock.id] }?.let { transport.publish(it); return }
        val g = group() ?: return
        if (!admit(invite, knock)) return
        val answer = ConnectDoor.answer(invite, knock, g, myName(), signer) ?: return
        synchronized(answered) { answered[knock.id] = answer }
        transport.publish(answer)
    }
}

/**
 * The invite links a device made, each letting one device in within [INVITE_MS], and the
 * door they're answered at: relay connections of their own, open only while one is pending.
 * [saved] and [save] keep them over a restart (the text of [text]); [joined] is told who came in.
 */
class InviteLinks(
    private val group: () -> ConnectGroup?,
    private val myName: () -> String,
    private val enabled: () -> Boolean,
    private val joined: (Knock) -> Unit,
    saved: String? = null,
    private val save: (String) -> Unit = {},
) {
    /** Where the door listens: relays, or for tests an in-memory one. */
    internal var transportFor: (List<String>) -> RoomTransport = ConnectDoor::transportFor

    private class Pending(val invite: ConnectInvite, val expires: Long, var usedBy: String? = null, var usedAt: Long = 0)

    private val pending = mutableListOf<Pending>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var door: RoomTransport? = null
    private var listening: Job? = null
    private var timer: Job? = null

    init {
        saved.orEmpty().split(',').filter { it.isNotBlank() }.forEach { line ->
            val parts = line.split(':')
            val invite = ConnectInvite.parse(ConnectInvite.APP_LINK + parts[0]) ?: return@forEach
            pending += Pending(invite, parts.getOrNull(1)?.toLongOrNull() ?: 0, parts.getOrNull(2)?.ifBlank { null }, parts.getOrNull(3)?.toLongOrNull() ?: 0)
        }
        prune()
    }

    /** A new link's invite; the door opens for it. */
    fun create(): ConnectInvite {
        val invite = ConnectInvite.generate()
        synchronized(pending) {
            prune()
            pending += Pending(invite, System.currentTimeMillis() + INVITE_MS)
            while (pending.size > MAX) pending.removeAt(0)
        }
        persist()
        reopen()
        return invite
    }

    val text: String get() = synchronized(pending) { pending.joinToString(",") { "${it.invite.encoded}:${it.expires}:${it.usedBy.orEmpty()}:${it.usedAt}" } }

    private fun persist() = save(text)

    private fun prune() = synchronized(pending) {
        val now = System.currentTimeMillis()
        pending.removeAll { it.expires <= now || (it.usedBy != null && now - it.usedAt > USED_MS) }
    }

    /** Opens the door for the invites pending (after a change of group, or of [enabled]), or closes it when there are none. */
    @Synchronized fun reopen() {
        listening?.cancel(); timer?.cancel(); door?.close()
        listening = null; timer = null; door = null
        prune()
        val open = synchronized(pending) { pending.map { it.invite } }
        if (open.isEmpty() || !enabled() || group() == null) return
        val transport = transportFor(open.map { it.tag })
        door = transport
        transport.start()
        listening = ConnectDoors(transport, { synchronized(pending) { pending.map { it.invite } } }, group, myName, ::admit).start(scope)
        // Closed again once the soonest of them runs out.
        val next = synchronized(pending) { pending.minOfOrNull { if (it.usedBy != null) it.usedAt + USED_MS else it.expires } } ?: return
        timer = scope.launch { delay((next - System.currentTimeMillis()).coerceAtLeast(0) + 1_000); reopen() }
    }

    /** The first device to knock is let in, and nobody after it; the same knock said again is answered again. */
    private fun admit(invite: ConnectInvite, knock: Knock): Boolean {
        val now = System.currentTimeMillis()
        val ok = synchronized(pending) {
            val p = pending.firstOrNull { it.invite == invite && it.expires > now } ?: return@synchronized false
            if (p.usedBy != null && p.usedBy != knock.id) return@synchronized false
            val first = p.usedBy == null
            if (first) { p.usedBy = knock.id; p.usedAt = now }
            true
        }
        if (ok) { persist(); joined(knock) }
        return ok
    }

    companion object {
        /** How long a link lets a device in, and how long its door stays open after for a device that missed the answer. */
        const val INVITE_MS = 60 * 60_000L
        const val USED_MS = 5 * 60_000L
        private const val MAX = 5
    }
}
