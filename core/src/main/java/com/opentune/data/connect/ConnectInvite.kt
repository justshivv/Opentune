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
 * keys of its own, P-256 and ML-KEM-768. A device of the group offers its own keys back,
 * and both show a six-digit code made from the two sides' keys; once the person says the
 * codes match and lets the device in there, the group's secret goes to it sealed under both.
 * So someone who only ever saw the invite (a chat that kept the link, or the account's
 * playlist) and recorded the relays can't read the secret, even with ECDH broken, and can't
 * get in themselves without the person letting them.
 *
 * A device only takes a secret that matches the invite it knocked with: a link carries a
 * short commitment to the group's secret ([commit]), and the account's invite is the one the
 * secret derives ([accountEpoch]). Someone else holding the invite can't answer with a group
 * of their own.
 */
class ConnectInvite(
    internal val token: ByteArray,
    /** A link's commitment to the group's secret (see [commitFor]); null for the account's invite. */
    internal val commit: ByteArray? = null,
    /** Which of the account's invites this is (see [forAccount]); null for a link. */
    val accountEpoch: Int? = null,
) {
    init { require(token.size == SIZE && (commit == null || commit.size == COMMIT_SIZE)) }

    /** The invite as a link carries it: its bytes, and the commitment after a dot. */
    val encoded: String get() = PairingCrypto.encode(token) + (commit?.let { "." + PairingCrypto.encode(it) } ?: "")

    /** The invite's bytes alone, as the account keeps them. */
    val bare: String get() = PairingCrypto.encode(token)

    /** What the relays file the door's knocks and answers under. */
    val tag: String by lazy { ConnectGroup.hkdf(token, "opentune/connect/invite/tag", 16).toHex() }

    /** The key knocks and answers are sealed in, so the relays don't see who knocks. */
    internal fun doorKey(): ByteArray = ConnectGroup.hkdf(token, "opentune/connect/invite/door", 32)

    val appLink: String get() = "$APP_LINK$encoded"
    val webLink: String get() = "${ConnectGroup.WEB_PLAYER}#/settings/devices?invite=$encoded"

    /** Whether [group] is the one this invite leads to: anything else answering is someone else's. */
    fun leadsTo(group: ConnectGroup): Boolean = when {
        commit != null -> MessageDigest.isEqual(commitFor(group, this), commit)
        accountEpoch != null -> forAccount(group, accountEpoch) == this
        else -> false
    }

    override fun equals(other: Any?) = other is ConnectInvite && MessageDigest.isEqual(token, other.token)
    override fun hashCode() = token.contentHashCode()

    companion object {
        const val SIZE = 32
        const val COMMIT_SIZE = 16
        const val APP_LINK = "opentune://connect/invite#"
        private val ENCODED = Regex("([A-Za-z0-9_-]{43})\\.([A-Za-z0-9_-]{22})")
        private val WEB_INVITE = Regex("[?&#]invite=([A-Za-z0-9_-]{43}\\.[A-Za-z0-9_-]{22})")
        private val random = SecureRandom()

        /** A new link's invite into [group]. */
        fun generate(group: ConnectGroup): ConnectInvite {
            val bare = ConnectInvite(ByteArray(SIZE).also(random::nextBytes))
            return ConnectInvite(bare.token, commitFor(group, bare))
        }

        /** The commitment a link into [group] carries: 16 bytes the group's secret derives for the invite. */
        internal fun commitFor(group: ConnectGroup, invite: ConnectInvite): ByteArray =
            ConnectGroup.hkdf(group.secret, "opentune/connect/invite-commit/${invite.tag}", COMMIT_SIZE)

        /**
         * The invite the YouTube account keeps for [group]: the same on each of its devices, and
         * the secret isn't in it. A new [epoch] (the account's invite changed) makes another.
         */
        fun forAccount(group: ConnectGroup, epoch: Int = 0): ConnectInvite {
            val info = if (epoch == 0) "opentune/connect/account-invite" else "opentune/connect/account-invite/$epoch"
            return ConnectInvite(ConnectGroup.hkdf(group.secret, info, SIZE), accountEpoch = epoch)
        }

        /** The account's invite as its playlist keeps it, or null. */
        fun ofAccount(bare: String, epoch: Int): ConnectInvite? =
            runCatching { ConnectInvite(PairingCrypto.decode(bare), accountEpoch = epoch) }.getOrNull()

        /** An invite from its link (the app's or the web player's), or null. */
        fun parse(text: String?): ConnectInvite? {
            val value = text?.trim() ?: return null
            val raw = when {
                value.startsWith(APP_LINK) -> value.removePrefix(APP_LINK)
                value.startsWith(ConnectGroup.WEB_PLAYER) -> WEB_INVITE.find(value)?.groupValues?.get(1).orEmpty()
                else -> return null
            }
            val m = ENCODED.matchEntire(raw) ?: return null
            return runCatching { ConnectInvite(PairingCrypto.decode(m.groupValues[1]), PairingCrypto.decode(m.groupValues[2])) }.getOrNull()
        }
    }
}

