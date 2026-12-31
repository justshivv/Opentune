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
class Knock internal constructor(val id: String, val name: String, internal val ecdh: ByteArray, internal val kem: ByteArray) {
    /** The knock as a whole: its id and both its keys, so another knock under the same id is another one. */
    internal val key: String get() = id + "|" + PairingCrypto.encode(ecdh) + "|" + PairingCrypto.encode(MessageDigest.getInstance("SHA-256").digest(kem))
}

/**
 * What a knock got: the group, the name of the device that let this one in, and the groups it knows
 * were left because their secret got out (tags): nothing is said under those on the way in.
 */
class Joined(val group: ConnectGroup, val by: String, val left: List<String> = emptyList())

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
 * Every message is sealed in the door's key, and each side takes the rest of the exchange only from
 * the Nostr key that began its part of it.
 *
 * Knock: `{id, name, e: P-256 key, m: ML-KEM-768 key}`.
 * Offer: `{to: id, name, e: P-256 key, c: ML-KEM ciphertext, h}`, `h` a commitment ([commitment]) to
 * those and a nonce of the offering device's, kept back.
 * Nonce: `{id, e: the offer's P-256 key, n}`, the knocking device's own nonce for that offer, fresh.
 * Reveal: `{to: id, e, n}`, the offer's nonce: the knocking device checks it against `h`.
 * Both sides then show [code], of both sides' keys and both nonces, and the person lets the device in
 * where the offer came from. As in Bluetooth's numeric comparison, the offering side commits before it
 * knows the other's nonce, and the other picks its nonce before it sees the offer's: nobody in the
 * middle can choose keys to make the two codes match, beyond a chance in a million.
 * Answer, then: the offer's fields, `l` (the tags of groups the answering device knows were left
 * because their secret got out; none from an older one) and `s`, the group's secret sealed in HKDF-SHA256(salt: the
 * knock's P-256 key then the answer's, input: ECDH's x, then ML-KEM's secret, then the invite,
 * info: [INFO], SHA-256 of the knock's ML-KEM key, SHA-256 of the ciphertext, the knock's id).
 * Outdated: `{to: id}`, from a device whose group a link no longer leads to (the secret changed since
 * it was made): the knocking device says so if nobody lets it in.
 */
object ConnectDoor {
    private const val KNOCK = "connect/knock"
    private const val OFFER = "connect/offer"
    private const val ANSWER = "connect/answer"
    private const val GROUP = "connect/group"
    private const val NONCE = "connect/nonce"
    private const val REVEAL = "connect/reveal"
    private const val OUTDATED = "connect/outdated"
    internal const val INFO = "OpenTune connect invite v2"
    private const val CODE = "OpenTune connect code v3"
    private const val COMMIT = "OpenTune connect commit v3"
    internal const val NONCE_SIZE = 16

    /** How long a device knocks before giving up: the others may be asleep, or the person slow to let it in. */
    const val KNOCK_MS = 180_000L
    private const val RESEND_MS = 3_000L

    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()

    internal fun transportFor(tags: List<String>): RoomTransport = RelayPool(Together.CONNECT_RELAYS, filter(tags))

    internal fun filter(tags: List<String>) = buildJsonObject {
        put("kinds", JsonArray(listOf(JsonPrimitive(ConnectSession.KIND))))
        put("#t", JsonArray(tags.map(::JsonPrimitive)))
        put("since", System.currentTimeMillis() / 1000 - 10)
    }

    internal fun event(invite: ConnectInvite, signer: ByteArray, content: String) =
        NostrEvent.signed(signer, ConnectSession.KIND, listOf(listOf("t", invite.tag)), content)

    internal fun tagOf(event: NostrEvent): String? = event.tags.firstOrNull { it.size >= 2 && it[0] == "t" }?.get(1)

