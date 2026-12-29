package com.opentune.data.connect

import com.opentune.data.account.PairingCrypto
import com.opentune.data.account.ShareCrypto
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RelayPool
import com.opentune.data.together.RoomTransport
import com.opentune.data.together.Schnorr
import com.opentune.data.together.Together
import com.opentune.data.together.toHex
import java.nio.charset.StandardCharsets.UTF_8
import java.security.KeyPair
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Pairing a watch (or a TV) without typing. The watch makes a one-use P-256 key pair and shows only
 * its public key, as a QR code (`opentune://watch/#…`). The phone scans it, the person says
 * yes on the phone, and the phone seals the Connect group (and, if they ticked it, the
 * YouTube Music session) for that key with a one-use key of its own, through the relays
 * Connect runs on. Only the watch holding the private key can open it: not someone who saw
 * or photographed the code, nor the relays, nor anyone reading their copies later, since
 * the private key stays in the watch's memory and goes when pairing ends. A TV pairs the same
 * way: its code says `opentune://tv/` instead, and may carry its phone-remote invite too.
 */
class WatchPairingKey private constructor(private val pair: KeyPair) {
    /** The public key the code shows (uncompressed, 65 bytes). */
    internal val public: ByteArray = ShareCrypto.raw(pair.public as ECPublicKey)

    /** The secret the code shows beside the key: never sent, mixed into the key (see [ShareCrypto.sharedKey]). */
    private val secret: ByteArray = ShareCrypto.codeSecret()

    val code: WatchCode get() = WatchCode(public, secret = secret)

    /**
     * The AES keys this device may share with the phone whose one-use public key is [phone]:
     * the one with the code's secret, then the one without, from a phone that predates it.
     */
    internal fun sharedWith(phone: ByteArray): List<ByteArray> =
        listOf(ShareCrypto.sharedKey(pair.private, phone, public, phone, secret), ShareCrypto.sharedKey(pair.private, phone, public, phone))

    companion object {
        /** A new key pair. Elliptic-curve work: off the main thread (see [WatchPairing.receive]). */
        internal fun generate() = WatchPairingKey(ShareCrypto.keyPair())
    }
}

/**
 * A watch's (or TV's) pairing code as the phone reads it: the device's one-use public key,
 * what [kind] of device shows it, and for a TV its phone-remote invite
 * ([com.opentune.data.remote.RemoteInvite]'s link), so one scan also pairs the phone as the
 * TV's trackpad when both are on one Wi-Fi.
 */
class WatchCode internal constructor(
    internal val public: ByteArray,
    val kind: String = WATCH,
    val remoteInvite: String? = null,
    /** 32 bytes the code carries beside the key, mixed into it; null from a device that predates them. */
    internal val secret: ByteArray? = null,
) {
    /** What the relays file the pairing under; it says nothing about the key. */
    val tag: String get() = MessageDigest.getInstance("SHA-256")
        .digest("opentune/watch-pair/${PairingCrypto.encode(public)}".toByteArray(UTF_8)).toHex().take(32)

    val link: String get() {
        val extra = remoteInvite?.removePrefix(REMOTE_LINK)?.takeIf { kind == TV && it.matches(SAFE) }?.let { "?remote=$it" }.orEmpty()
        // The secret goes in the path: a phone that predates it reads only the query and the key.
        val mixed = secret?.let(PairingCrypto::encode).orEmpty()
        return "opentune://$kind/$mixed$extra#" + PairingCrypto.encode(public)
    }

    /** The same key shown by a TV, with [remoteInvite] riding along. */
    fun onTv(remoteInvite: String?): WatchCode = WatchCode(public, TV, remoteInvite?.takeIf { it.startsWith(REMOTE_LINK) }, secret)

    override fun equals(other: Any?) = other is WatchCode && other.public.contentEquals(public)
    override fun hashCode() = public.contentHashCode()

    companion object {
        const val WATCH = "watch"
        const val TV = "tv"
        const val LINK = "opentune://watch/#"
        const val TV_LINK = "opentune://tv/#"
        /** 65 bytes in base64url without padding. */
        private val ENCODED = Regex("[A-Za-z0-9_-]{87}")
        private val SAFE = Regex("[A-Za-z0-9_-]{1,2000}")
        /** 32 bytes in base64url without padding. */
        private val SECRET = Regex("[A-Za-z0-9_-]{43}")
        private const val REMOTE_LINK = "opentune://remote/#"

        /**
         * The code in a scanned `opentune://watch/#…` or `opentune://tv/…#…` link, checked to be
         * a point on the curve; null for anything else.
         */
        fun parse(text: String?): WatchCode? {
            val value = text?.trim() ?: return null
            val kind = when {
                value.startsWith("opentune://watch/") -> WATCH
                value.startsWith("opentune://tv/") -> TV
                else -> return null
            }
            val raw = value.substringAfter('#', "")
            if (!raw.matches(ENCODED)) return null
            // Only a TV's code carries a remote invite, and only as the one query it knows.
            val remote = if (kind != TV) null else value.substringBefore('#').substringAfter("?remote=", "")
                .takeIf { it.matches(SAFE) }?.let { REMOTE_LINK + it }
            val secret = value.substringAfter("://$kind/").substringBefore('#').substringBefore('?')
                .takeIf { it.matches(SECRET) }?.let(PairingCrypto::decode)
            return runCatching { PairingCrypto.decode(raw).also { ShareCrypto.publicKey(it) } }.getOrNull()?.let { WatchCode(it, kind, remote, secret) }
        }
    }
}