/** A device knocking: its name and the one-use keys the answer is sealed for. */
class Knock internal constructor(val id: String, val name: String, internal val ecdh: ByteArray, internal val kem: ByteArray)

/** What a knock got: the group, and the name of the device that let this one in. */
class Joined(val group: ConnectGroup, val by: String)

/** A device of the group offering to let this one in: its name, and the code both screens show. */
data class KnockOffer(val by: String, val code: String)

/**
 * A device knocking at a door of this one, waiting for the person: its name and the code both
 * screens show. [decide] lets it in, or not; asked again it does nothing.
 */
class KnockRequest internal constructor(val id: String, val name: String, val code: String, private val decided: (Boolean) -> Unit) {
    fun decide(letIn: Boolean) = decided(letIn)
}

/**
 * The knocking and the answering at a [ConnectInvite]'s door. The web player does the same (invite.ts).
 *
 * Knock, sealed in the door's key: `{id, name, e: P-256 key, m: ML-KEM-768 key}`.
 * Offer, sealed in it too: `{to: id, name, e: P-256 key, c: ML-KEM ciphertext}`: both sides show
 * [code] of the two, and the person lets the device in where the offer came from.
 * Answer, then: the offer's fields and `s`, the group's secret sealed in HKDF-SHA256(salt: the
 * knock's P-256 key then the answer's, input: ECDH's x, then ML-KEM's secret, then the invite,
 * info: [INFO], SHA-256 of the knock's ML-KEM key, SHA-256 of the ciphertext, the knock's id).
 */
object ConnectDoor {
    private const val KNOCK = "connect/knock"
    private const val OFFER = "connect/offer"
    private const val ANSWER = "connect/answer"
    private const val GROUP = "connect/group"
    internal const val INFO = "OpenTune connect invite v2"
    private const val CODE = "OpenTune connect code v2"

    /** How long a device knocks before giving up: the others may be asleep, or the person slow to let it in. */
    const val KNOCK_MS = 180_000L
    private const val RESEND_MS = 3_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    internal fun transportFor(tags: List<String>): RoomTransport = RelayPool(Together.RELAYS, filter(tags))

    internal fun filter(tags: List<String>) = buildJsonObject {
        put("kinds", JsonArray(listOf(JsonPrimitive(ConnectSession.KIND))))
        put("#t", JsonArray(tags.map(::JsonPrimitive)))
        put("since", System.currentTimeMillis() / 1000 - 10)
    }

    internal fun event(invite: ConnectInvite, signer: ByteArray, content: String) =
        NostrEvent.signed(signer, ConnectSession.KIND, listOf(listOf("t", invite.tag)), content)

    internal fun tagOf(event: NostrEvent): String? = event.tags.firstOrNull { it.size >= 2 && it[0] == "t" }?.get(1)

    private fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

    /** The six digits both screens show, from both sides' keys: someone else knocking or offering makes others. */
    fun code(knockEcdh: ByteArray, knockKem: ByteArray, answerEcdh: ByteArray, ciphertext: ByteArray, id: String): String {
        val d = sha256(CODE.toByteArray(UTF_8), knockEcdh, sha256(knockKem), answerEcdh, sha256(ciphertext), id.toByteArray(UTF_8))
        val n = ((d[0].toLong() and 0xff) shl 24) or ((d[1].toLong() and 0xff) shl 16) or ((d[2].toLong() and 0xff) shl 8) or (d[3].toLong() and 0xff)
        return (n % 1_000_000).toString().padStart(6, '0')
    }