    private fun sha256(vararg parts: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { parts.forEach(::update); digest() }

    /**
     * The six digits both screens show, from both sides' keys and both nonces: someone else knocking
     * or offering makes others, and nobody can pick keys to make a code they want ([commitment]).
     */
    fun code(knockEcdh: ByteArray, knockKem: ByteArray, answerEcdh: ByteArray, ciphertext: ByteArray, id: String, knockNonce: ByteArray, offerNonce: ByteArray): String {
        val d = sha256(CODE.toByteArray(UTF_8), knockEcdh, sha256(knockKem), answerEcdh, sha256(ciphertext), id.toByteArray(UTF_8), knockNonce, offerNonce)
        val n = ((d[0].toLong() and 0xff) shl 24) or ((d[1].toLong() and 0xff) shl 16) or ((d[2].toLong() and 0xff) shl 8) or (d[3].toLong() and 0xff)
        return (n % 1_000_000).toString().padStart(6, '0')
    }

    /** What an offer commits to before it hears the knocking device's nonce: its keys and its own nonce. */
    internal fun commitment(answerEcdh: ByteArray, ciphertext: ByteArray, nonce: ByteArray): ByteArray =
        sha256(COMMIT.toByteArray(UTF_8), answerEcdh, sha256(ciphertext), nonce)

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
     * A device of the group's offer to [knock]: the offer event now, the reveal and the code once the
     * knocking device's nonce comes ([reveal]), and the answer once the person lets it in.
     * Null from [offer] when the knock's keys aren't usable.
     */
    internal class Offer(
        val knock: Knock, val offer: NostrEvent, val ecdh: ByteArray,
        private val revealing: (ByteArray) -> Pair<String, NostrEvent>, private val answering: () -> NostrEvent?,
    ) {
        /** What [reveal] gave: the code, the reveal event, and whether this was the first time. */
        class Revealed(val code: String, val event: NostrEvent, val first: Boolean)

        private var heard: ByteArray? = null
        private var revealed: Pair<String, NostrEvent>? = null
        private var made: NostrEvent? = null

        /** The code once revealed; null before. */
        val code: String? @Synchronized get() = revealed?.first

        /**
         * The reveal for the knocking device's [nonce]. The first nonce heard is the one: the same again
         * gets the same reveal, another gets nothing (the code is made once).
         */
        @Synchronized fun reveal(nonce: ByteArray): Revealed? {
            heard?.let { before ->
                val r = revealed ?: return null
                return if (MessageDigest.isEqual(before, nonce)) Revealed(r.first, r.second, false) else null
            }
            heard = nonce.copyOf()
            return revealing(nonce).also { revealed = it }.let { Revealed(it.first, it.second, true) }
        }

        /** The answer, made once (the secret sealed then, the keys dropped); none before the code was shown. */
        @Synchronized fun answer(): NostrEvent? {
            if (revealed == null) return null
            return made ?: answering()?.also { made = it }
        }
    }

    internal fun offer(invite: ConnectInvite, knock: Knock, group: ConnectGroup, myName: String, signer: ByteArray, left: List<String> = emptyList()): Offer? {
        val (ciphertext, kemSecret) = AdmitKem.encapsulate(knock.kem) ?: return null
        val pair = ShareCrypto.keyPair()
        val mine = ShareCrypto.raw(pair.public as ECPublicKey)
        val nonce = ByteArray(NONCE_SIZE).also(random::nextBytes)
        val fields = buildJsonObject {
            put("to", knock.id)
            put("name", myName)
            put("e", PairingCrypto.encode(mine))
            put("c", PairingCrypto.encode(ciphertext))
        }
        val offered = JsonObject(fields + ("h" to JsonPrimitive(PairingCrypto.encode(commitment(mine, ciphertext, nonce)))))
        return Offer(
            knock, event(invite, signer, seal(invite, "o", offered.toString(), OFFER)), mine,
            revealing = { theirs ->
                val shown = code(knock.ecdh, knock.kem, mine, ciphertext, knock.id, theirs, nonce)
                val text = buildJsonObject {
                    put("to", knock.id)
                    put("e", PairingCrypto.encode(mine))
                    put("n", PairingCrypto.encode(nonce))
                }.toString()
                shown to event(invite, signer, seal(invite, "r", text, REVEAL))
            },
        ) {
            val key = runCatching { groupKey(pair.private, knock.ecdh, knock.ecdh, mine, kemSecret, knock.kem, ciphertext, knock.id, invite) }.getOrNull()
            kemSecret.fill(0)
            key?.let {
                val sealed = try { ShareCrypto.seal(it, group.secret, GROUP) } finally { it.fill(0) }
                val tags = JsonArray(left.filter { it.matches(ConnectSession.GROUP_TAG) && it != group.tag }.takeLast(ConnectSession.MAX_LEFT).map(::JsonPrimitive))
                val text = JsonObject(fields + ("l" to tags) + ("s" to JsonPrimitive(PairingCrypto.encode(sealed)))).toString()
                event(invite, signer, seal(invite, "a", text, ANSWER))
            }
        }
    }

    /** A knocking device's nonce for one offer: the knock, the offer it's for (its P-256 key), the nonce. */
    internal class Nonce(val id: String, val of: ByteArray, val n: ByteArray)

    /** The nonce in an event's [content] at [invite]'s door, or null for anything else. */
    internal fun readNonce(invite: ConnectInvite, content: String): Nonce? {
        val o = open(invite, content, "n", NONCE) ?: return null
        val id = o.text("id")?.takeIf { it.length in 16..64 } ?: return null
        val of = o.bytes("e")?.takeIf { it.size == 65 && it[0] == 4.toByte() } ?: return null
        val n = o.bytes("n")?.takeIf { it.size == NONCE_SIZE } ?: return null
        return Nonce(id, of, n)
    }

    /** Tells the device behind [knock] that [invite] leads to a group this device is no longer in. */
    internal fun outdated(invite: ConnectInvite, knock: Knock, signer: ByteArray): NostrEvent =
        event(invite, signer, seal(invite, "x", buildJsonObject { put("to", knock.id) }.toString(), OUTDATED))

    /** A knock made: what's sent, the one-use keys only this device holds, and the offers it heard. */
    internal class Knocking(
        val id: String, val ecdh: java.security.KeyPair, val ecdhPublic: ByteArray, val kem: AdmitKem, val content: String,
        /** A fresh nonce for each offer (fixed ones in tests). */
        private val nonces: () -> ByteArray = { ByteArray(NONCE_SIZE).also(random::nextBytes) },
    ) {
        /** An offer heard: who, its keys and commitment, the Nostr key it came from, this device's nonce for it, and its code once revealed. */
        class Offered(val by: String, val e: ByteArray, val c: ByteArray, val h: ByteArray, val from: String, val n: ByteArray) {
            @Volatile var code: String? = null
        }
        /** By the offer's P-256 key: the first offer under a key is the one. */
        val offers = java.util.concurrent.ConcurrentHashMap<String, Offered>()
        val shown: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())
        /** Whether a device said the invite leads to a group it's no longer in. */
        @Volatile var outdated = false
        internal fun newNonce() = nonces()
    }

