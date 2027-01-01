package com.opentune.data.innertube.potoken

import android.content.Context
import android.webkit.CookieManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.opentune.data.TrackLog
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PoTokenGenerator internal constructor(
    checkWebView: () -> Boolean,
    private val createMinter: suspend () -> PoTokenMinter,
    private val timeoutMs: Long,
    // WebView calls belong on the main thread; tests run without one.
    private val mainDispatcher: CoroutineDispatcher,
    /** Counts the time the phone sleeps too: a WebView gets old meanwhile. */
    private val clockNs: () -> Long = android.os.SystemClock::elapsedRealtimeNanos,
    /** Leaves the time asleep out: a WebView can't answer then, so silence says nothing. */
    private val awakeNs: () -> Long = System::nanoTime,
) {
    constructor(context: Context) : this(
        checkWebView = { runCatching { CookieManager.getInstance() }.isSuccess },
        createMinter = webViews(context.applicationContext),
        timeoutMs = POTOKEN_TIMEOUT_MS,
        mainDispatcher = Dispatchers.Main,
    )

    private val TAG = "PoTokenGenerator"

    private val webViewSupported by lazy(checkWebView)
    @Volatile // also set from a set-up running in initScope
    private var webViewBadImpl = false // whether the system has a bad WebView implementation

    private val webPoTokenGenLock = Mutex()
    private var webPoTokenSessionId: String? = null
    private var webPoTokenStreamingPot: String? = null
    @Volatile // also read without the lock, by a call deciding whether its WebView was taken away
    private var webPoTokenGenerator: PoTokenMinter? = null

    /** When the stored WebView's set-up finished ([clockNs]). Guarded by [webPoTokenGenLock]. */
    private var committedSetUpAt = 0L

    /** The last WebView to give a player token: one that isn't new, so may be taken for hung. */
    @Volatile
    private var provenMinter: PoTokenMinter? = null

    /**
     * A WebView being set up, in [initScope] rather than the caller's: on a slow phone the set-up
     * can outlast the caller's [timeoutMs], and cancelling it then (as the caller's timeout did)
     * meant every cold play waited out [timeoutMs] and started from scratch, so no token ever
     * arrived. Left running (bounded by its own limits: 45 s init plus 15 s for the streaming
     * token), it is ready for the next play.
     * [minter] holds the WebView from the moment it exists until a caller takes it or the
     * set-up is dropped, so whichever comes last closes it and none is leaked.
     */
    private class Startup(val sessionId: String, val startedAt: Long) {
        val minter = AtomicReference<PoTokenMinter?>(null)
        lateinit var streamingPot: Deferred<String>

        /** When it finished ([clockNs]), or 0 while it runs or if it failed. */
        @Volatile var finishedAt = 0L
    }

    /** A call standing down on purpose; it returns null like a timeout rather than failing. */
    private class GaveUp(message: String) : Exception(message)

    /** What one call is doing, so its timeout handling touches only its own WebView. */
    private inner class Attempt {
        val startedAt = clockNs()
        /** [closes] when the call began: a call close() cut short doesn't retry. */
        val closesAtStart = closes.get()
        @Volatile var minter: PoTokenMinter? = null
        /** When [minter]'s set-up finished ([clockNs]). */
        @Volatile var minterSetUpAt = 0L
        /** When the set-up this call last took finished. */
        @Volatile var takenSetUpAt = 0L
        @Volatile var mintStartedAt = 0L
        /** The same by [awakeNs]. */
        @Volatile var mintStartedAwake = 0L
        /** Whether this call waited for [minter]'s set-up: new, however long the phone slept since. */
        @Volatile var waitedForMinter = false
        @Volatile var answersAtStart = 0L
        @Volatile var waitingForSetUp = false
    }

    /** Changed under [webPoTokenGenLock]; volatile for [hasReadySetUp], which reads it without. */
    @Volatile
    private var pending: Startup? = null

    /** How long an unanswered mint is given before a timed-out call takes its renderer for hung. */
    private val mintHangMs = minOf(MINT_HANG_MS, timeoutMs / 2)

    /** For tests: whether a set-up has finished and sits ready for the next call. */
    @androidx.annotation.VisibleForTesting
    internal fun hasReadySetUp(): Boolean = pending?.streamingPot?.let { it.isCompleted && !it.isCancelled } == true

    /** BadWebViewExceptions seen by set-ups; the second turns tokens off. */
    private val backgroundBadWebViews = AtomicInteger()

    /** How many times [close] has run. */
    private val closes = AtomicInteger()
    // The handler: nothing launched here (set-ups, clean-ups) may take the app down with it.
    private val initScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, t -> TrackLog.e(TAG, "PoToken background work failed type=${t::class.simpleName ?: "unknown"}") },
    )

    suspend fun getWebClientPoToken(videoId: String, sessionId: String): PoTokenResult? {
        TrackLog.d(TAG, "WebView state: supported=$webViewSupported, badImpl=$webViewBadImpl")
        if (!webViewSupported || webViewBadImpl) {
            TrackLog.d(TAG, "WebView not available: supported=$webViewSupported, badImpl=$webViewBadImpl")
            return null
        }

        val attempt = Attempt()
        return try {
            // withTimeoutOrNull: null is this limit; an enclosing caller's own timeout passes
            // through as the cancellation it is.
            withTimeoutOrNull(timeoutMs) {
                getWebClientPoToken(videoId, sessionId, failed = null, attempt)
            } ?: run {
                // The WebView's sandboxed process can be culled by the OS (storage pressure, low
                // memory, etc.) which leaves the PoToken WebView call hung indefinitely. Cap it so
                // playerResponseForPlayback can fall through to non-PoToken fallback clients (e.g.
                // ANDROID_VR) instead of blocking the entire playback path.
                TrackLog.w(
                    TAG,
                    "poToken generation timed out after ${timeoutMs}ms; proceeding without PoToken" +
                        if (attempt.waitingForSetUp) " (WebView still being set up; kept for the next play)" else "",
                )
                // Closed here only if all of these hold, else it is kept:
                // - it is the WebView this call was minting with (a set-up it was waiting for is
                //   kept for the next play);
                // - that WebView isn't new: it has given a player token, or its set-up finished
                //   [NEW_FOR_TIMEOUTS] limits or more before this mint (one that sat ready), and this
                //   call didn't wait for it (the phone may have slept in between). A new
                //   one's first mint on a busy slow phone can be slow, and PoTokenWebView's own
                //   15 s watch still closes it if it really hung;
                // - it has had at least [mintHangMs] awake, and no other request was answered (with a
                //   token or an error) in that time.
                // Cleaned up off this call, so the fallback isn't held up behind the lock.
                attempt.minter?.takeIf { minter ->
                    val notNew = minter === provenMinter ||
                        !attempt.waitedForMinter && attempt.mintStartedAt - attempt.minterSetUpAt >= NEW_FOR_TIMEOUTS * timeoutMs * 1_000_000
                    notNew && minter.answerCount == attempt.answersAtStart &&
                        awakeNs() - attempt.mintStartedAwake >= mintHangMs * 1_000_000
                }
                    ?.let { hung -> initScope.launch { closeIfCurrent(hung, attempt.answersAtStart) } }
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: GaveUp) {
            // Stood down on purpose (closed, or another session's WebView): no token this time,
            // and the caller falls back as it does on a timeout.
            TrackLog.w(TAG, "No PoToken this time: ${e.message}")
            null
        } catch (e: BadWebViewException) {
            TrackLog.e(TAG, "Could not obtain PO token because WebView is unavailable")
            webViewBadImpl = true
            null
        } catch (e: Exception) {
            TrackLog.e(TAG, "PO token generation failed type=${e::class.simpleName ?: "unknown"}")
            throw e
        }
    }

    suspend fun close() {
        closes.incrementAndGet() // first: calls whose WebView this closes must not start a new one by retrying
        provenMinter = null
        webPoTokenGenLock.withLock {
            val old = webPoTokenGenerator
            clearCommitted()
            dropPending()
            old?.let { closeQuietly(it) }
        }
    }

    private suspend fun closeIfCurrent(minter: PoTokenMinter, answersAtStart: Long) {
        webPoTokenGenLock.withLock {
            if (webPoTokenGenerator !== minter || !minter.retireIfSilent(answersAtStart)) return
            clearCommitted()
        }
        closeQuietly(minter)
    }

    /** Callers hold [webPoTokenGenLock]. */
    private fun clearCommitted() {
        if (provenMinter === webPoTokenGenerator) provenMinter = null
        webPoTokenGenerator = null
        webPoTokenStreamingPot = null
        webPoTokenSessionId = null
    }

    private suspend fun closeQuietly(minter: PoTokenMinter) {
        try {
            // NonCancellable: by the time this runs the WebView may be referenced nowhere else, so
            // a cancellation here would leak it and its renderer for the life of the process.
            withContext(NonCancellable + mainDispatcher) { minter.close() }
        } catch (e: CancellationException) {
            throw e
        } catch (error: Exception) {
            TrackLog.e(TAG, "PO token WebView cleanup failed type=${error::class.simpleName ?: "unknown"}")
        }
    }

    /** Callers hold [webPoTokenGenLock]. Stops a set-up nobody will use, and closes its WebView. */
    private fun dropPending() {
        val startup = pending ?: return
        pending = null
        startup.streamingPot.cancel()
        // Runs at once if it has already finished, else when the cancellation lands.
        startup.streamingPot.invokeOnCompletion { startup.minter.getAndSet(null)?.let { runCatching { it.close() } } }
    }

    /** Callers hold [webPoTokenGenLock]. The set-up in flight for [sessionId], or a new one. */
    private fun startupFor(sessionId: String, forceRecreate: Boolean): Startup {
        pending?.let { previous ->
            // isCancelled is also true for a set-up that failed: that one is started again.
            // A set-up that hangs is bounded by its own limits (PoTokenWebView's 45 s init and 15 s
            // mint), so it is waited on rather than restarted: a slow phone may need most of that.
            if (!forceRecreate && previous.sessionId == sessionId && !previous.streamingPot.isCancelled) {
                TrackLog.d(TAG, "Using the PoTokenWebView already being set up")
                return previous
            }
        }
        dropPending()
        TrackLog.d(TAG, "Creating new PoTokenWebView (forceRecreate=$forceRecreate)")
        val startup = Startup(sessionId, clockNs())
        startup.streamingPot = initScope.async {
            try {
                val newGenerator = createMinter()
                startup.minter.set(newGenerator)
                // The streaming poToken needs to be generated exactly once before generating
                // any other (player) tokens.
                newGenerator.generatePoToken(sessionId).also {
                    startup.finishedAt = clockNs()
                    backgroundBadWebViews.set(0) // "in a row": a good set-up clears the count
                }
            } catch (t: Throwable) {
                // A WebView that can't run botguard turns tokens off, but only at the second such
                // set-up in a row, whether or not a caller was waiting: a set-up now runs long
                // enough for a stray late script error from Google to land here.
                if (t is BadWebViewException) {
                    if (backgroundBadWebViews.incrementAndGet() >= 2) webViewBadImpl = true
                } else if (t !is CancellationException) {
                    backgroundBadWebViews.set(0) // "in a row": any other outcome breaks the run
                }
                if (t !is CancellationException) {
                    // Logged here too: the caller that started it may have given up already.
                    TrackLog.w(TAG, "PoTokenWebView set-up failed type=${t::class.simpleName ?: "unknown"}")
                }
                // Don't leak the freshly created WebView (close() hops to Main itself).
                startup.minter.getAndSet(null)?.let { runCatching { it.close() } }
                throw t
            }
        }
        pending = startup
        return startup
    }

    /**
     * Callers hold [webPoTokenGenLock]. The WebView and streaming token [startup] made, and
     * whether they are new to this call: still being made when it took them, or finished while
     * it was queued for the lock (false: they were ready before the call began, maybe for some
     * time). The caller's timeout cancels only this wait, never the set-up.
     */
    private suspend fun take(startup: Startup, attempt: Attempt): Triple<PoTokenMinter, String, Boolean> {
        val waited = !startup.streamingPot.isCompleted || startup.finishedAt >= attempt.startedAt
        attempt.waitingForSetUp = waited
        val streamingPot = try {
            startup.streamingPot.await()
        } catch (e: CancellationException) {
            // This caller gave up (or was cancelled): the set-up stays for the next one.
            if (!currentCoroutineContext().isActive || !startup.streamingPot.isCancelled) throw e
            // Otherwise the set-up itself was cancelled.
            if (pending === startup) pending = null
            throw GaveUp("PoTokenWebView set-up was cancelled")
        } catch (t: Throwable) {
            if (pending === startup) pending = null
            // A script error goes through the set-up's count like one nobody saw: one isn't enough
            // to turn tokens off for the process, whoever was waiting when it landed.
            if (t is BadWebViewException && !webViewBadImpl) throw GaveUp("PoToken WebView script error; trying again next time")
            // A set-up some earlier call started (one that gave up, or the warm-up): its failure
            // isn't this call's error, so it falls back as on a timeout. Its own set-up's failure
            // is still thrown, as before.
            if (t !is BadWebViewException && startup.startedAt < attempt.startedAt) {
                throw GaveUp("PoToken set-up started earlier failed: ${t::class.simpleName ?: "unknown"}")
            }
            throw t
        }
        attempt.waitingForSetUp = false
        attempt.takenSetUpAt = startup.finishedAt
        if (pending === startup) pending = null
        val minter = startup.minter.getAndSet(null)
            ?: throw PoTokenException("PoTokenWebView set-up finished without its WebView")
        return Triple(minter, streamingPot, waited)
    }

    private companion object {
        // Healthy cold-start (WebView spin-up + botguard JS + token gen) is ~2–5s in practice;
        // 8s leaves slack for a slow device without making the user wait too long before the
        // fallback chain (ANDROID_VR, etc.) takes over when the WebView hangs.
        const val POTOKEN_TIMEOUT_MS = 8_000L

        const val MINT_HANG_MS = 2_000L

        // A WebView whose set-up finished within this many caller limits of a mint counts as new.
        const val NEW_FOR_TIMEOUTS = 2

        /** Holds the application context only, never the Activity a caller may have passed. */
        fun webViews(app: Context): suspend () -> PoTokenMinter = { PoTokenWebView.getNewPoTokenGenerator(app) }
    }

    /**
     * @param failed the WebView whose [PoTokenMinter.generatePoToken] just failed, to be recreated
     * if it is still the current one; another call may have replaced it already, and that
     * replacement is used rather than closed
     */
    private suspend fun getWebClientPoToken(
        videoId: String,
        sessionId: String,
        failed: PoTokenMinter?,
        attempt: Attempt,
    ): PoTokenResult {
        var justMade = false
        val (poTokenGenerator, streamingPot) =
            webPoTokenGenLock.withLock {
                // Another setup can disable the provider while this caller waits for the lock.
                if (webViewBadImpl) throw GaveUp("WebView unavailable")
                if (failed != null && webPoTokenGenerator !== failed) {
                    // The failed WebView was replaced, or is being, for another session: closing that
                    // one for this retry would fail the call using it, whose retry would close ours.
                    val otherSession = webPoTokenGenerator?.let { webPoTokenSessionId != sessionId }
                        ?: pending?.let { it.sessionId != sessionId }
                        ?: false
                    if (otherSession) throw GaveUp("PoToken WebView taken over for another session")
                }
                val shouldRecreate =
                    (failed != null && webPoTokenGenerator === failed) ||
                        webPoTokenGenerator == null || webPoTokenGenerator!!.isExpired ||
                        // Renderer died (OOM kill) — recreate proactively instead of letting the
                        // first post-crash generatePoToken() fail against the dead instance.
                        webPoTokenGenerator!!.isDead ||
                        webPoTokenSessionId != sessionId

                if (shouldRecreate) {
                    // close() ran since this call began (it may have been queued behind it for the
                    // lock): don't set up a new WebView on its behalf after the close.
                    if (attempt.closesAtStart != closes.get()) throw GaveUp("PoTokenGenerator closed")
                    // Clear the committed state BEFORE the fallible steps below: if creation or
                    // the streaming-pot mint throws, the next call must compute
                    // shouldRecreate=true instead of pairing the already-updated sessionId with
                    // a null/stale streaming pot below.
                    val old = webPoTokenGenerator
                    clearCommitted()
                    old?.let { closeQuietly(it) }

                    // Never the WebView that failed: it was taken, so the set-up is a newer one.
                    var made = take(startupFor(sessionId, forceRecreate = false), attempt)
                    // Dead: whenever. Expired: only one that sat ready; a WebView this call just made
                    // is used as made, as before. (The expiry margin scales with the token's life,
                    // so a short-lived token isn't expired at birth.)
                    if (made.first.isDead || (!made.third && made.first.isExpired)) {
                        // Finished after its caller gave up, then sat unused until it went stale.
                        closeQuietly(made.first)
                        made = take(startupFor(sessionId, forceRecreate = true), attempt)
                    }
                    if (attempt.closesAtStart != closes.get()) {
                        // close() ran while this call waited: don't commit a WebView after it.
                        closeQuietly(made.first)
                        throw GaveUp("PoTokenGenerator closed")
                    }
                    val (newGenerator, newStreamingPot, waited) = made
                    // A WebView that had sat ready gets the same one retry as a committed one.
                    justMade = waited

                    webPoTokenGenerator = newGenerator
                    committedSetUpAt = attempt.takenSetUpAt
                    webPoTokenStreamingPot = newStreamingPot
                    webPoTokenSessionId = sessionId
                    TrackLog.d(TAG, if (waited) "Streaming PO token generated" else "Using a PoTokenWebView that was ready")
                }

                attempt.minterSetUpAt = committedSetUpAt
                webPoTokenGenerator!! to webPoTokenStreamingPot!!
            }
        attempt.answersAtStart = poTokenGenerator.answerCount
        attempt.mintStartedAt = clockNs()
        attempt.mintStartedAwake = awakeNs()
        // Or queued behind the call that did.
        attempt.waitedForMinter = justMade || attempt.minterSetUpAt >= attempt.startedAt
        attempt.minter = poTokenGenerator

        val playerPot = try {
            poTokenGenerator.generatePoToken(videoId)
        } catch (e: CancellationException) {
            throw e
        } catch (throwable: Throwable) {
            // One retry at most: a retry (failed != null) never retries again. Nor does a call
            // whose WebView close() took away: it would set up a new one after the close.
            if (throwable is AnswerTimeout) throw GaveUp("Request timed out on a responsive WebView")
            if (justMade || failed != null || attempt.closesAtStart != closes.get()) {
                // Taken away under it (close() ran, or its WebView was closed by its owner, e.g. by
                // another call replacing it): stand down like a timeout. Any other failure, a
                // renderer that died included, is an error for the caller, as before.
                if (attempt.closesAtStart != closes.get() || throwable is PoTokenWebViewClosedException) {
                    throw GaveUp("PoToken WebView closed during the mint")
                }
                // the poTokenGenerator has just been recreated (and possibly this is already the
                // second time we try), so there is likely nothing we can do
                throw throwable
            } else {
                // retry, this time recreating the [webPoTokenGenerator] from scratch;
                // this might happen for example if the app goes in the background and the WebView
                // content is lost
                TrackLog.e(TAG, "PO-token generation failed; recreating WebView")
                // Until the retry mints, this call isn't minting with any WebView.
                attempt.minter = null
                return getWebClientPoToken(videoId = videoId, sessionId = sessionId, failed = poTokenGenerator, attempt = attempt)
            }
        }

        if (webPoTokenGenerator === poTokenGenerator) {
            provenMinter = poTokenGenerator
            // Cleared or replaced meanwhile (without the lock): don't keep a closed WebView.
            if (webPoTokenGenerator !== poTokenGenerator && provenMinter === poTokenGenerator) provenMinter = null
        }
        TrackLog.d(TAG, "PO token generated successfully")

        // The player request carries the token bound to this video; stream URLs
        // carry the one bound to the session (visitor data), as in NewPipe.
        return PoTokenResult(
            playerRequestPoToken = playerPot,
            streamingDataPoToken = streamingPot,
        )
    }
}