    /** The key the group's secret is sealed in, from one side's ECDH key and both sides' public keys. */
    internal fun groupKey(
        mine: PrivateKey, theirs: ByteArray, knocker: ByteArray, answerer: ByteArray,
        kemSecret: ByteArray, knockKem: ByteArray, ciphertext: ByteArray, id: String, invite: ConnectInvite,
    ): ByteArray {
        val agreed = KeyAgreement.getInstance("ECDH").run { init(mine); doPhase(ShareCrypto.publicKey(theirs), true); generateSecret() }
        val input = agreed + kemSecret + invite.token
        val info = INFO.toByteArray(UTF_8) + sha256(knockKem) + sha256(ciphertext) + id.toByteArray(UTF_8)
        try {
            val prk = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(knocker + answerer, "HmacSHA256")); doFinal(input) }
            return Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(prk, "HmacSHA256")); doFinal(info + 1) }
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
    private fun JsonObject.bytes(name: String) = text(name)?.let { runCatching { PairingCrypto.decode(it) }.getOrNull() }

    /** The knock in an event's [content] at [invite]'s door, or null for anything else (an answer, someone else's door). */
    internal fun readKnock(invite: ConnectInvite, content: String): Knock? {
        val o = open(invite, content, "k", KNOCK) ?: return null
        val id = o.text("id")?.takeIf { it.length in 16..64 } ?: return null
        val ecdh = o.bytes("e")?.takeIf { it.size == 65 && it[0] == 4.toByte() } ?: return null
        val kem = o.bytes("m")?.takeIf { it.size == AdmitKem.PUBLIC_SIZE } ?: return null
        return Knock(id, o.text("name").orEmpty().take(60), ecdh, kem)
    }

    /**
     * A device of the group's offer to [knock]: its keys, the code they make, and the two events
     * (the offer now, the answer once the person lets it in). Null when the knock's keys aren't usable.
     */
    internal class Offer(val knock: Knock, val code: String, val offer: NostrEvent, private val answering: () -> NostrEvent?) {
        private var made: NostrEvent? = null
        /** The answer, made once (the secret sealed then, the keys dropped). */
        @Synchronized fun answer(): NostrEvent? = made ?: answering()?.also { made = it }
    }

    internal fun offer(invite: ConnectInvite, knock: Knock, group: ConnectGroup, myName: String, signer: ByteArray): Offer? {
        val (ciphertext, kemSecret) = AdmitKem.encapsulate(knock.kem) ?: return null
        val pair = ShareCrypto.keyPair()
        val mine = ShareCrypto.raw(pair.public as ECPublicKey)
        val fields = buildJsonObject {
            put("to", knock.id)
            put("name", myName)
            put("e", PairingCrypto.encode(mine))
            put("c", PairingCrypto.encode(ciphertext))
        }
        val code = code(knock.ecdh, knock.kem, mine, ciphertext, knock.id)
        return Offer(knock, code, event(invite, signer, seal(invite, "o", fields.toString(), OFFER))) {
            val key = runCatching { groupKey(pair.private, knock.ecdh, knock.ecdh, mine, kemSecret, knock.kem, ciphertext, knock.id, invite) }.getOrNull()
            kemSecret.fill(0)
            key?.let {
                val sealed = try { ShareCrypto.seal(it, group.secret, GROUP) } finally { it.fill(0) }
                val text = JsonObject(fields + ("s" to JsonPrimitive(PairingCrypto.encode(sealed)))).toString()
                event(invite, signer, seal(invite, "a", text, ANSWER))
            }
        }
    }

    /** A knock made: what's sent, the one-use keys only this device holds, and the codes it has shown. */
    internal class Knocking(val id: String, val ecdh: java.security.KeyPair, val ecdhPublic: ByteArray, val kem: AdmitKem, val content: String) {
        val shown: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
    }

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

    /** An offer to [knock] in an event's [content]: who, and the code; null for anything else. */
    internal fun readOffer(invite: ConnectInvite, knock: Knocking, content: String): KnockOffer? {
        val o = open(invite, content, "o", OFFER) ?: return null
        if (o.text("to") != knock.id) return null
        val e = o.bytes("e")?.takeIf { it.size == 65 && it[0] == 4.toByte() } ?: return null
        val c = o.bytes("c")?.takeIf { it.size == AdmitKem.CIPHERTEXT_SIZE } ?: return null
        val code = code(knock.ecdhPublic, knock.kem.public, e, c, knock.id)
        knock.shown += code
        return KnockOffer(o.text("name").orEmpty().take(60), code)
    }

    /**
     * The group in an answer's [content] to [knock], or null for anything else: an answer whose
     * code this device didn't show, or whose group isn't the one [invite] leads to.
     */
    internal fun readAnswer(invite: ConnectInvite, knock: Knocking, content: String): Joined? {
        val o = open(invite, content, "a", ANSWER) ?: return null
        if (o.text("to") != knock.id) return null
        return runCatching {
            val theirs = o.bytes("e")!!
            val c = o.bytes("c")!!
            // Only from the device whose code the person was shown.
            if (code(knock.ecdhPublic, knock.kem.public, theirs, c, knock.id) !in knock.shown) return null
            val kemSecret = knock.kem.open(c) ?: return null
            val key = try {
                groupKey(knock.ecdh.private, theirs, knock.ecdhPublic, theirs, kemSecret, knock.kem.public, c, knock.id, invite)
            } finally { kemSecret.fill(0) }
            val secret = try { ShareCrypto.open(key, o.bytes("s")!!, GROUP) } finally { key.fill(0) }
            val group = ConnectGroup(secret)
            // Someone else holding the invite can answer too, with a group of their own: not taken.
            if (!invite.leadsTo(group)) return null
            Joined(group, o.text("name").orEmpty().take(60))
        }.getOrNull()
    }

    /**
     * A new device's side: knocks at [invite]'s door until a device of the group lets it in,
     * for up to [KNOCK_MS]. Each offer is told to [offered] (its code for the screen). The group
     * and who let this one in, or null when nobody did.
     */
    suspend fun knock(invite: ConnectInvite, myName: String, offered: (KnockOffer) -> Unit = {}): Joined? =
        knock(invite, myName, transportFor(listOf(invite.tag)), KNOCK_MS, offered)

    internal suspend fun knock(invite: ConnectInvite, myName: String, transport: RoomTransport, waitMs: Long, offered: (KnockOffer) -> Unit = {}): Joined? {
        // Off the main thread: on a watch the first elliptic-curve key takes seconds.
        val (knock, signer) = withContext(Dispatchers.Default) { knocking(invite, myName) to Schnorr.newPrivateKey() }
        transport.start()
        try {
            return coroutineScope {
                val got = CompletableDeferred<Joined>()
                val told = mutableSetOf<String>()
                val listen = launch(Dispatchers.Default) {
                    transport.events.collect { e ->
                        if (got.isCompleted) return@collect
                        readOffer(invite, knock, e.content)?.let { if (told.add(it.code)) offered(it) }
                            ?: readAnswer(invite, knock, e.content)?.let { got.complete(it) }
                    }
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
 * A new knock gets an offer, and [ask] puts it to the person ([KnockRequest]); let in, [allow]
 * checks it once more (a link lets one device in) and it gets the group's secret. A knock said
 * again gets the same offer or answer, so a device that missed one still gets it.
 *
 * Knocks are limited: one new one a door every [NEW_EVERY_MS], [MAX_WAITING] waiting for the
 * person at once, [MAX_AN_HOUR] a door an hour. The rest are let be, unanswered.
 */
internal class ConnectDoors(
    private val transport: RoomTransport,
    private val invites: () -> List<ConnectInvite>,
    private val group: () -> ConnectGroup?,
    private val myName: () -> String,
    private val ask: (ConnectInvite, KnockRequest) -> Unit,
    private val allow: (ConnectInvite, Knock) -> Boolean = { _, _ -> true },
    private val letIn: (ConnectInvite, Knock) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private class Waiting(val invite: ConnectInvite, val offer: ConnectDoor.Offer, val at: Long, var answered: Boolean = false)

    private val waiting = LinkedHashMap<String, Waiting>()
    private val refused = mutableSetOf<String>()
    private val newAt = HashMap<String, ArrayDeque<Long>>()
    private val signer by lazy { Schnorr.newPrivateKey() }

    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.Default) {
        transport.events.collect { e -> runCatching { handle(e) } }
    }

    private fun handle(e: NostrEvent) {
        val tag = ConnectDoor.tagOf(e) ?: return
        val invite = invites().firstOrNull { it.tag == tag } ?: return
        val knock = ConnectDoor.readKnock(invite, e.content) ?: return
        val now = clock()
        val again = synchronized(this) {
            prune(now)
            if (knock.id in refused) return
            waiting[knock.id]
        }
        if (again != null) {
            (if (again.answered) again.offer.answer() else again.offer.offer)?.let(transport::publish)
            return
        }
        if (!admitNew(invite, now)) return
        val g = group() ?: return
        if (!allow(invite, knock)) return
        val offer = ConnectDoor.offer(invite, knock, g, myName(), signer) ?: return
        synchronized(this) { waiting[knock.id] = Waiting(invite, offer, now) }
        transport.publish(offer.offer)
        ask(invite, KnockRequest(knock.id, knock.name, offer.code) { yes -> decide(knock.id, yes) })
    }

    /** Whether a new knock at [invite]'s door is heard now, by the limits; counted if it is. */
    @Synchronized private fun admitNew(invite: ConnectInvite, now: Long): Boolean {
        if (waiting.values.count { !it.answered } >= MAX_WAITING) return false
        val times = newAt.getOrPut(invite.tag) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() > HOUR_MS) times.removeFirst()
        if (times.size >= MAX_AN_HOUR || (times.isNotEmpty() && now - times.last() < NEW_EVERY_MS)) return false
        times.addLast(now)
        return true
    }

    @Synchronized private fun prune(now: Long) {
        waiting.values.removeAll { now - it.at > KEPT_MS }
        if (refused.size > 64) refused.clear()
    }

    private fun decide(id: String, yes: Boolean) {
        val w = synchronized(this) {
            val w = waiting[id] ?: return
            if (w.answered) return
            if (!yes) { waiting.remove(id); refused += id; return }
            w
        }
        if (!allow(w.invite, w.offer.knock)) { synchronized(this) { waiting.remove(id); refused += id }; return }
        val answer = w.offer.answer() ?: return
        synchronized(this) { w.answered = true }
        letIn(w.invite, w.offer.knock)
        transport.publish(answer)
    }

    companion object {
        const val NEW_EVERY_MS = 5_000L
        const val MAX_WAITING = 3
        const val MAX_AN_HOUR = 20
        private const val HOUR_MS = 3_600_000L
        /** How long an offer waits for the person, and an answer is said again, before it's dropped. */
        const val KEPT_MS = 5 * 60_000L
    }
}

/**
 * The invite links a device made, each letting one device in within [INVITE_MS], and the
 * door they're answered at: relay connections of their own, open only while one is pending.
 * [saved] and [save] keep them over a restart (the text of [text]); [ask] puts each knock to
 * the person, and [joined] is told who came in.
 */
class InviteLinks(
    private val group: () -> ConnectGroup?,
    private val myName: () -> String,
    private val enabled: () -> Boolean,
    private val joined: (Knock) -> Unit,
    saved: String? = null,
    private val save: (String) -> Unit = {},
    private val ask: (KnockRequest) -> Unit = {},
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

    /** A new link's invite (into the group there is now); the door opens for it. */
    fun create(): ConnectInvite {
        val invite = ConnectInvite.generate(group() ?: error("No group to invite into"))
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
        listening = ConnectDoors(
            transport, { synchronized(pending) { pending.map { it.invite } } }, group, myName,
            ask = { _, request -> ask(request) }, allow = ::allow, letIn = ::letIn,
        ).start(scope)
        // Closed again once the soonest of them runs out.
        val next = synchronized(pending) { pending.minOfOrNull { if (it.usedBy != null) it.usedAt + USED_MS else it.expires } } ?: return
        timer = scope.launch { delay((next - System.currentTimeMillis()).coerceAtLeast(0) + 1_000); reopen() }
    }

    /** Whether [knock] may still come in by [invite]: the link hasn't run out, nor let another device in. */
    private fun allow(invite: ConnectInvite, knock: Knock): Boolean {
        val now = System.currentTimeMillis()
        return synchronized(pending) {
            val p = pending.firstOrNull { it.invite == invite && it.expires > now } ?: return@synchronized false
            p.usedBy == null || p.usedBy == knock.id
        }
    }

    /** The person let [knock] in: the link is used, and lets nobody else in. */
    private fun letIn(invite: ConnectInvite, knock: Knock) {
        val first = synchronized(pending) {
            val p = pending.firstOrNull { it.invite == invite } ?: return
            (p.usedBy == null).also { if (it) { p.usedBy = knock.id; p.usedAt = System.currentTimeMillis() } }
        }
        if (first) { persist(); joined(knock) }
    }

    companion object {
        /** How long a link lets a device in, and how long its door stays open after for a device that missed the answer. */
        const val INVITE_MS = 60 * 60_000L
        const val USED_MS = 5 * 60_000L
        private const val MAX = 5
    }
}