    /** A knock; [id] given only in tests (someone knocking under another device's id). */
    /**
     * How many offers one knock answers (a group's devices that are on, each with one). Anyone with the
     * invite can offer too, and each offer answered is one more code they could choose to reveal.
     */
    const val MAX_OFFERS = 3

    internal fun knocking(invite: ConnectInvite, myName: String, id: String = PairingCrypto.encode(ByteArray(16).also(random::nextBytes))): Knocking {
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

    /**
     * An offer to [knock] in [event]: the nonce event to send back for it, signed by [signer] (the same
     * nonce again for an offer heard before); null for anything else.
     */
    internal fun readOffer(invite: ConnectInvite, knock: Knocking, event: NostrEvent, signer: ByteArray): NostrEvent? {
        val o = open(invite, event.content, "o", OFFER) ?: return null
        if (o.text("to") != knock.id) return null
        val e = o.bytes("e")?.takeIf { it.size == 65 && it[0] == 4.toByte() } ?: return null
        val c = o.bytes("c")?.takeIf { it.size == AdmitKem.CIPHERTEXT_SIZE } ?: return null
        val h = o.bytes("h")?.takeIf { it.size == 32 } ?: return null
        val key = PairingCrypto.encode(e)
        // A few offers at most: each one answered is a code someone could pick to show, out of all they sent.
        val offered = synchronized(knock.offers) {
            knock.offers[key] ?: if (knock.offers.size >= MAX_OFFERS) return null
            else Knocking.Offered(o.text("name").orEmpty().take(60), e, c, h, event.pubkey, knock.newNonce()).also { knock.offers[key] = it }
        }
        // Another offer under a key heard before (someone replaying it, changed): not answered.
        if (offered.from != event.pubkey || !MessageDigest.isEqual(offered.c, c) || !MessageDigest.isEqual(offered.h, h)) return null
        val text = buildJsonObject {
            put("id", knock.id)
            put("e", key)
            put("n", PairingCrypto.encode(offered.n))
        }.toString()
        return event(invite, signer, seal(invite, "n", text, NONCE))
    }

    /** A reveal for [knock] in [event]: the offer's code to show once its commitment checks; null for anything else. */
    internal fun readReveal(invite: ConnectInvite, knock: Knocking, event: NostrEvent): KnockOffer? {
        val o = open(invite, event.content, "r", REVEAL) ?: return null
        if (o.text("to") != knock.id) return null
        val offered = knock.offers[o.text("e") ?: return null] ?: return null
        if (offered.from != event.pubkey) return null
        val n = o.bytes("n")?.takeIf { it.size == NONCE_SIZE } ?: return null
        if (!MessageDigest.isEqual(commitment(offered.e, offered.c, n), offered.h)) return null
        val code = code(knock.ecdhPublic, knock.kem.public, offered.e, offered.c, knock.id, offered.n, n)
        offered.code = code
        knock.shown += code
        return KnockOffer(offered.by, code)
    }

    /** Whether [event] says, to [knock], that the invite leads to a group the device answering is no longer in. */
    internal fun readOutdated(invite: ConnectInvite, knock: Knocking, event: NostrEvent): Boolean =
        open(invite, event.content, "x", OUTDATED)?.text("to") == knock.id

    /**
     * The group in an answer to [knock] in [event], or null for anything else: an answer from a device
     * whose code this device didn't show, or whose group isn't the one [invite] leads to.
     */
    internal fun readAnswer(invite: ConnectInvite, knock: Knocking, event: NostrEvent): Joined? {
        val o = open(invite, event.content, "a", ANSWER) ?: return null
        if (o.text("to") != knock.id) return null
        return runCatching {
            val theirs = o.bytes("e")!!
            val c = o.bytes("c")!!
            // Only from the device whose code the person was shown.
            val offered = knock.offers[PairingCrypto.encode(theirs)] ?: return null
            val code = offered.code ?: return null
            if (offered.from != event.pubkey || !MessageDigest.isEqual(offered.c, c) || code !in knock.shown) return null
            val kemSecret = knock.kem.open(c) ?: return null
            val key = try {
                groupKey(knock.ecdh.private, theirs, knock.ecdhPublic, theirs, kemSecret, knock.kem.public, c, knock.id, invite)
            } finally { kemSecret.fill(0) }
            val secret = try { ShareCrypto.open(key, o.bytes("s")!!, GROUP) } finally { key.fill(0) }
            val group = ConnectGroup(secret)
            // Someone else holding the invite can answer too, with a group of their own: not taken.
            if (!invite.leadsTo(group)) return null
            val left = (o["l"] as? JsonArray).orEmpty().mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { t -> t.matches(ConnectSession.GROUP_TAG) && t != group.tag } }
            Joined(group, o.text("name").orEmpty().take(60), left.takeLast(ConnectSession.MAX_LEFT))
        }.getOrNull()
    }

