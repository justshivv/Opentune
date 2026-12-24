package com.opentune.data.innertube.potoken

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.MainThread
import androidx.collection.ArrayMap
import com.opentune.data.Http
import com.opentune.core.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers.Companion.toHeaders
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import com.opentune.data.TrackLog
import java.time.Instant
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.Continuation
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class PoTokenWebView private constructor(
    context: Context,
    // to be used exactly once only during initialization!
    private val continuation: Continuation<PoTokenWebView>,
) : PoTokenMinter() {
    private val webView = WebView(context)
    private val scope = MainScope()

    // Guards the single-shot init continuation: initialization errors can arrive from several
    // paths (JS console "Uncaught", botguard request failure, renderer-gone) and a second resume
    // on a plain Continuation throws IllegalStateException.
    private val initResumed = AtomicBoolean(false)

    /** Set before this instance closes itself because it broke; unset when its owner closes it. */
    @Volatile
    private var broke = false

    // Atomic: close() is reached from Main, Default (PoTokenGenerator) and the JavaBridge thread.
    private val closedFlag = AtomicBoolean(false)
    private val closed: Boolean get() = closedFlag.get()

    /**
     * Set when the renderer died, the whole instance stayed silent for [GENERATE_TIMEOUT_MS] (whether
     * or not its caller was still waiting), or the instance was closed. The render-gone callback
     * isn't delivered reliably enough on its own; callers check this to recreate immediately.
     */
    @Volatile
    override var isDead: Boolean = false
        private set
    private val poTokenContinuations =
        Collections.synchronizedMap(ArrayMap<String, Continuation<String>>())
    // Makes each generatePoToken call's continuation key unique (see generatePoToken).
    private val requestCounter = java.util.concurrent.atomic.AtomicLong()
    private val exceptionHandler = CoroutineExceptionHandler { _, t ->
        onInitializationErrorCloseAndCancel(t)
    }
    private lateinit var expirationInstant: Instant

    //region Initialization
    init {
        val webViewSettings = webView.settings
        //noinspection SetJavaScriptEnabled we want to use JavaScript!
        webViewSettings.javaScriptEnabled = true
        webViewSettings.userAgentString = USER_AGENT
        webViewSettings.blockNetworkLoads = true // the WebView does not need internet access

        // so that we can run async functions and get back the result
        webView.addJavascriptInterface(this, JS_INTERFACE)

        webView.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                val msg = m.message()
                // Log all console messages for debugging
                when (m.messageLevel()) {
                    ConsoleMessage.MessageLevel.ERROR -> TrackLog.e(TAG, "JS: $msg")
                    ConsoleMessage.MessageLevel.WARNING -> TrackLog.w(TAG, "JS: $msg")
                    else -> TrackLog.d(TAG, "JS: $msg")
                }

                if (msg.contains("Uncaught")) {
                    val fmt = "\"$msg\", source: ${m.sourceId()} (${m.lineNumber()})"
                    if (initResumed.get()) {
                        // Post-init: our static HTML already executed fine, so an uncaught error
                        // here comes from Google's remotely-served botguard/minter JS — transient,
                        // NOT a BadWebViewException, which would permanently disable poTokens for
                        // the session in PoTokenGenerator (same rationale as onRenderProcessGone).
                        TrackLog.e(TAG, "Uncaught JavaScript error after initialization")
                        isDead = true
                        broke = true
                        val exception = PoTokenException(fmt)
                        // Fail the waiting calls with this error before close() fails them generically.
                        popAllPoTokenContinuations().forEach { (_, cont) ->
                            runCatching { cont.resumeWithException(exception) }
                        }
                        close()
                    } else {
                        val exception = BadWebViewException(fmt)
                        TrackLog.e(TAG, "This WebView implementation is unavailable")

                        popAllPoTokenContinuations().forEach { (_, cont) ->
                            runCatching { cont.resumeWithException(exception) }
                        }
                        onInitializationErrorCloseAndCancel(exception)
                    }
                }
                return super.onConsoleMessage(m)
            }
        }

        webView.webViewClient = object : WebViewClient() {
            // On providers that don't deliver this callback, the withTimeout nets in
            // getNewPoTokenGenerator()/generatePoToken() carry the recovery.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                val didCrash = runCatching { detail.didCrash() }.getOrNull()
                TrackLog.e(TAG, "PoToken WebView render process gone (didCrash=$didCrash)")
                isDead = true
                broke = true
                // Transient (OOM kill under memory pressure), NOT a BadWebViewException — that
                // would permanently disable poTokens for the session in PoTokenGenerator.
                val exception = PoTokenException("WebView render process gone (didCrash=$didCrash)")
                popAllPoTokenContinuations().forEach { (_, cont) ->
                    runCatching { cont.resumeWithException(exception) }
                }
                onInitializationErrorCloseAndCancel(exception)
                // Consume the event so the framework doesn't kill the app process.
                return true
            }
        }
    }

    /**
     * Must be called right after instantiating [PoTokenWebView] to perform the actual
     * initialization. This will asynchronously go through all the steps needed to load BotGuard,
     * run it, and obtain an `integrityToken`.
     */
    private fun loadHtmlAndObtainBotguard() {
        TrackLog.d(TAG, "loadHtmlAndObtainBotguard() called")

        scope.launch(exceptionHandler) {
            val html = withContext(Dispatchers.IO) {
                webView.context.assets.open("po_token.html").bufferedReader().use { it.readText() }
            }

            // calls downloadAndRunBotguard() when the page has finished loading
            val data = html.replaceFirst("</script>", "\n$JS_INTERFACE.downloadAndRunBotguard()</script>")
            webView.loadDataWithBaseURL("https://www.youtube.com", data, "text/html", "utf-8", null)
        }
    }

    /**
     * Called during initialization by the JavaScript snippet appended to the HTML page content in
     * [loadHtmlAndObtainBotguard] after the WebView content has been loaded.
     */
    @JavascriptInterface
    fun downloadAndRunBotguard() {
        TrackLog.d(TAG, "downloadAndRunBotguard() called")

        makeBotguardServiceRequest(
            "https://www.youtube.com/api/jnn/v1/Create",
            "[ \"$REQUEST_KEY\" ]",
        ) { responseBody ->
            val parsedChallengeData = parseChallengeData(responseBody)
            webView.evaluateJavascript(
                """try {
                    data = $parsedChallengeData
                    runBotGuard(data).then(function (result) {
                        this.webPoSignalOutput = result.webPoSignalOutput
                        $JS_INTERFACE.onRunBotguardResult(result.botguardResponse)
                    }, function (error) {
                        $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                    })
                } catch (error) {
                    $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                }""",
                null
            )
        }
    }

    /**
     * Called during initialization by the JavaScript snippets from either
     * [downloadAndRunBotguard] or [onRunBotguardResult].
     */
    @JavascriptInterface
    fun onJsInitializationError(error: String) {
        if (BuildConfig.DEBUG) {
            TrackLog.e(TAG, "PO-token JavaScript initialization failed")
        }
        onInitializationErrorCloseAndCancel(buildExceptionForJsError(error))
    }

    /**
     * Called during initialization by the JavaScript snippet from [downloadAndRunBotguard] after
     * obtaining the BotGuard execution output [botguardResponse].
     */
    @JavascriptInterface
    fun onRunBotguardResult(botguardResponse: String) {
        TrackLog.d(TAG, "botguardResponse: $botguardResponse")
        makeBotguardServiceRequest(
            "https://www.youtube.com/api/jnn/v1/GenerateIT",
            "[ \"$REQUEST_KEY\", \"$botguardResponse\" ]",
        ) { responseBody ->
            TrackLog.d(TAG, "GenerateIT response received")
            try {
                val (integrityToken, expirationTimeInSeconds) = parseIntegrityTokenData(responseBody)
                TrackLog.d(TAG, "Parsed integrity token; expires in $expirationTimeInSeconds sec")

                // Margin scaled to the token's life (see integrityTokenMarginSeconds): a token Google
                // issues for less than the full margin would otherwise count as expired at birth.
                expirationInstant = Instant.now().plusSeconds(expirationTimeInSeconds)
                    .minusSeconds(integrityTokenMarginSeconds(expirationTimeInSeconds))

                // Store integrityToken and create the minter callback ONCE
                // NOTE: createPoTokenMinter is now async, so we use .then()
                TrackLog.d(TAG, "Evaluating createPoTokenMinter JavaScript...")
                webView.evaluateJavascript(
                    """try {
                        console.log('[JS] Setting integrityToken and calling createPoTokenMinter...');
                        this.integrityToken = $integrityToken
                        console.log('[JS] integrityToken set, now calling createPoTokenMinter...');
                        createPoTokenMinter(webPoSignalOutput, integrityToken).then(function() {
                            console.log('[JS] createPoTokenMinter .then() resolved!');
                            $JS_INTERFACE.onMinterCreated()
                        }).catch(function(error) {
                            console.log('[JS] createPoTokenMinter .catch() error: ' + error);
                            $JS_INTERFACE.onJsInitializationError(error + "\n" + (error.stack || ''))
                        })
                    } catch (error) {
                        console.log('[JS] createPoTokenMinter SYNC error: ' + error);
                        $JS_INTERFACE.onJsInitializationError(error + "\n" + error.stack)
                    }""",
                    null
                )
            } catch (e: Exception) {
                TrackLog.e(TAG, "Failed to parse integrity token data type=${e::class.simpleName ?: "unknown"}")
                onInitializationErrorCloseAndCancel(PoTokenException("parseIntegrityTokenData failed: ${e.message}"))
            }
        }
    }
    /**
     * Called during initialization after the poToken minter has been created successfully.
     */
    @JavascriptInterface
    fun onMinterCreated() {
        TrackLog.d(TAG, "poToken minter created successfully, initialization complete")
        if (initResumed.compareAndSet(false, true)) {
            continuation.resume(this)
        }
    }
    //endregion

    //region Obtaining poTokens
    override suspend fun generatePoToken(identifier: String): String {
        // Fail fast (no fixed timeout wait): PoTokenGenerator's retry path recreates the WebView.
        // Closed by its owner: the same "taken away" error a mint already waiting would get.
        if (closed) throw closedError()
        if (isDead) throw PoTokenException("PoToken WebView is dead — instance must be recreated")
        // Continuations are keyed by a per-call unique key, not the raw identifier: concurrent
        // calls for the same videoId (player + prefetch/download) would otherwise silently
        // overwrite each other's continuation and orphan one caller into the timeout.
        val requestKey = "$identifier#${requestCounter.incrementAndGet()}"
        val answersAtStart = answerCount
        val startedAt = System.nanoTime()
        // withTimeoutOrNull, not withTimeout + catch: a caller's own (shorter) timeout must pass
        // through as the cancellation it is, not be taken for this one and kill a live renderer.
        val token = try {
            withTimeoutOrNull(GENERATE_TIMEOUT_MS) {
                generatePoTokenInternal(identifier, requestKey)
            }
        } catch (e: CancellationException) {
            // The caller left. At the original deadline check for progress on any request.
            val leftMs = GENERATE_TIMEOUT_MS - (System.nanoTime() - startedAt) / 1_000_000
            watchForAnswer(requestKey, leftMs, answersAtStart)
            throw e
        }
        if (token == null) {
            // Remove this request even when the instance is still serving other callers.
            popPoTokenContinuation(requestKey)
            if (!retireIfSilent(answersAtStart)) throw AnswerTimeout()
            TrackLog.e(TAG, "PO-token generation timed out after ${GENERATE_TIMEOUT_MS}ms")
            // Closed, as watchForAnswer does: marks it dead and fails the other calls minting with
            // it, so they retry at once instead of each waiting out its own limit.
            broke = true
            close()
            throw PoTokenException("poToken generation timed out after ${GENERATE_TIMEOUT_MS}ms")
        }
        return token
    }

    /** Retire only if the request and the entire instance stayed silent for the remaining time. */
    private fun watchForAnswer(requestKey: String, afterMs: Long, answersAtStart: Long) {
        scope.launch {
            delay(afterMs.coerceAtLeast(0))
            if (popPoTokenContinuation(requestKey) != null && retireIfSilent(answersAtStart)) {
                TrackLog.e(TAG, "PO-token request unanswered after ${GENERATE_TIMEOUT_MS}ms; renderer taken for hung")
                broke = true
                close()
            }
        }
    }

    private suspend fun generatePoTokenInternal(identifier: String, requestKey: String): String {
        return withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                TrackLog.d(TAG, "PO-token generation requested")
                addPoTokenEmitter(requestKey, cont)
                // close() may have run (on another thread) since generatePoToken's check, after its
                // sweep of waiting calls: this one would then never be answered.
                if (closed) {
                    popPoTokenContinuation(requestKey)?.resumeWithException(closedError())
                    return@suspendCancellableCoroutine
                }
                // The IIFE keeps requestKey/u8Identifier lexically captured per call: bare globals
                // here would let a concurrent call reassign them before this call's promise
                // resolves, delivering this token to the other call's continuation.
                webView.evaluateJavascript(
                    """(function() {
                        var requestKey = "$requestKey"
                        try {
                            var u8Identifier = ${stringToU8(identifier)}
                            obtainPoToken(u8Identifier).then(function(poTokenU8) {
                                $JS_INTERFACE.onObtainPoTokenResult(requestKey, poTokenU8.join(","))
                            }).catch(function(error) {
                                $JS_INTERFACE.onObtainPoTokenError(requestKey, error + "\n" + (error.stack || ''))
                            })
                        } catch (error) {
                            $JS_INTERFACE.onObtainPoTokenError(requestKey, error + "\n" + error.stack)
                        }
                    })()""",
                    null
                )
            }
        }
    }

    /**
     * Called by the JavaScript snippet from [generatePoToken] when an error occurs in calling the
     * JavaScript `obtainPoToken()` function.
     */
    @JavascriptInterface
    fun onObtainPoTokenError(requestKey: String, error: String) {
        if (BuildConfig.DEBUG) {
            TrackLog.e(TAG, "PO-token JavaScript callback failed")
        }
        // Always transient here: the minter was already created successfully, so even a
        // "SyntaxError" comes from Google's challenge/program data, not a broken WebView engine —
        // buildExceptionForJsError's BadWebViewException mapping would permanently disable
        // poTokens for the session in PoTokenGenerator.
        popPoTokenContinuation(requestKey)?.let { waiting ->
            // An error is an answer too: the renderer is alive.
            answered()
            waiting.resumeWithException(PoTokenException(error))
        }
    }

    /**
     * Called by the JavaScript snippet from [generatePoToken] with the per-call request key and the
     * result of the JavaScript `obtainPoToken()` function.
     */
    @JavascriptInterface
    fun onObtainPoTokenResult(requestKey: String, poTokenU8: String) {
        TrackLog.d(TAG, "Encoded PO-token result received")
        val poToken = try {
            u8ToBase64(poTokenU8)
        } catch (t: Throwable) {
            popPoTokenContinuation(requestKey)?.let { waiting ->
                answered()
                waiting.resumeWithException(t)
            }
            return
        }

        TrackLog.d(TAG, "PO token decoded")
        popPoTokenContinuation(requestKey)?.let { waiting ->
            // The callback also proves progress when the original caller has already left.
            answered()
            waiting.resume(poToken)
        }
    }

    override val isExpired: Boolean
        get() = Instant.now().isAfter(expirationInstant)
    //endregion

    //region Handling multiple emitters
    private fun addPoTokenEmitter(identifier: String, continuation: Continuation<String>) {
        poTokenContinuations[identifier] = continuation
    }

    private fun popPoTokenContinuation(identifier: String): Continuation<String>? {
        return poTokenContinuations.remove(identifier)
    }

    private fun popAllPoTokenContinuations(): Map<String, Continuation<String>> =
        // One atomic copy-and-clear: callers run on Main, Default and the JavaBridge thread, and a
        // synchronizedMap's iteration (toMap) is only safe under its own lock.
        synchronized(poTokenContinuations) {
            poTokenContinuations.toMap().also { poTokenContinuations.clear() }
        }
    //endregion

    //region Utils
    private fun makeBotguardServiceRequest(
        url: String,
        data: String,
        handleResponseBody: (String) -> Unit,
    ) {
        scope.launch(exceptionHandler) {
            val requestBuilder = okhttp3.Request.Builder()
                .post(data.toRequestBody())
                .headers(mapOf(
                    "User-Agent" to USER_AGENT,
                    "Accept" to "application/json",
                    "Content-Type" to "application/json+protobuf",
                    "x-goog-api-key" to GOOGLE_API_KEY,
                    "x-user-agent" to "grpc-web-javascript/0.1",
                ).toHeaders())
                .url(url)
            // .use{} so the response is closed on the non-200 path too (an unread body would
            // otherwise strand its connection).
            val (httpCode, body) = withContext(Dispatchers.IO) {
                httpClient.newCall(requestBuilder.build()).execute().use { response ->
                    response.code to if (response.code == 200) response.body?.string() else null
                }
            }
            // Treat an empty 200 body as a failure too: handleResponseBody would otherwise pass
            // "" to parseChallengeData/parseIntegrityTokenData and fail later with a murkier error.
            if (body.isNullOrEmpty()) {
                onInitializationErrorCloseAndCancel(PoTokenException("Invalid botguard response (code=$httpCode, empty body)"))
            } else {
                handleResponseBody(body)
            }
        }
    }

    private fun onInitializationErrorCloseAndCancel(error: Throwable) {
        broke = true
        close()
        if (initResumed.compareAndSet(false, true)) {
            // The continuation may have been cancelled by the init timeout.
            runCatching { continuation.resumeWithException(error) }
        }
    }

    /**
     * The error for a call that finds this instance closed: "closed by its owner" only when it
     * didn't break first (renderer gone, hung, script error), as a broken one is a real failure.
     */
    private fun closedError(): PoTokenException =
        if (broke) PoTokenException("PoToken WebView broke and was closed") else PoTokenWebViewClosedException()

    override fun close() {
        if (!closedFlag.compareAndSet(false, true)) return
        // A closed instance can't mint: PoTokenGenerator recreates on isDead, not on a failed mint.
        isDead = true

        scope.cancel()
        // Calls still minting with this instance would otherwise wait out their callers' timeouts;
        // failed now, they take PoTokenGenerator's retry path at once.
        val error = closedError()
        popAllPoTokenContinuations().forEach { (_, cont) -> runCatching { cont.resumeWithException(error) } }

        // WebView methods must run on the thread that created the WebView (main), but some
        // callers arrive on the JavaBridge thread (onJsInitializationError) — post the teardown
        // there instead of letting it throw and leak the instance.
        if (Looper.myLooper() == Looper.getMainLooper()) {
            destroyWebView()
        } else {
            Handler(Looper.getMainLooper()).post { destroyWebView() }
        }
    }

    @MainThread
    private fun destroyWebView() {
        // After a render-process crash some WebView methods can throw — never let teardown crash.
        runCatching {
            webView.clearHistory()
            webView.clearCache(true)

            webView.loadUrl("about:blank")

            webView.onPause()
            webView.removeAllViews()
            webView.destroy()
        }.onFailure { TrackLog.w(TAG, "PO-token WebView teardown failed type=${it::class.simpleName ?: "unknown"}") }
    }
    //endregion

    companion object {
        private const val TAG = "PoTokenWebView"
        private const val GOOGLE_API_KEY = "AIzaSyDyT5W0Jh49F30Pqqtyfdf7pDLFKLJoAnw"
        private const val REQUEST_KEY = "O43z0dpjhgX20SCx4KAo"
        private const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.3"
        private const val JS_INTERFACE = "PoTokenWebView"

        // Init does network round-trips (botguard Create/GenerateIT) + JS execution; a WebView
        // that hasn't finished after this long has a dead/wedged renderer or dead network.
        private const val INIT_TIMEOUT_MS = 45_000L

        // A live renderer mints a poToken in well under a second.
        private const val GENERATE_TIMEOUT_MS = 15_000L

        private val httpClient: OkHttpClient get() = Http.client

        suspend fun getNewPoTokenGenerator(context: Context): PoTokenWebView {
            var created: PoTokenWebView? = null
            // withTimeoutOrNull, not withTimeout + catch: a caller's own (shorter) timeout must
            // pass through as a cancellation, not be logged and rethrown as this one.
            val ready = try {
                withTimeoutOrNull(INIT_TIMEOUT_MS) {
                    withContext(Dispatchers.Main) {
                        suspendCancellableCoroutine<PoTokenWebView> { cont ->
                            val potWv = PoTokenWebView(context, cont)
                            created = potWv
                            potWv.loadHtmlAndObtainBotguard()
                        }
                    }
                }
            } catch (e: CancellationException) {
                // Caller cancelled — don't leak the half-initialized WebView.
                closeQuietly(created)
                throw e
            }
            if (ready == null) {
                TrackLog.e(TAG, "PoTokenWebView init timed out after ${INIT_TIMEOUT_MS}ms")
                closeQuietly(created)
                throw PoTokenException("PoTokenWebView init timed out after ${INIT_TIMEOUT_MS}ms")
            }
            return ready
        }

        private suspend fun closeQuietly(potWv: PoTokenWebView?) {
            if (potWv == null) return
            withContext(NonCancellable + Dispatchers.Main) {
                // Mark init resumed so a late JS/network callback can't resume a cancelled
                // continuation.
                potWv.initResumed.set(true)
                potWv.close()
            }
        }
    }
}