/** What the phone sends the watch: the Connect group, maybe the session, and who sent it. */
data class WatchOffer(
    val group: String, val cookie: String?, val name: String,
    /** The groups the phone knows were left because their secret got out: the watch says them in its presence. */
    val left: List<String> = emptyList(),
)

object WatchPairing {
    /** How long a code on the watch lasts. */
    const val OFFER_MS = 3 * 60_000L
    /** How long the phone waits for the watch to answer: the person confirms on the watch meanwhile. */
    const val ANSWER_MS = 90_000L
    /** How often the phone sends again until the watch answers (a relay may not have been connected yet). */
    internal const val RESEND_MS = 2_000L

    private const val OFFER = "watch/offer"
    private const val ACK = "watch/ack"

    private val json = Json { ignoreUnknownKeys = true }

    internal fun offerText(o: WatchOffer): String = buildJsonObject {
        put("t", "offer"); put("v", 2); put("group", o.group); put("name", o.name)
        o.cookie?.let { put("cookie", it) }
        if (o.left.isNotEmpty()) put("left", kotlinx.serialization.json.JsonArray(o.left.map(::JsonPrimitive)))
    }.toString()

    internal fun ackText(name: String): String = buildJsonObject { put("t", "ack"); put("name", name) }.toString()

    internal fun parseOffer(text: String): WatchOffer? = runCatching {
        val o = json.parseToJsonElement(text) as JsonObject
        if (o["t"]?.jsonPrimitive?.contentOrNull != "offer" || o["v"]?.jsonPrimitive?.intOrNull != 2) return null
        val group = o["group"]?.jsonPrimitive?.contentOrNull?.takeIf { ConnectGroup.parse(it) != null } ?: return null
        val left = (o["left"] as? kotlinx.serialization.json.JsonArray).orEmpty()
            .mapNotNull { it.jsonPrimitive.contentOrNull?.takeIf { t -> t.matches(ConnectSession.GROUP_TAG) } }.takeLast(ConnectSession.MAX_LEFT)
        WatchOffer(group, o["cookie"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }, o["name"]?.jsonPrimitive?.contentOrNull.orEmpty().take(40), left)
    }.getOrNull()

    internal fun parseAck(text: String): String? = runCatching {
        val o = json.parseToJsonElement(text) as JsonObject
        if (o["t"]?.jsonPrimitive?.contentOrNull != "ack") null else o["name"]?.jsonPrimitive?.contentOrNull.orEmpty()
    }.getOrNull()

    /** An event's content: the phone's one-use public key (on the offer only) and the sealed text. */
    internal fun envelope(phone: ByteArray?, sealed: ByteArray): String = buildJsonObject {
        phone?.let { put("k", PairingCrypto.encode(it)) }
        put("s", PairingCrypto.encode(sealed))
    }.toString()

    internal class Envelope(val phone: ByteArray?, val sealed: ByteArray)

    internal fun readEnvelope(text: String): Envelope? = runCatching {
        val o = json.parseToJsonElement(text) as JsonObject
        val phone = o["k"]?.jsonPrimitive?.contentOrNull?.let(PairingCrypto::decode)
        Envelope(phone, PairingCrypto.decode(o["s"]!!.jsonPrimitive.content))
    }.getOrNull()

    internal fun transportFor(code: WatchCode): RoomTransport = RelayPool(
        Together.CONNECT_RELAYS,
        buildJsonObject {
            put("kinds", JsonArray(listOf(JsonPrimitive(ConnectSession.KIND))))
            put("#t", JsonArray(listOf(JsonPrimitive(code.tag))))
            put("since", System.currentTimeMillis() / 1000 - 10)
        },
    )

    private fun event(code: WatchCode, signer: ByteArray, content: String) =
        NostrEvent.signed(signer, ConnectSession.KIND, listOf(listOf("t", code.tag)), content)

    /**
     * The watch's side: makes a one-use key pair, hands its code to [onCode] once the watch
     * can be heard, and waits up to [OFFER_MS] for a phone's offer sealed for it. The offer
     * is put to the person with [confirm]: nothing is answered or used before a yes. With a
     * yes the phone hears [myName] and the offer is returned; null when the time runs out or
     * the person says no (the key is spent either way: show a new code).
     */
    suspend fun receive(myName: String, onCode: (WatchCode) -> Unit, confirm: suspend (WatchOffer) -> Boolean): WatchOffer? {
        val key = withContext(Dispatchers.Default) { WatchPairingKey.generate() }
        return receive(key, myName, onCode, transportFor(key.code), OFFER_MS, confirm)
    }

