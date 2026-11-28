package com.opentune.data.innertube

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import java.security.MessageDigest

/**
 * The session scope [Innertube] reads out of the signed-in music.youtube.com
 * page, kept between launches.
 *
 * That page is over a hundred kilobytes and was fetched every time the app
 * started afresh (measured, issue #48), for four short values that belong to
 * the cookie and change with it, not with the day. They're kept here against
 * the cookie they were read for and used again while it's the same cookie.
 *
 * Which account a play is credited to hangs on these values, so nothing here
 * is taken on trust for long: only a scope from a page that said it was
 * signed in is kept, it's kept [KEEP_MS] at most, a different cookie never
 * matches it, and a request refused as the wrong account drops it at once
 * (see [Innertube.refreshSessionScope]). The cookie itself is not stored
 * here, only a digest of it to match against.
 */
internal object SessionScopeStore {
    class Kept(
        val dataSyncId: String,
        val pageId: String?,
        val authUser: String,
        val clientVersion: String?,
        val visitorData: String?,
    )

    private var prefs: SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.getSharedPreferences("innertube_session_scope", Context.MODE_PRIVATE)
    }

    /** The scope kept for exactly this [cookie], if it's recent enough. */
    fun read(cookie: String, nowMs: Long = System.currentTimeMillis()): Kept? {
        val p = prefs ?: return null
        if (p.getString(K_COOKIE, null) != digest(cookie)) return null
        val at = p.getLong(K_AT, 0L)
        if (at <= 0L || nowMs < at || nowMs - at > KEEP_MS) return null
        val dataSyncId = p.getString(K_DATASYNC, null)?.takeIf { it.isNotBlank() } ?: return null
        return Kept(
            dataSyncId = dataSyncId,
            pageId = p.getString(K_PAGE, null)?.takeIf { it.isNotBlank() },
            authUser = p.getString(K_AUTH_USER, null)?.takeIf { it.isNotBlank() } ?: "0",
            clientVersion = p.getString(K_VERSION, null)?.takeIf { it.isNotBlank() },
            visitorData = p.getString(K_VISITOR, null)?.takeIf { it.isNotBlank() },
        )
    }

    fun write(cookie: String, kept: Kept, nowMs: Long = System.currentTimeMillis()) {
        prefs?.edit {
            putString(K_COOKIE, digest(cookie))
            putLong(K_AT, nowMs)
            putString(K_DATASYNC, kept.dataSyncId)
            putString(K_PAGE, kept.pageId)
            putString(K_AUTH_USER, kept.authUser)
            putString(K_VERSION, kept.clientVersion)
            putString(K_VISITOR, kept.visitorData)
        }
    }

    fun clear() {
        prefs?.edit { clear() }
    }

    private fun digest(cookie: String): String =
        MessageDigest.getInstance("SHA-256").digest(cookie.toByteArray()).joinToString("") { "%02x".format(it) }

    /** Half a day: the client version in it moves every few days, the rest only with the account. */
    private const val KEEP_MS = 12L * 60 * 60 * 1000
    private const val K_COOKIE = "cookie_sha256"
    private const val K_AT = "at"
    private const val K_DATASYNC = "data_sync_id"
    private const val K_PAGE = "page_id"
    private const val K_AUTH_USER = "auth_user"
    private const val K_VERSION = "client_version"
    private const val K_VISITOR = "visitor_data"
}
