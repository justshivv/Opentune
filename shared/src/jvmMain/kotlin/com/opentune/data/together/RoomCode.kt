package com.opentune.data.together

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import org.bouncycastle.crypto.generators.MLKEMKeyPairGenerator
import org.bouncycastle.crypto.kems.MLKEMExtractor
import org.bouncycastle.crypto.kems.MLKEMGenerator
import org.bouncycastle.crypto.params.MLKEMKeyGenerationParameters
import org.bouncycastle.crypto.params.MLKEMParameters
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.bouncycastle.crypto.params.MLKEMPublicKeyParameters

/**
 * A room is named by a 12-character code, like K7QX-M2PA-9DTE. Everything
 * else comes from it: the tag relays file the room's messages under, and
 * the key they're encrypted with. Relays only ever see the tag and
 * ciphertext; whoever has the code can read and write.
 */
class RoomCode private constructor(val raw: String) {
    /** "K7QX-M2PA-9DTE" */
    val pretty: String get() = raw.chunked(4).joinToString("-")

    /** What relays index the room's events by; reveals nothing about the code. */
    val tag: String by lazy { sha256("opentune/together/tag/$raw").toHex().take(32) }

    /** AES-256 key for the room's messages, stretched so the code can't be guessed quickly from the tag. */
    private val key: SecretKeySpec by lazy {
        val spec = PBEKeySpec(raw.toCharArray(), "opentune/together/key".toByteArray(), ITERATIONS, 256)
        SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
    }

    /** Encrypts [plain] as base64(iv || ciphertext), bound to this room's tag. */
    fun seal(plain: String): String = gcmSeal(key, tag, plain)

    /** The plain text of a [seal]ed message, or null if it isn't one of this room's. */
    fun open(sealed: String): String? = gcmOpen(key, tag, sealed)

    /** A link that opens the room in OpenTune. */
    val appLink: String get() = "opentune://together/$raw"
    val link: String get() = "https://justshivv.github.io/Opentune/together/#code=$raw"

    override fun equals(other: Any?) = other is RoomCode && other.raw == raw
    override fun hashCode() = raw.hashCode()
    override fun toString() = pretty

    companion object {
        /** No 0/O or 1/I, so a code read aloud or off a screen can't be misread. */
        const val ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        const val LENGTH = 12
        private const val ITERATIONS = 40_000
        private val random = SecureRandom()

        fun generate() = RoomCode(String(CharArray(LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] }))

        /** A code typed or pasted in any form ("k7qx m2pa-9dte", or inside a link); null if it isn't one. */
        fun parse(text: String?): RoomCode? {
            text ?: return null
            val value = text.trim()
            val uri = runCatching { java.net.URI(value) }.getOrNull()
            val candidate = when {
                uri?.scheme.equals("opentune", ignoreCase = true) && uri?.host == "together" -> uri.path.trim('/')
                uri?.scheme == "https" && uri.host == "justshivv.github.io" && uri.path.trimEnd('/') == "/Opentune/together" ->
                    uri.fragment?.takeIf { it.startsWith("code=") }?.removePrefix("code=") ?: return null
                uri?.scheme != null -> return null
                else -> value
            }
            if (!candidate.matches(Regex("[A-Za-z0-9\\s-]+"))) return null
            val cleaned = candidate.uppercase().filter { it.isLetterOrDigit() }
            return cleaned.takeIf { it.length == LENGTH && it.all { c -> c in ALPHABET } }?.let(::RoomCode)
        }

        /** A valid invite URL or printed code in a shared message. */
        fun find(text: String?): RoomCode? {
            text ?: return null
            Regex("""(?:https://|opentune://)\S+""").findAll(text).forEach { match ->
                parse(match.value.trimEnd('.', ',', ')'))?.let { return it }
            }
            val group = "[$ALPHABET]{4}"
            return Regex("""\b$group-$group-$group\b""", RegexOption.IGNORE_CASE).find(text)?.value?.let(::parse)
        }

        internal fun sha256(s: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    }
}

/**
 * A guest's ML-KEM-768 key pair (FIPS 203) for being let into a room: the public half rides
 * in its knock, the host encapsulates a secret to it, and only this guest gets the secret back.
 * Made once a session; lost with it.
 */
class AdmitKem private constructor(private val private: MLKEMPrivateKeyParameters) {
    /** The encapsulation key, [PUBLIC_SIZE] bytes. */
    val public: ByteArray = private.publicKey

    /** The secret the host encapsulated in [ciphertext]; null for anything that isn't one. */
    fun open(ciphertext: ByteArray): ByteArray? =
        if (ciphertext.size != CIPHERTEXT_SIZE) null else runCatching { MLKEMExtractor(private).extractSecret(ciphertext) }.getOrNull()

    companion object {
        const val PUBLIC_SIZE = 1184
        const val CIPHERTEXT_SIZE = 1088
        private val rng = SecureRandom()

        fun generate(): AdmitKem {
            val gen = MLKEMKeyPairGenerator().apply { init(MLKEMKeyGenerationParameters(rng, MLKEMParameters.ml_kem_768)) }
            return AdmitKem(gen.generateKeyPair().private as MLKEMPrivateKeyParameters)
        }

        /** For tests: the pair FIPS 203 makes from a 64-byte seed (d then z). */
        fun fromSeed(seed: ByteArray): AdmitKem = AdmitKem(MLKEMPrivateKeyParameters(MLKEMParameters.ml_kem_768, seed))

        /** A secret encapsulated to [theirPublic]: the ciphertext to send, and the secret to keep. */
        fun encapsulate(theirPublic: ByteArray): Pair<ByteArray, ByteArray>? = runCatching {
            require(theirPublic.size == PUBLIC_SIZE)
            val made = MLKEMGenerator(rng).generateEncapsulated(MLKEMPublicKeyParameters(MLKEMParameters.ml_kem_768, theirPublic))
            made.encapsulation to made.secret
        }.getOrNull()
    }
}