    /**
     * A TV's side: as [receive], with the code saying it's a TV's and carrying the TV's
     * phone-remote invite ([remoteInvite], a `opentune://remote/#…` link) when it has one.
     */
    suspend fun receiveOnTv(myName: String, remoteInvite: String?, onCode: (WatchCode) -> Unit, confirm: suspend (WatchOffer) -> Boolean): WatchOffer? {
        val key = withContext(Dispatchers.Default) { WatchPairingKey.generate() }
        return receive(key, myName, { onCode(it.onTv(remoteInvite)) }, transportFor(key.code), OFFER_MS, confirm)
    }

    internal suspend fun receive(
        key: WatchPairingKey, myName: String, onCode: (WatchCode) -> Unit, transport: RoomTransport, waitMs: Long,
        confirm: suspend (WatchOffer) -> Boolean,
    ): WatchOffer? {
        val code = key.code
        // Off the main thread: on a watch the first elliptic-curve key takes seconds.
        val signer = withContext(Dispatchers.Default) { Schnorr.newPrivateKey() }
        transport.start()
        try {
            return coroutineScope {
                val got = CompletableDeferred<Pair<WatchOffer, ByteArray>>()
                val listen = launch(Dispatchers.Default) {
                    transport.events.collect { e ->
                        if (got.isCompleted) return@collect
                        val env = readEnvelope(e.content) ?: return@collect
                        val phone = env.phone ?: return@collect
                        val keys = runCatching { key.sharedWith(phone) }.getOrNull() ?: return@collect
                        // The key with the code's secret first; without it only from a phone that predates it.
                        var opened: Pair<WatchOffer, ByteArray>? = null
                        for (shared in keys) {
                            val offer = runCatching { String(ShareCrypto.open(shared, env.sealed, OFFER), UTF_8) }.getOrNull()?.let(::parseOffer)
                            if (offer != null && opened == null) opened = offer to shared
                        }
                        keys.filter { it !== opened?.second }.forEach { it.fill(0) }
                        if (opened != null && !got.complete(opened)) opened.second.fill(0)
                    }
                }
                val heard = launch { transport.connected.first { it > 0 }; onCode(code) }
                val received = withTimeoutOrNull(waitMs) { got.await() }
                listen.cancel(); heard.cancel()
                val (offer, shared) = received ?: return@coroutineScope null
                try {
                    if (!confirm(offer)) return@coroutineScope null
                    val ack = withContext(Dispatchers.Default) { envelope(null, ShareCrypto.seal(shared, ackText(myName).toByteArray(UTF_8), ACK)) }
                    // Said a few times: the phone may miss the first while its relays connect.
                    repeat(3) { transport.publish(event(code, signer, ack)); delay(400) }
                    offer
                } finally {
                    shared.fill(0)
                }
            }
        } finally {
            transport.close()
        }
    }

    /**
     * The phone's side, once the person said yes there: seals [offer] for the watch behind
     * [code] and sends it until the watch answers, for up to [ANSWER_MS]. The watch's name,
     * or null when it didn't answer.
     */
    suspend fun send(code: WatchCode, offer: WatchOffer): String? = send(code, offer, transportFor(code), ANSWER_MS)

    internal suspend fun send(code: WatchCode, offer: WatchOffer, transport: RoomTransport, waitMs: Long): String? {
        val sealed = withContext(Dispatchers.Default) {
            val pair = ShareCrypto.keyPair()
            val mine = ShareCrypto.raw(pair.public as ECPublicKey)
            val shared = ShareCrypto.sharedKey(pair.private, code.public, code.public, mine, code.secret)
            Sealed(Schnorr.newPrivateKey(), shared, envelope(mine, ShareCrypto.seal(shared, offerText(offer).toByteArray(UTF_8), OFFER)))
        }
        transport.start()
        try {
            return coroutineScope {
                val answered = CompletableDeferred<String>()
                val listen = launch(Dispatchers.Default) {
                    transport.events.collect { e ->
                        // The phone's own offers carry its key; the watch's answer doesn't.
                        val env = readEnvelope(e.content)?.takeIf { it.phone == null } ?: return@collect
                        runCatching { String(ShareCrypto.open(sealed.shared, env.sealed, ACK), UTF_8) }.getOrNull()
                            ?.let(::parseAck)?.let { answered.complete(it) }
                    }
                }
                val resend = launch {
                    while (true) { transport.publish(event(code, sealed.signer, sealed.content)); delay(RESEND_MS) }
                }
                val name = withTimeoutOrNull(waitMs) { answered.await() }
                listen.cancel(); resend.cancel()
                name
            }
        } finally {
            sealed.shared.fill(0)
            transport.close()
        }
    }

    private class Sealed(val signer: ByteArray, val shared: ByteArray, val content: String)
}