    /**
     * A new device's side: knocks at [invite]'s door until a device of the group lets it in,
     * for up to [KNOCK_MS]. Each offer is told to [offered] (its code for the screen). The group
     * and who let this one in, or null when nobody did.
     */
    suspend fun knock(invite: ConnectInvite, myName: String, outdated: () -> Unit = {}, offered: (KnockOffer) -> Unit = {}): Joined? =
        knock(invite, myName, transportFor(listOf(invite.tag)), KNOCK_MS, outdated, offered)

    /** As [knock]; [outdated] is told when a device of the group says the link leads to a group it's no longer in. */
    internal suspend fun knock(
        invite: ConnectInvite, myName: String, transport: RoomTransport, waitMs: Long,
        outdated: () -> Unit = {}, offered: (KnockOffer) -> Unit = {},
    ): Joined? {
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
                        // An offer: this device's nonce for it goes back (again for one heard before, in case it was lost).
                        readOffer(invite, knock, e, signer)?.let { transport.publish(it); return@collect }
                        readReveal(invite, knock, e)?.let { if (told.add(it.code)) offered(it); return@collect }
                        if (readOutdated(invite, knock, e)) { if (!knock.outdated) { knock.outdated = true; outdated() }; return@collect }
                        readAnswer(invite, knock, e)?.let { got.complete(it) }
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
 * A new knock gets an offer; once its device's nonce comes, the reveal, and [ask] puts it to the
 * person with the code ([KnockRequest]). Let in, [allow] checks it once more (a link lets one
 * device in) and it gets the group's secret. A knock or nonce said again gets the same offer,
 * reveal or answer, so a device that missed one still gets it. Knocks are told apart by their
 * id and both their keys, and the rest of an exchange is taken only from the Nostr key that knocked.
 *
 * Knocks are limited: one new one a door every [NEW_EVERY_MS], [MAX_WAITING] waiting for the
 * person at once, [MAX_AN_HOUR] a door an hour, and [MAX_FROM_AN_HOUR] an hour from one Nostr key,
 * one of them waiting at a time. The rest are let be, unanswered. A knock at a link that leads to a
 * group this device is no longer in is told so.
 */
internal class ConnectDoors(
    private val transport: RoomTransport,
    private val invites: () -> List<ConnectInvite>,
    private val group: () -> ConnectGroup?,
    private val myName: () -> String,
    private val ask: (ConnectInvite, KnockRequest) -> Unit,
    /** The groups this device knows were left because their secret got out: told to the device let in. */
    private val left: () -> List<String> = { emptyList() },
    private val allow: (ConnectInvite, Knock) -> Boolean = { _, _ -> true },
    private val letIn: (ConnectInvite, Knock) -> Unit = { _, _ -> },
    private val clock: () -> Long = System::currentTimeMillis,
    /** False only in tests: someone else's door, answering with a group the invite doesn't lead to. */
    private val checksGroup: Boolean = true,
) {
    private class Waiting(val invite: ConnectInvite, val offer: ConnectDoor.Offer, val from: String, val at: Long, var answered: Boolean = false)

    /** By [Knock.key]. */
    private val waiting = LinkedHashMap<String, Waiting>()
    private val refused = mutableSetOf<String>()
    private val newAt = HashMap<String, ArrayDeque<Long>>()
    /** New knocks heard from each Nostr key, by when. */
    private val fromAt = LinkedHashMap<String, ArrayDeque<Long>>()
    private val toldOutdated = mutableSetOf<String>()
    private val signer by lazy { Schnorr.newPrivateKey() }

    fun start(scope: CoroutineScope): Job = scope.launch(Dispatchers.Default) {
        transport.events.collect { e -> runCatching { handle(e) } }
    }

    private fun handle(e: NostrEvent) {
        val tag = ConnectDoor.tagOf(e) ?: return
        val invite = invites().firstOrNull { it.tag == tag } ?: return
        ConnectDoor.readKnock(invite, e.content)?.let { return knocked(invite, it, e.pubkey) }
        ConnectDoor.readNonce(invite, e.content)?.let { return nonce(it, e.pubkey) }
    }

    private fun knocked(invite: ConnectInvite, knock: Knock, from: String) {
        val now = clock()
        val again = synchronized(this) {
            prune(now)
            if (knock.key in refused) return
            waiting[knock.key]
        }
        if (again != null) {
            if (again.from != from) return
            (if (again.answered) again.offer.answer() else again.offer.offer)?.let(transport::publish)
            return
        }
        val g = group() ?: return
        // A link made before the group's secret changed: it can't let anyone in, and the device is told why.
        if (checksGroup && !invite.leadsTo(g)) {
            if (synchronized(this) { toldOutdated.add(knock.key) }) transport.publish(ConnectDoor.outdated(invite, knock, signer))
            return
        }
        if (!admitNew(invite, from, now)) return
        if (!allow(invite, knock)) return
        val offer = ConnectDoor.offer(invite, knock, g, myName(), signer, left()) ?: return
        synchronized(this) { waiting[knock.key] = Waiting(invite, offer, from, now) }
        transport.publish(offer.offer)
    }

    /** A knocking device's nonce for an offer of this one's: the reveal goes back, and the first time the person is asked. */
    private fun nonce(n: ConnectDoor.Nonce, from: String) {
        val (key, w) = synchronized(this) {
            waiting.entries.firstOrNull { (_, w) -> w.offer.knock.id == n.id && MessageDigest.isEqual(w.offer.ecdh, n.of) }?.toPair()
        } ?: return
        // Only from the device that knocked.
        if (w.from != from) return
        val revealed = w.offer.reveal(n.n) ?: return
        transport.publish(revealed.event)
        val knock = w.offer.knock
        if (revealed.first) ask(w.invite, KnockRequest(knock.id, knock.name, revealed.code) { yes -> decide(key, yes) })
    }

    /** Whether a new knock at [invite]'s door from [from] is heard now, by the limits; counted if it is. */
    @Synchronized private fun admitNew(invite: ConnectInvite, from: String, now: Long): Boolean {
        if (waiting.values.count { !it.answered } >= MAX_WAITING) return false
        // One key's knocks: one waiting at a time, a few an hour, before they count against the door's.
        if (waiting.values.any { !it.answered && it.from == from }) return false
        val mine = fromAt.getOrPut(from) { ArrayDeque() }
        while (mine.isNotEmpty() && now - mine.first() > HOUR_MS) mine.removeFirst()
        if (mine.size >= MAX_FROM_AN_HOUR) return false
        val times = newAt.getOrPut(invite.tag) { ArrayDeque() }
        while (times.isNotEmpty() && now - times.first() > HOUR_MS) times.removeFirst()
        if (times.size >= MAX_AN_HOUR || (times.isNotEmpty() && now - times.last() < NEW_EVERY_MS)) return false
        times.addLast(now)
        mine.addLast(now)
        return true
    }

    @Synchronized private fun prune(now: Long) {
        waiting.values.removeAll { now - it.at > KEPT_MS }
        if (refused.size > 64) refused.clear()
        if (toldOutdated.size > 64) toldOutdated.clear()
        fromAt.values.removeAll { it.isEmpty() || now - it.last() > HOUR_MS }
        while (fromAt.size > 256) fromAt.remove(fromAt.keys.first())
    }

    private fun decide(key: String, yes: Boolean) {
        val w = synchronized(this) {
            val w = waiting[key] ?: return
            if (w.answered) return
            if (!yes) { waiting.remove(key); refused += key; return }
            w
        }
        if (!allow(w.invite, w.offer.knock)) { synchronized(this) { waiting.remove(key); refused += key }; return }
        val answer = w.offer.answer() ?: return
        synchronized(this) { w.answered = true }
        letIn(w.invite, w.offer.knock)
        transport.publish(answer)
    }

    companion object {
        const val NEW_EVERY_MS = 5_000L
        const val MAX_WAITING = 3
        const val MAX_AN_HOUR = 20
        const val MAX_FROM_AN_HOUR = 3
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
    private val left: () -> List<String> = { emptyList() },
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

    /** Whether [invite] can still let a device in: pending, not expired and not used yet. */
    fun open(invite: ConnectInvite): Boolean = synchronized(pending) {
        prune()
        pending.any { it.invite == invite && it.usedBy == null }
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
            ask = { _, request -> ask(request) }, left = left, allow = ::allow, letIn = ::letIn,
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
            // The device let in, and none other under its id: the knock's keys too.
            p.usedBy == null || p.usedBy == knock.key
        }
    }

    /** The person let [knock] in: the link is used, and lets nobody else in. */
    private fun letIn(invite: ConnectInvite, knock: Knock) {
        val first = synchronized(pending) {
            val p = pending.firstOrNull { it.invite == invite } ?: return
            (p.usedBy == null).also { if (it) { p.usedBy = knock.key; p.usedAt = System.currentTimeMillis() } }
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
