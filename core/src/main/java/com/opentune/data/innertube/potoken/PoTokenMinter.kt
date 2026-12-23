package com.opentune.data.innertube.potoken

/**
 * How long before an integrity token's end a WebView stops being used: 10 minutes, or a quarter of
 * the token's life if that is shorter, so a short-lived token is still used for most of its life.
 */
internal fun integrityTokenMarginSeconds(lifetimeSeconds: Long): Long =
    minOf(10 * 60L, (lifetimeSeconds / 4).coerceAtLeast(0))

/** What [PoTokenGenerator] needs from a ready botguard instance; [PoTokenWebView] in the app. */
abstract class PoTokenMinter {
    // Each request snapshots its own instance's answer count. A timeout may retire that
    // instance only if no answer has arrived since, including while cleanup was queued.
    private val answers = java.util.concurrent.atomic.AtomicLong()
    internal val answerCount: Long get() = answers.get()

    internal fun answered() {
        answers.updateAndGet { if (it < 0) it else it + 1 }
    }

    internal fun retireIfSilent(since: Long): Boolean =
        since >= 0 && answers.compareAndSet(since, -1L)

    /** Set when the instance can no longer mint and must be recreated. */
    abstract val isDead: Boolean

    /** Set once the integrity token it was created with is near its end (inside a safety margin). */
    abstract val isExpired: Boolean

    abstract suspend fun generatePoToken(identifier: String): String

    abstract fun close()
}
