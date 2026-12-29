package com.opentune.data

import android.util.Log
import okhttp3.Call
import okhttp3.Connection
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * One OkHttp client for the whole app.
 *
 * This matters: googlevideo binds a stream URL to the connection context of
 * the `player` request that minted it. If Innertube and ExoPlayer used
 * separate HTTP stacks they could resolve to different addresses (v4 vs v6)
 * and the media fetch would come back 403. Sharing the client keeps DNS,
 * address family and connection pooling identical for both.
 *
 * That sharing has a cost the defaults don't budget for. Every request the
 * app makes — [Innertube]'s player/browse calls, NewPipe's own signature and
 * `next`-endpoint fetches, [ChunkedDataSource][com.opentune.playback.ChunkedDataSource]
 * and [AudioCache][com.opentune.playback.AudioCache]'s multi-megabyte
 * chunk downloads, and every [StreamResolver] probe — funnels through this
 * one client, and OkHttp's stock [Dispatcher] allows only 5 requests in
 * flight to a single host at a time. A track streaming while its successor
 * pre-caches is two or three of those requests already; a resolve running
 * alongside them queues behind whichever is occupying the rest — invisibly,
 * since a request stuck in OkHttp's queue and a slow server both just look
 * like a request that took several extra seconds. Sized well past anything
 * this app actually drives concurrently, so the queue is never the reason a
 * request was slow.
 */
object Http {

    // ---- Temporary data-usage instrumentation --------------------------
    //
    // Added to answer, with real numbers instead of code-reading, which of
    // this app's network callers actually account for the reported data
    // usage (issue #48): every request funnels through this one client, so
    // a network interceptor here sees every byte the app receives,
    // regardless of which subsystem asked for it. Categorised by host —
    // googlevideo.com is YouTube's own audio bytes (and StreamResolver's
    // probes, distinguishable by their small actual read against a 2MB
    // Range ask), a canvas provider's CDN is motion artwork, youtube.com /
    // youtubei is API/extraction traffic. Grep logcat for "BCDataUsage"
    // during a play session; each line is one response with its actual
    // transferred bytes and the running total for its host.
    //
    // Left in place rather than deleted — the investigation this served is
    // not the last one this app will need — but off by default: flip to
    // true only while actively measuring. Wrapping every response body in a
    // counting source and writing a log line per request is not free, and
    // paying that on every install for a question already answered is the
    // wrong trade.
    private const val USAGE_LOGGING_ENABLED = false
    private const val USAGE_TAG = "BCDataUsage"
    private val usageTotals = ConcurrentHashMap<String, AtomicLong>()

    private class CountingSource(source: Source, private val onClose: (Long) -> Unit) :
        ForwardingSource(source) {
        private var bytes = 0L
        override fun read(sink: Buffer, byteCount: Long): Long {
            val read = super.read(sink, byteCount)
            if (read > 0) bytes += read
            return read
        }
        override fun close() {
            super.close()
            onClose(bytes)
        }
    }

    private class CountedBody(
        private val delegate: ResponseBody,
        private val counted: BufferedSource,
    ) : ResponseBody() {
        override fun contentType() = delegate.contentType()
        override fun contentLength() = delegate.contentLength()
        override fun source() = counted
    }

    private val usageInterceptor = okhttp3.Interceptor { chain ->
        val request = chain.request()
        val response = chain.proceed(request)
        val body = response.body
        if (body == null) {
            response
        } else {
            val host = request.url.host
            val range = request.header("Range")
            val counting = CountingSource(body.source()) { bytes ->
                val total = usageTotals.computeIfAbsent(host) { AtomicLong() }.addAndGet(bytes)
                Log.d(
                    USAGE_TAG,
                    "$host ${request.method} ${request.url.encodedPath} " +
                        "range=$range status=${response.code} bytes=$bytes total[$host]=$total",
                )
            }.buffer()
            response.newBuilder().body(CountedBody(body, counting)).build()
        }
    }
    // ---- End temporary instrumentation ----------------------------------

    /**
     * Wikimedia (artist signatures, some artist photos) answers 403 to a
     * generic client: its policy asks every client to name itself and say
     * where to reach whoever runs it. Only its hosts are given this name; every
     * other request keeps the headers its caller set, YouTube's above all.
     */
    private val WIKIMEDIA_AGENT = "NepTune (https://github.com/justshivv/opentune) okhttp/${okhttp3.OkHttp.VERSION}"
    private val namedForWikimedia = okhttp3.Interceptor { chain ->
        val request = chain.request()
        val host = request.url.host
        val wikimedia = host == "wikimedia.org" || host.endsWith(".wikimedia.org") || host.endsWith(".wikipedia.org")
        if (wikimedia && request.header("User-Agent") == null) {
            chain.proceed(request.newBuilder().header("User-Agent", WIKIMEDIA_AGENT).build())
        } else {
            chain.proceed(request)
        }
    }

    /**
     * A connection can go silent without closing: the network under it changed, or a router forgot
     * it. OkHttp goes on using one for a second after a request on it timed out, and what comes
     * next (the player's retry, the next client asked for a stream) comes at once and waits in
     * vain too. So a request to YouTube that timed out on an open connection closes all that are
     * idle, its own among them by then. Not one to another server: those are often just slow.
     * One the app cancelled says nothing here: a ceiling of the app's own needs a read timeout
     * under it (see [impatient]).
     */
    private class DropSilent : EventListener() {
        @Volatile private var connected = false
        override fun connectionAcquired(call: Call, connection: Connection) { connected = true }
        override fun callFailed(call: Call, ioe: IOException) {
            if (connected && ioe is SocketTimeoutException && YOUTUBE.containsMatchIn(call.request().url.host)) client.connectionPool.evictAll()
        }
    }

    private val YOUTUBE = Regex("""(^|\.)(youtube|googlevideo|youtubei\.googleapis)\.com$""")

    /** [client] that takes [silenceMs] without a byte for a timeout on the addresses that are [short]. Same connections. */
    internal fun impatient(client: OkHttpClient, silenceMs: Int, short: (HttpUrl) -> Boolean): OkHttpClient = client.newBuilder()
        .addInterceptor { chain ->
            (if (short(chain.request().url)) chain.withReadTimeout(silenceMs, TimeUnit.MILLISECONDS) else chain).proceed(chain.request())
        }
        .build()

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
        .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
        .addInterceptor(namedForWikimedia)
        .eventListenerFactory { DropSilent() }
        .apply { if (USAGE_LOGGING_ENABLED) addNetworkInterceptor(usageInterceptor) }
        .build()
}
