package com.opentune.data.addons

import com.opentune.data.Http
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.*
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Bounded requests with cancellation and no ambient cookies or authentication. */
object AddonHttp {
    private val slots = AddonRequestSlots()
    private const val USER_AGENT = "BitChord/v1.8.1"
    /** [paused]: the add-on said its owner paused it ([retryAfterSeconds] is then how long, up to a day). */
    class Failure(
        val status: Int,
        val retryAfterSeconds: Long = 0,
        val paused: Boolean = false,
        /** Stable machine code from the add-on's JSON refusal, when it sent one. */
        val code: String? = null,
        /** The add-on's own human sentence, bounded; display falls back to it. */
        val serverMessage: String? = null,
    ) : IOException(if (paused) "Add-on paused by its owner" else com.opentune.i18n.Tr.f("Add-on returned HTTP {0}", status))
    private val client by lazy { Http.client.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES).authenticator(Authenticator.NONE).proxyAuthenticator(Authenticator.NONE)
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(8, TimeUnit.SECONDS).connectTimeout(4, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
        .dns { host ->
            Dns.SYSTEM.lookup(host).also { addresses ->
                // "localhost" is an add-on on this device (an IP address given outright never gets here);
                // it may only mean this device, and nothing else may be a private address.
                val allowed = if (AddonProtocol.localHost(host)) addresses.all { it.isLoopbackAddress } else addresses.all(::publicAddress)
                if (addresses.isEmpty() || !allowed) throw java.net.UnknownHostException("Add-ons must use a public HTTPS address, or http on this device.")
            }
        }
        .build() }
    /**
     * For an add-on finding a song's file: some (AerTune) spend up to 8 s on that themselves. Hanging
     * up at 8 s too meant their answer, or their own word on what went wrong, never arrived.
     */
    private val resolveClient by lazy { client.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).build() }
    internal const val RESOLVE_EXTRA_MS = 4_000L
    /** How long one request may take in all: [base], and longer when the add-on has a file to find. */
    internal fun patience(base: Long, resolving: Boolean): Long = if (resolving) base + RESOLVE_EXTRA_MS else base
    val mediaClient by lazy { client.newBuilder().callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(25, TimeUnit.SECONDS).followRedirects(true)
        // The file is asked for with BitChord's User-Agent and, when its server turns that down,
        // once more without it; the answer is kept per server.
        .addInterceptor { chain ->
            val host = chain.request().url.host
            if (host in plainHosts) return@addInterceptor chain.proceed(chain.request())
            val tagged = chain.proceed(chain.request().newBuilder().header("User-Agent", USER_AGENT).build())
            if (tagged.code !in REFUSED) return@addInterceptor tagged
            tagged.close()
            chain.proceed(chain.request()).also { if (it.code !in REFUSED) plainHosts += host }
        }
        // Every hop, redirects included, must stay on a public address.
        .addNetworkInterceptor { chain ->
            AddonProtocol.url(chain.request().url.toString())
            if (!AddonProtocol.redirectAllowed(chain.call().request().url, chain.request().url)) throw IOException("An add-on can't send the app to this device's own services")
            chain.proceed(chain.request())
        }.build() }
    private fun publicAddress(a: InetAddress): Boolean = !a.isAnyLocalAddress && !a.isLoopbackAddress && !a.isLinkLocalAddress && !a.isSiteLocalAddress && !a.isMulticastAddress &&
        !(a.address.size == 16 && (a.address[0].toInt() and 0xfe) == 0xfc) &&
        !(a.address.size == 4 && (a.address[0].toInt() and 255) == 100 && (a.address[1].toInt() and 255) in 64..127)
    /**
     * The app's name, sent only to an add-on whose manifest asked for it ("identifyClient").
     * Every other add-on is asked exactly as before, with nothing that sets NepTune apart.
     */
    val CLIENT: Map<String, String> = mapOf("X-Client" to "NepTune")
    suspend fun text(url: String, headers: Map<String, String> = emptyMap()): String = bytes(url, 2_097_152, headers = headers).toString(Charsets.UTF_8)
    suspend fun bytes(url: String, limit: Int, prefix: Boolean = false, headers: Map<String, String> = emptyMap()): ByteArray {
        val host = AddonProtocol.url(url).host
        // Backoff and device enrollment do not own network slots. Only an
        // actual HTTP transfer competes with other add-ons for this capacity.
        suspend fun once() = waitingOutRateLimits { withAgentFallback(host) { agent -> fetch(url, limit, prefix, agent, headers) } }
        // One silent retry for a transient source failure before anything is
        // shown; rate limits already wait above, and a header probe is cheap
        // to abandon, so neither is retried here.
        return try { once() } catch (e: Failure) {
            val transient = !prefix && (e.status in setOf(502, 503) ||
                e.code in setOf("source_timeout", "source_unavailable", "temporarily_unavailable"))
            if (!transient) throw e
            kotlinx.coroutines.delay(800)
            once()
        }
    }

    /** Whole-file lengths the servers stated while only the start was read, by address asked. */
    private val lengths = object : LinkedHashMap<String, Long>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?) = size > 64
    }

    /** The full length of [url]'s file, as its server stated it when the start was read; null when it didn't. */
    fun lengthOf(url: String): Long? = synchronized(lengths) { lengths[url] }

    private suspend fun fetch(url: String, limit: Int, prefix: Boolean, agent: String?, headers: Map<String, String> = emptyMap()): ByteArray {
        val first = AddonProtocol.url(url)
        val catalogue = !prefix && first.pathSegments.lastOrNull() in setOf("search", "manifest.json")
        val stage = when {
            prefix -> "checking audio header"
            first.pathSegments.lastOrNull() == "manifest.json" -> "loading source manifest"
            first.pathSegments.lastOrNull() == "search" -> "searching catalogue"
            else -> "resolving audio"
        }
        var address = first
        repeat(5) {
            var outgoing = Request.Builder().url(address).header("Accept", if (prefix) "*/*" else "application/json")
                .apply { if (agent != null) header("User-Agent", agent) }
                .apply { if (prefix) header("Range", "bytes=0-${limit - 1}") }
                // Only the add-on that asked is told; a redirect to another server isn't.
                .apply { if (address.host == first.host) headers.forEach { (name, value) -> header(name, value) } }.build()
            if (FirstPartyAddonAuth.protects(address)) {
                reportAddonRequestStage("verifying device with source")
                outgoing = FirstPartyAddonAuth.authorize(outgoing)
            }
            reportAddonRequestStage("waiting for source connection")
            val response = slots.withPermit(address.host, catalogue) {
                reportAddonRequestStage(stage)
                request(outgoing, limit, prefix, resolving = !prefix && !catalogue)
            }
            if (response.redirect != null) {
                address = AddonProtocol.url(address.resolve(response.redirect)?.toString() ?: error("Invalid redirect"))
                if (!AddonProtocol.redirectAllowed(first, address)) throw IOException("An add-on can't send the app to this device's own services")
            }
            else {
                response.total?.let { total -> synchronized(lengths) { lengths[url] = total } }
                return response.bytes
            }
        }
        throw IOException("Too many add-on redirects")
    }

    /** Servers that turned BitChord's User-Agent down and answered without it. */
    private val plainHosts = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** What a server says when it won't serve this client at all, rather than lacking the file or being busy. */
    private val REFUSED = setOf(400, 401, 403, 406, 451)

    /**
     * Asks [host] with BitChord's User-Agent, and, when it refuses that, once more without
     * it (OkHttp's own). Whichever it answers is used for it from then on. A server that
     * refuses both gets the first refusal back.
     */
    internal suspend fun <T> withAgentFallback(host: String, ask: suspend (agent: String?) -> T): T {
        if (host in plainHosts) return ask(null)
        return try { ask(USER_AGENT) } catch (e: Failure) {
            if (e.status !in REFUSED) throw e
            try { ask(null).also { plainHosts += host } } catch (_: Failure) { throw e }
        }
    }

    /**
     * A 429 that asks for a short wait is waited out and asked again, a couple of times,
     * as BitChord does: a busy add-on delays an answer rather than failing it. A longer
     * wait goes back to the caller, which holds the add-on for that song.
     */
    internal suspend fun <T> waitingOutRateLimits(ask: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try { return ask() } catch (e: Failure) {
                if (e.status != 429 || attempt >= com.opentune.data.config.RemoteConfig.current.retries) throw e
                val wait = if (e.retryAfterSeconds > 0) e.retryAfterSeconds * 1_000 else RATE_BACKOFF_MS shl attempt
                if (wait > RATE_WAIT_CAP_MS) throw e
                reportAddonRequestStage(com.opentune.i18n.Tr.f("rate limited; retry in {0}s", (wait + 999) / 1_000))
                kotlinx.coroutines.delay(wait)
                attempt++
            }
        }
    }
    private const val RATE_BACKOFF_MS = 500L
    private const val RATE_WAIT_CAP_MS = 8_000L
    /** [total]: the whole file's length, for a read of its start, where the server says it. */
    private data class Reply(val bytes: ByteArray, val redirect: String? = null, val total: Long? = null)
    private suspend fun request(request: Request, limit: Int, prefix: Boolean, resolving: Boolean): Reply = suspendCancellableCoroutine { continuation ->
        val call = (if (resolving) resolveClient else client).newCall(request).apply {
            timeout().timeout(patience(com.opentune.data.config.RemoteConfig.current.timeoutMs, resolving), TimeUnit.MILLISECONDS)
        }
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
            override fun onResponse(call: Call, response: Response) {
                try {
                    val result = response.use {
                        if (it.isRedirect) Reply(byteArrayOf(), it.header("Location") ?: throw IOException("Invalid redirect"))
                        else {
                            if (!it.isSuccessful) {
                                val paused = it.header("X-OpenTune-Paused") == "1"
                                // A refusal may carry {"code","error"}: keep both,
                                // bounded, so the pipeline can speak human words
                                // keyed by the stable code instead of a status.
                                val refusal = runCatching {
                                    JSONObject(it.peekBody(2_048).string())
                                }.getOrNull()
                                throw Failure(
                                    it.code,
                                    it.header("Retry-After")?.toLongOrNull()?.coerceIn(0, if (paused) 86_400 else 600) ?: 0,
                                    paused,
                                    refusal?.optString("code")?.takeIf { c -> c.isNotBlank() && c.length <= 64 },
                                    refusal?.optString("error")?.takeIf { m -> m.isNotBlank() }?.take(240),
                                )
                            }
                            val source = it.body?.source() ?: throw IOException("Empty add-on response")
                            source.request(limit.toLong() + if (prefix) 0 else 1)
                            if (!prefix && source.buffer.size > limit) throw IOException("Add-on response too large")
                            val total = if (!prefix) null
                                else if (it.code == 206) it.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                                else it.body?.contentLength()?.takeIf { length -> length > 0 }
                            Reply(source.readByteArray(minOf(limit.toLong(), source.buffer.size)), total = total)
                        }
                    }
                    continuation.resume(result)
                } catch (e: Exception) { continuation.resumeWithException(e) }
            }
        })
    }
}
