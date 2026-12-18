package com.opentune.data.addons

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Only OpenTune's own add-on servers receive proofs. No APK-wide shared secret.
 * Each server keeps its own sign-ins, so the device verifies with each one apart,
 * with its own hardware key and session.
 */
object FirstPartyAddonAuth {
    class VerificationFailure(message: String, cause: Throwable? = null, val code: String? = null) : IOException(message, cause)

    /**
     * What the server says about the phone or the build itself. Trying again can't change it,
     * so it isn't tried every minute and the reason says what would.
     */
    private val LASTING = mapOf(
        "LOCKED_VERIFIED_BOOT_REQUIRED" to "This phone's bootloader is unlocked, and AerTune only works on phones with a locked bootloader. Your other add-ons and JioSaavn still work",
        "HARDWARE_KEY_REQUIRED" to "This phone has no hardware-backed key store, which AerTune needs. Your other add-ons and JioSaavn still work",
        "APP_SIGNER_MISMATCH" to "AerTune works only with the official NepTune build. This copy is signed by someone else",
        "APP_ID_MISMATCH" to "AerTune works only with the official NepTune build",
    )
    private const val LASTING_BLOCK_MS = 24L * 60 * 60 * 1000
    /** The add-on on OpenTune's own server (services/lossless-addon/vps); browsers pair through it. */
    const val ORIGIN = "https://addon-opentune.rethinknow.in"
    /** The same add-on as a Cloudflare Worker, where it ran first. */
    const val WORKER_ORIGIN = "https://opentune-lossless-addon.create-a-new-site-with-sites.workers.dev"
    /** AerTune, the project's own lossless source; it verifies devices the same way. */
    const val AERTUNE_ORIGIN = "https://aertune.aerluc.workers.dev"
    val ORIGINS = listOf(ORIGIN, WORKER_ORIGIN, AERTUNE_ORIGIN)
    /**
     * Whether [base] is AerTune's own service, under whatever personal key or
     * path the link carries: the one add-on the UI may call official. A name
     * alone proves nothing (any manifest may claim it), the origin is the proof.
     */
    fun isAerTune(base: String): Boolean = runCatching { AddonProtocol.url(base) }.getOrNull()
        ?.let { it.scheme == "https" && it.host == AERTUNE_ORIGIN.removePrefix("https://") } == true
    private val HOSTS = ORIGINS.map { it.removePrefix("https://") }.toSet()
    private const val ALIAS = "opentune.addon.attestation.v1"
    /** The Worker keeps the key and session made before there were two servers. */
    private fun aliasFor(origin: String) = if (origin == WORKER_ORIGIN) ALIAS else "$ALIAS.${origin.removePrefix("https://")}"
    private val mutexes = ConcurrentHashMap<String, Mutex>()
    private lateinit var dir: File
    private val http by lazy { OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(25, TimeUnit.SECONDS).build() }
    private val store get() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val blockedUntil = ConcurrentHashMap<String, Long>()
    private val blockedReason = ConcurrentHashMap<String, String>()
    fun init(context: Context) { dir = context.noBackupFilesDir }
    private fun fileFor(origin: String) = File(dir, if (origin == WORKER_ORIGIN) "addon-device-session.json" else "addon-device-session-${origin.removePrefix("https://")}.json")
    fun protects(url: okhttp3.HttpUrl): Boolean = url.scheme == "https" && url.host in HOSTS && url.port == 443 &&
            !url.encodedPath.endsWith("/manifest.json") && !url.encodedPath.endsWith("/health") && url.encodedPath != "/"
    private fun b64(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    private fun sha(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private fun sign(alias: String, value: String): String = Signature.getInstance("SHA256withECDSA").run {
        initSign(store.getKey(alias, null) as java.security.PrivateKey); update(value.toByteArray(Charsets.UTF_8)); b64(sign())
    }
    /** Cancellable even while an enrollment server is stalled. */
    internal suspend fun call(request: Request, client: OkHttpClient = http): JSONObject = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try { continuation.resume(response.use { parseReply(request, it) }) }
                catch (e: Exception) { continuation.resumeWithException(e) }
            }
        })
    }
    private fun parseReply(request: Request, response: Response): JSONObject {
        val source = response.body?.source() ?: throw IOException("Empty verification response")
        source.request(80_001); if (source.buffer.size > 80_000) throw IOException("Invalid verification response")
        val data = runCatching { JSONObject(source.readUtf8()) }.getOrElse { throw IOException("Device verification is unavailable") }
        if (!response.isSuccessful) {
            val stage = when (request.url.encodedPath) {
                "/auth/challenge" -> "Verification challenge"
                "/auth/enroll" -> "Device enrollment"
                else -> "NepTune verification"
            }
            val code = data.optString("code").takeIf { it.matches(Regex("[A-Z0-9_]{3,64}")) }
            LASTING[code]?.let { throw VerificationFailure("$it ($code)", code = code) }
            throw VerificationFailure("$stage failed (HTTP ${response.code}${code?.let { "; $it" }.orEmpty()}); retry on a supported, locked device", code = code)
        }
        return data
    }
    private fun post(origin: String, path: String, body: String) = Request.Builder().url(origin + path).post(body.toRequestBody("application/json".toMediaType())).build()
    private suspend fun session(origin: String): JSONObject {
        check(::dir.isInitialized) { "NepTune verification has not initialized" }
        val file = fileFor(origin)
        val alias = aliasFor(origin)
        val old = runCatching { JSONObject(file.readText()) }.getOrNull()
        if (old != null && old.optLong("expires") > System.currentTimeMillis() + old.optLong("offset") + 60_000 && store.containsAlias(alias)) return old
        val blockedFor = (blockedUntil[origin] ?: 0L) - System.currentTimeMillis()
        if (blockedFor > 0) {
            val reason = blockedReason[origin] ?: "NepTune device verification failed"
            // Held back for a day, it's something a minute won't change.
            throw VerificationFailure(if (blockedFor > 60_000) reason else "$reason; retry in a minute")
        }
        try {
            val challenge = call(Request.Builder().url("$origin/auth/challenge").build())
            val offset = challenge.getLong("serverTime") - System.currentTimeMillis()
            val value = challenge.getString("challenge")
            store.deleteEntry(alias)
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .setAttestationChallenge(Base64.decode(value, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP))
                    .build())
            }.generateKeyPair()
            val chain = JSONArray(store.getCertificateChain(alias).map { Base64.encodeToString(it.encoded, Base64.NO_WRAP) })
            val input = JSONObject().put("challenge", value).put("chain", chain).put("proof", sign(alias, "OpenTune-Enrollment-v1\n$value"))
            val result = call(post(origin, "/auth/enroll", input.toString())).put("offset", offset)
            // Tokens are useless without the non-exportable keystore key and are never backed up.
            val temporary = File(file.parentFile, file.name + ".tmp")
            temporary.writeText(result.toString()); check(temporary.renameTo(file))
            return result
        } catch (e: CancellationException) {
            // Skipping a song or a lookup deadline is not a failed device proof.
            throw e
        } catch (e: Exception) {
            val lasting = e is VerificationFailure && e.code in LASTING
            blockedUntil[origin] = System.currentTimeMillis() + if (lasting) LASTING_BLOCK_MS else 60_000
            val reason = when (e) {
                is VerificationFailure -> e.message.orEmpty()
                is java.net.SocketTimeoutException -> "NepTune verification timed out; retry on a working connection"
                is java.net.UnknownHostException -> "Cannot reach NepTune verification; check your connection or DNS"
                is java.security.GeneralSecurityException -> "Android could not create the hardware verification key; a supported, locked device is required"
                else -> "NepTune device verification failed; use the official build on a supported, locked device"
            }
            blockedReason[origin] = reason
            throw VerificationFailure(reason, e)
        }
    }
    suspend fun authorize(request: Request, body: String = ""): Request = withContext(Dispatchers.IO) {
        val origin = "https://${request.url.host}"
        require(request.url.scheme == "https" && request.url.port == 443 && origin in ORIGINS) { "Device proofs cannot leave NepTune's source" }
        mutexes.computeIfAbsent(origin) { Mutex() }.withLock {
            val alias = aliasFor(origin)
            val session = session(origin)
            val token = session.getString("session")
            val time = (System.currentTimeMillis() + session.optLong("offset")).toString()
            val nonce = b64(ByteArray(24).also { SecureRandom().nextBytes(it) })
            val path = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
            val canonical = listOf("OpenTune-Addon-v1", token, time, nonce, request.method, path, sha(body)).joinToString("\n")
            request.newBuilder().header("User-Agent", "OpenTune/verified-addon-v1")
                .header("Authorization", "Bearer $token").header("X-OpenTune-Time", time)
                .header("X-OpenTune-Nonce", nonce).header("X-OpenTune-Signature", sign(alias, canonical)).build()
        }
    }
    /** The first-party origin that answered a pairing's info, kept for its approval. */
    private val pairingOrigins = mutableMapOf<String, String>()

    suspend fun pairingInfo(id: String): JSONObject {
        require(id.matches(Regex("[A-Za-z0-9_-]{43}")))
        // A pairing lives at exactly one first-party origin: ask each in
        // turn until one knows it, and remember which for the approval.
        var failure: Exception? = null
        for (origin in ORIGINS) {
            try {
                val request = authorize(Request.Builder().url("$origin/auth/web/info?id=$id").build())
                val info = withContext(Dispatchers.IO) { call(request) }
                if (info.optBoolean("ok")) { pairingOrigins[id] = origin; return info }
            } catch (e: Exception) { failure = e }
        }
        throw failure ?: IllegalStateException("Browser request has expired")
    }
    suspend fun approveBrowser(id: String) {
        require(id.matches(Regex("[A-Za-z0-9_-]{43}")))
        val body = JSONObject().put("id", id).toString()
        val request = authorize(post(pairingOrigins[id] ?: ORIGIN, "/auth/web/approve", body), body)
        withContext(Dispatchers.IO) { call(request).also { check(it.optBoolean("ok")) { "Browser approval failed" } } }
    }
}
