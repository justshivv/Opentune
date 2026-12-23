package com.opentune.ui.spotify

import android.webkit.CookieManager
import com.opentune.data.spotify.SpotifyWebPlayer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether Spotify is connected, for Canvas and the library's playlists
 * (see [com.opentune.data.spotify.SpotifySync]): signed in on Spotify's own page
 * in [SpotifyConnectActivity], which leaves its `sp_dc` cookie in the app's
 * WebView cookies. Nothing else is kept; disconnecting clears the cookies.
 */
object SpotifyConnection {
    private const val SITE = "https://open.spotify.com"
    private val _connected = MutableStateFlow(false)
    val connected: StateFlow<Boolean> = _connected.asStateFlow()
    private val _problem = MutableStateFlow<String?>(null)
    /** Why the last connection stopped working, until the next sign-in. */
    val problem: StateFlow<String?> = _problem.asStateFlow()

    /** The sign-in cookie, or null when signed out (or the phone has no WebView). */
    fun cookie(): String? = runCatching { CookieManager.getInstance().getCookie(SITE) }.getOrNull()
        ?.split(';')?.map { it.trim() }
        ?.firstOrNull { it.startsWith("sp_dc=") }
        ?.substringAfter('=')?.takeIf { it.isNotBlank() }

    fun refresh() {
        _connected.value = cookie() != null
        if (_connected.value) _problem.value = null
    }

    /**
     * The listener asked (Sync now, the account row, a playlist refresh):
     * looks at once for playlists added, changed or removed on Spotify,
     * reading only those, and shows as running. [withMixes] also brings
     * Spotify's mixes for Home. The one exception is a repeat tap inside a
     * minute of a manual sync that just succeeded: that status already
     * answers it, and scanning again would only re-ask Spotify what
     * changed. After an error it always runs.
     */
    fun syncNow(withMixes: Boolean = false) {
        val cookie = cookie() ?: return
        com.opentune.data.spotify.SpotifySync.sync(
            cookie, com.opentune.data.spotify.SpotifySync.Trigger.MANUAL, withMixes = withMixes, onSignedOut = ::lost,
        )
    }

    /**
     * The app looking on its own (opening the app, opening Library's Spotify
     * face): a silent check that runs only when due and shows as running
     * only once changed playlists or mixes are actually being read.
     * Entering a page never starts a visible sync by itself.
     */
    fun syncIfDue() {
        val cookie = cookie() ?: return
        com.opentune.data.spotify.SpotifySync.sync(
            cookie, com.opentune.data.spotify.SpotifySync.Trigger.AUTOMATIC, onSignedOut = ::lost,
        )
    }

    /** Just signed in: bring everything over now, reading every playlist again. */
    fun syncAfterSignIn() {
        val cookie = cookie() ?: return
        com.opentune.data.spotify.SpotifySync.sync(
            cookie, com.opentune.data.spotify.SpotifySync.Trigger.MANUAL, force = true, onSignedOut = ::lost,
        )
    }

    /**
     * The connection came back after a failed read: retry it silently. The
     * failure backoff does not hold this — the connection returning is what
     * it was waiting for — only a short floor since the failed attempt, so
     * a flapping connection cannot loop it; arriving inside that floor
     * waits the rest of it out and then retries, rather than the retry
     * being lost until the connection drops again. Entering a page never
     * does this.
     */
    fun retryFailedSync() {
        val status = com.opentune.data.spotify.SpotifySync.status.value
        if (!status.retryable || status.running || status.checking || !connected.value) return
        val cookie = cookie() ?: return
        com.opentune.data.spotify.SpotifySync.sync(
            cookie, com.opentune.data.spotify.SpotifySync.Trigger.RECONNECT, onSignedOut = ::lost,
        )
    }

    /**
     * Spotify no longer accepts the sign-in: show it as disconnected and
     * say why. [com.opentune.data.spotify.SpotifySync] only calls this for
     * the account currently signed in, never for a superseded sync's cookie.
     */
    fun lost(reason: String?) {
        com.opentune.data.spotify.SpotifySync.cancel()
        clearCookies()
        SpotifyWebPlayer.signedOut()
        com.opentune.data.library.LibraryStore.dropSpotifyPlaylists(emptySet())
        _problem.value = reason ?: "Spotify signed you out"
        _connected.value = false
    }

    /** Signs out, and the playlists it brought over leave Library with it; signing in again syncs them back. */
    fun disconnect() {
        com.opentune.data.spotify.SpotifySync.cancel()
        clearCookies()
        SpotifyWebPlayer.signedOut()
        com.opentune.data.library.LibraryStore.dropSpotifyPlaylists(emptySet())
        _problem.value = null
        _connected.value = false
    }

    /**
     * Runs [clear], which clears every cookie and calls back when done, then
     * puts Spotify's sign-in back, so signing out of YouTube Music doesn't
     * also disconnect Spotify.
     */
    fun keepingSpotify(clear: (android.webkit.ValueCallback<Boolean>) -> Unit) {
        val kept = cookie()
        clear { _ ->
            if (kept != null) runCatching {
                val cookies = CookieManager.getInstance()
                cookies.setCookie(SITE, "sp_dc=$kept; Domain=.spotify.com; Path=/; Max-Age=31536000; Secure; HttpOnly")
                cookies.flush()
            }
            refresh()
        }
    }

    private fun clearCookies() = runCatching {
        val cookies = CookieManager.getInstance()
        for (name in listOf("sp_dc", "sp_key", "sp_t", "sp_landing")) {
            for (host in listOf(SITE, "https://accounts.spotify.com")) {
                cookies.setCookie(host, "$name=; Domain=.spotify.com; Path=/; Max-Age=0; Secure")
                cookies.setCookie(host, "$name=; Path=/; Max-Age=0; Secure")
            }
        }
        cookies.flush()
    }
}
