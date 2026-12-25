package com.opentune.data.innertube.potoken

/**
 * How long before an integrity token's end a WebView stops being used: 10 minutes, or a quarter of
 * the token's life if that is shorter, so a short-lived token is still used for most of its life.
 */
internal fun integrityTokenMarginSeconds(lifetimeSeconds: Long): Long =
    minOf(10 * 60L, (lifetimeSeconds / 4).coerceAtLeast(0))

/** What [PoTokenGenerator] needs from a ready botguard instance; [PoTokenWebView] in the app. */
interface PoTokenMinter {
    /** Set when the instance can no longer mint and must be recreated. */
    val isDead: Boolean

    /** Set once the integrity token it was created with is near its end (inside a safety margin). */
    val isExpired: Boolean

    suspend fun generatePoToken(identifier: String): String

    fun close()
}