/** A room key sealed for one guest: [key], and with ML-KEM the [ciphertext] the guest needs too. */
data class WrappedKey(val key: String, val ciphertext: String? = null)

/**
 * The key a room's own messages travel under once someone is let in: random,
 * made by the host, and handed only to the people it approves (see
 * [wrapFor]). The code alone opens just the lobby, where people knock.
 *
 * It's sealed for a guest under ECDH on secp256k1 (the two Nostr keys) and, when the guest
 * sent an ML-KEM key, a secret encapsulated to it as well: both go into the sealing key, so a
 * recording of the relays stays sealed even once secp256k1 falls (to a quantum computer, say)
 * while ML-KEM holds, and the other way round. A guest from before ML-KEM gets the ECDH seal.
 */
class RoomKey(internal val bytes: ByteArray, private val tag: String) {
    private val spec = SecretKeySpec(bytes, "AES")
    fun seal(plain: String): String = gcmSeal(spec, tag, plain)
    fun open(sealed: String): String? = gcmOpen(spec, tag, sealed)

    /**
     * This key, sealed so only the holder of the private key matching [theirPublic] (and of the
     * ML-KEM key [theirKem], when they sent one) can open it.
     */
    fun wrapFor(myPrivate: ByteArray, theirPublic: ByteArray, theirKem: ByteArray? = null): WrappedKey? {
        val shared = Schnorr.sharedSecret(myPrivate, theirPublic) ?: return null
        val plain = java.util.Base64.getEncoder().encodeToString(bytes)
        if (theirKem == null) return WrappedKey(gcmSeal(admitKey(shared), tag, plain))
        val (ciphertext, secret) = AdmitKem.encapsulate(theirKem) ?: return null
        try {
            val key = admitKey(shared, secret, Schnorr.publicKey(myPrivate), theirPublic, theirKem, ciphertext)
            return WrappedKey(gcmSeal(key, tag, plain), java.util.Base64.getEncoder().encodeToString(ciphertext))
        } finally { secret.fill(0) }
    }

    companion object {
        private val rng = SecureRandom()
        fun random(tag: String) = RoomKey(ByteArray(32).also(rng::nextBytes), tag)

        /**
         * A key [wrapFor] sealed for us, from the host whose public key is [theirPublic]; with
         * [ciphertext], also behind our ML-KEM key [kem]. A seal without one is only taken
         * from a host that predates ML-KEM.
         */
        fun unwrap(wrapped: String, myPrivate: ByteArray, theirPublic: ByteArray, tag: String, ciphertext: String? = null, kem: AdmitKem? = null): RoomKey? {
            val shared = Schnorr.sharedSecret(myPrivate, theirPublic) ?: return null
            val key = if (ciphertext == null) admitKey(shared) else {
                val ct = runCatching { java.util.Base64.getDecoder().decode(ciphertext) }.getOrNull() ?: return null
                val secret = kem?.open(ct) ?: return null
                admitKey(shared, secret, theirPublic, Schnorr.publicKey(myPrivate), kem.public, ct).also { secret.fill(0) }
            }
            val plain = gcmOpen(key, tag, wrapped) ?: return null
            val bytes = runCatching { java.util.Base64.getDecoder().decode(plain) }.getOrNull()?.takeIf { it.size == 32 } ?: return null
            return RoomKey(bytes, tag)
        }

        private fun admitKey(shared: ByteArray) =
            SecretKeySpec(MessageDigest.getInstance("SHA-256").digest("opentune/together/admit".toByteArray() + shared), "AES")

        /**
         * ECDH's secret and ML-KEM's together: HKDF-SHA256 over both, its info binding the host's and
         * the guest's public keys, the guest's ML-KEM key and the ciphertext, so the key belongs to this
         * one exchange (Connect's invites bind theirs the same way).
         */
        internal fun admitKey(shared: ByteArray, kem: ByteArray, host: ByteArray, guest: ByteArray, kemPublic: ByteArray, ciphertext: ByteArray): SecretKeySpec {
            fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
            val info = "opentune/together/admit/v2".toByteArray() + host + guest + sha(kemPublic) + sha(ciphertext)
            val mac = javax.crypto.Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
            val ikm = shared + kem
            val prk = mac.doFinal(ikm)
            ikm.fill(0)
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            val okm = mac.doFinal(info + byteArrayOf(1))
            prk.fill(0)
            return SecretKeySpec(okm, "AES")
        }
    }
}

private val gcmRandom = SecureRandom()

/** AES-GCM: base64(iv || ciphertext), with [tag] as associated data. */
fun gcmSeal(key: SecretKeySpec, tag: String, plain: String): String {
    val iv = ByteArray(12).also(gcmRandom::nextBytes)
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
    c.updateAAD(tag.toByteArray())
    return java.util.Base64.getEncoder().encodeToString(iv + c.doFinal(plain.toByteArray()))
}

fun gcmOpen(key: SecretKeySpec, tag: String, sealed: String): String? = runCatching {
    val all = java.util.Base64.getDecoder().decode(sealed)
    if (all.size < 12 + 16) return null
    val c = Cipher.getInstance("AES/GCM/NoPadding")
    c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, all, 0, 12))
    c.updateAAD(tag.toByteArray())
    String(c.doFinal(all, 12, all.size - 12))
}.getOrNull()

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
fun String.hexToBytes(): ByteArray = chunked(2).map { it.toInt(16).toByte() }.toByteArray()
