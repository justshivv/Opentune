package com.opentune.data.web

import android.content.Context
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import com.opentune.data.DebugLog
import java.io.ByteArrayInputStream

/**
 * [TrackerGuard] for the embedded browsers of the sign-in pages (YouTube Music, Discord, Spotify).
 *
 * A client wires it in four places: [intercept] from `shouldInterceptRequest`, [started] and
 * [finished] from `onPageStarted` / `onPageFinished`, and [failed] from the main-frame error
 * callbacks. When one of the page's own failure signs shows up while trackers are blocked, the page
 * is loaded again once with blocking off. If it then loads, later sign-ins to the same site stay
 * unblocked for a while; a lost connection alone never does that.
 *
 * Everything but [intercept] runs on the main thread.
 */
class WebTrackerGuard(context: Context, site: String) {
    private val guard = TrackerGuard(
        site = site,
        memory = Prefs(context.applicationContext),
        log = { DebugLog.w(TAG, it) },
    )

    private var pageDone = true
    /** This load failed or was given up on: its finishing says nothing. */
    private var spoilt = false
    private var pending: Runnable? = null

    /** The answer for a tracker request, or null to let the request through. */
    fun intercept(request: WebResourceRequest): WebResourceResponse? {
        if (!guard.shouldBlock(request.url?.host)) return null
        val path = request.url?.path.orEmpty()
        val script = path.endsWith(".js") || path.contains("/gtag/js") || path.contains("/gtm.js")
        // An empty success rather than a network error: a loader waiting on the script then carries
        // on, and a beacon sees nothing wrong.
        return WebResourceResponse(
            if (script) "application/javascript" else "text/plain",
            "utf-8",
            200,
            "OK",
            mapOf("Cache-Control" to "no-store", "Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(if (script) "/* blocked */".toByteArray() else ByteArray(0)),
        )
    }

    /** A page began loading: if it hasn't finished in [STALL_MS] while trackers were blocked, load it again. */
    fun started(view: WebView) {
        cancel(view)
        pageDone = false
        spoilt = false
        if (!guard.blocking) return
        schedule(view, STALL_MS) { if (!pageDone) recover(view, "page still loading after ${STALL_MS / 1000} s") }
    }

    /** A page finished: if it is still empty a little later while trackers were blocked, load it again. */
    fun finished(view: WebView) {
        cancel(view)
        pageDone = true
        if (!spoilt) guard.loaded()
        if (!guard.blocking || guard.blockedCount == 0) return
        schedule(view, BLANK_AFTER_MS) {
            view.evaluateJavascript("(document.body && document.body.innerText || '').trim().length") { n ->
                if (n?.trim()?.removeSurrounding("\"") == "0") recover(view, "page blank")
            }
        }
    }

    /** The page itself (main frame) answered with an error. True when it is being loaded again without blocking. */
    fun failed(view: WebView, why: String): Boolean = recover(view, why)

    /** The page itself (main frame) couldn't be loaded, with a `WebViewClient.ERROR_*` code. True as for [failed]. */
    fun failed(view: WebView, error: Int): Boolean = recover(view, "load error $error", connection = true)

    private fun recover(view: WebView, why: String, connection: Boolean = false): Boolean {
        spoilt = true
        if (!guard.broke(why, connection)) return false
        cancel(view)
        view.post {
            view.stopLoading()
            view.reload()
        }
        return true
    }

    private fun schedule(view: WebView, delayMs: Long, run: () -> Unit) {
        val task = Runnable { pending = null; run() }
        pending = task
        view.postDelayed(task, delayMs)
    }

    private fun cancel(view: WebView) {
        pending?.let { view.removeCallbacks(it) }
        pending = null
    }

    private class Prefs(context: Context) : TrackerGuard.Memory {
        private val p = context.getSharedPreferences("web_trackers", Context.MODE_PRIVATE)
        override fun offSince(site: String): Long? = p.getLong("off.$site", -1L).takeIf { it >= 0 }
        override fun switchedOff(site: String, at: Long) { p.edit().putLong("off.$site", at).apply() }
        override fun forget(site: String) { p.edit().remove("off.$site").apply() }
    }

    private companion object {
        const val TAG = "WebTrackerGuard"
        const val STALL_MS = 20_000L
        const val BLANK_AFTER_MS = 6_000L
    }
}
