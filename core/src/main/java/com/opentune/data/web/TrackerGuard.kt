package com.opentune.data.web

import java.util.concurrent.atomic.AtomicInteger

/**
 * Hosts that only count or advertise, never serve a page's own content: Google's tag, analytics and
 * ad domains. A sign-in page loads them from the embedded browser next to its own scripts; none of
 * them is needed to sign in.
 *
 * Matched by whole domain (the host itself or a subdomain of it), so `notgoogletagmanager.com` and
 * `googletagmanager.com.example.org` are not caught. Domains the pages need (`google.com`, `gstatic.com`,
 * `youtube.com`, `googleusercontent.com`) must never be added: reCAPTCHA and the sign-in itself live there.
 */
object TrackerHosts {
    private val domains = listOf(
        "googletagmanager.com",
        "googletagservices.com",
        "google-analytics.com",
        "analytics.google.com",
        "googleadservices.com",
        "googlesyndication.com",
        "doubleclick.net",
        "googleoptimize.com",
        "app-measurement.com",
    )

    fun matches(host: String?): Boolean {
        val h = host?.trim()?.trimEnd('.')?.lowercase().orEmpty()
        if (h.isEmpty()) return false
        // adservice.google.com, adservice.google.cz, ...
        if (h.startsWith("adservice.google.")) return true
        return domains.any { h == it || h.endsWith(".$it") }
    }
}

/**
 * Decides whether a sign-in page's trackers are blocked, and when to give up blocking.
 *
 * Blocking is the default. If the page then fails in a way that could be down to a missing tracker
 * (see [broke]), it is switched off for this [site], and if that helped (see [loaded]) remembered, so
 * the next sign-in doesn't first wait out the same failure. The memory runs out after [REMEMBER_MS], so blocking is tried again
 * once the site has had time to change.
 */
class TrackerGuard(
    val site: String,
    private val memory: Memory,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = {},
) {
    interface Memory {
        /** When blocking was switched off for [site], or null. */
        fun offSince(site: String): Long?
        fun switchedOff(site: String, at: Long)
        fun forget(site: String)
    }

    @Volatile
    var blocking: Boolean = true
        private set

    private val blocked = AtomicInteger()
    private var suspected = false

    /** How many requests were answered without reaching the network. */
    val blockedCount: Int get() = blocked.get()

    init {
        val since = memory.offSince(site)
        if (since != null) {
            if (now() - since in 0..REMEMBER_MS) {
                blocking = false
            } else {
                memory.forget(site)
            }
        }
    }

    /** True when a request to [host] is to be answered by the app. Safe from any thread. */
    fun shouldBlock(host: String?): Boolean {
        if (!blocking || !TrackerHosts.matches(host)) return false
        blocked.incrementAndGet()
        return true
    }

    /**
     * The page failed (blank, stalled, error on the page itself). Returns true when this is the
     * moment to load it again without blocking. Only when something was actually blocked: a failure
     * with nothing blocked is not ours to fix, and loading again would change nothing. [connection]
     * for a page that was never reached: no missing tracker does that, so it's never remembered.
     */
    @Synchronized
    fun broke(reason: String, connection: Boolean = false): Boolean {
        if (!blocking || blocked.get() == 0) return false
        blocking = false
        suspected = !connection
        log("Tracker blocking switched off for $site after ${blocked.get()} blocked request(s): $reason")
        return true
    }

    /** A page loaded: if that took switching blocking off, the next sign-ins start without it. */
    @Synchronized
    fun loaded() {
        if (!suspected) return
        suspected = false
        memory.switchedOff(site, now())
    }

    companion object {
        const val REMEMBER_MS = 30L * 24 * 60 * 60 * 1000
    }
}
