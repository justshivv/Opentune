package com.opentune.data

import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.opentune.data.account.AccountStore
import com.opentune.data.download.Downloads
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.WelcomeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Whether the first-run welcome (language, artists, look, sign-in, community) is
 * shown. Only on a fresh install: someone who already uses the app, which
 * every phone updating from an older version does, never sees it unless
 * they ask for it again in Settings.
 *
 * The question is settled once, at the first start that finds it open, and
 * kept in settings, so a welcome left halfway is shown again rather than
 * judged anew from the artists it has already followed.
 */
object Welcome {
    /** What the phone already holds, read at start. */
    data class Signals(
        val plays: Int,
        /** Liked songs, local playlists and saved albums and playlists. */
        val libraryItems: Int,
        val followedArtists: Int,
        val downloads: Int,
        val signedIn: Boolean,
        /** The app was installed as an older version and updated since. */
        val updated: Boolean,
    )

    internal fun alreadyInUse(s: Signals): Boolean =
        s.plays > 0 || s.libraryItems > 0 || s.followedArtists > 0 || s.downloads > 0 || s.signedIn || s.updated

    /** What [state] becomes at start, given what's on the phone. */
    internal fun decide(state: WelcomeState, signals: Signals): WelcomeState = when (state) {
        WelcomeState.UNDECIDED -> if (alreadyInUse(signals)) WelcomeState.SEEN else WelcomeState.DUE
        else -> state
    }

    /** Called from the Application once settings, history, library and account are loaded. */
    fun settle(context: Context) {
        val now = AppSettings.ui.value.welcome
        if (now != WelcomeState.UNDECIDED) return
        val signals = Signals(
            plays = History.records.value.size,
            libraryItems = LibraryStore.liked.value.size + LibraryStore.playlists.value.size + LibraryStore.savedLists.value.size,
            followedArtists = com.opentune.data.releases.NewReleases.followed.value.size,
            downloads = Downloads.entries.value.size,
            signedIn = AccountStore.signedIn.value,
            updated = updatedSinceInstall(context),
        )
        val next = decide(now, signals)
        AppSettings.updateUi { it.copy(welcome = next) }
    }

    /**
     * Settles it at once on a phone that has nothing of the app's yet, before the first screen:
     * [savedSettings] is false and none of the stores has a file. Waiting for [settle], a new
     * install built all of Home behind the opening, only to throw it away for the welcome, and all
     * of that on code Android hasn't compiled yet. Anything else is left for [settle] to judge.
     */
    fun settleIfNew(context: Context, savedSettings: Boolean) {
        if (AppSettings.ui.value.welcome == WelcomeState.UNDECIDED && !savedSettings &&
            STORES.none { java.io.File(context.filesDir, it).exists() } && !updatedSinceInstall(context)
        ) {
            AppSettings.updateUi { it.copy(welcome = WelcomeState.DUE) }
        }
        appUp.value = AppSettings.ui.value.welcome != WelcomeState.DUE
        touchedAt.value = 0
    }

    /** Files that exist once the app has been used, or a backup was put back. */
    private val STORES = listOf("history.json", "library.json", "followed-artists.json", "downloads")

    /** False from a start with the welcome due until the app is on screen after it. */
    private val appUp = MutableStateFlow(true)

    /** When the welcome landed or was last touched, on the elapsed-realtime clock; 0 before it's on screen. */
    private val touchedAt = MutableStateFlow(0L)

    /** The welcome is on screen, or was just touched. */
    fun touched() { touchedAt.value = SystemClock.elapsedRealtime() }

    /** The app is on screen, whole. */
    fun appIsUp() { appUp.value = true }

    /**
     * Returns once no welcome is due and the app is up after it; at once for everyone who
     * already uses the app.
     */
    suspend fun awaitDone() {
        AppSettings.ui.first { it.welcome != WelcomeState.DUE }
        withTimeoutOrNull(APP_UP_CAP_MS) { appUp.first { it } }
    }

    /**
     * For heavy work the app needs soon but the welcome doesn't (the player, the WebView): returns
     * when the welcome has been on screen and untouched for [quietMs], while its reader reads or
     * chooses, so the work is done by the time Home is built and never over a tap or a scroll. Once
     * the welcome is over, like [awaitDone]; at once for everyone who already uses the app.
     */
    suspend fun awaitQuiet(quietMs: Long = 1_200) {
        if (AppSettings.ui.value.welcome != WelcomeState.DUE) return awaitDone()
        // A process Android started on its own (Bluetooth looking into a new media app) waits here.
        touchedAt.first { it > 0 }
        while (AppSettings.ui.value.welcome == WelcomeState.DUE) {
            val left = touchedAt.value + quietMs - SystemClock.elapsedRealtime()
            if (left <= 0) return
            delay(left)
        }
        awaitDone()
    }

    private const val APP_UP_CAP_MS = 10_000L

    /** Done or skipped: Home from now on. */
    fun finish() = AppSettings.updateUi { it.copy(welcome = WelcomeState.SEEN) }

    /** From Settings: the welcome comes up again straight away. */
    fun showAgain() = AppSettings.updateUi { it.copy(welcome = WelcomeState.DUE) }

    /** Same test What's new uses to tell a fresh install from an update. */
    private fun updatedSinceInstall(context: Context): Boolean = runCatching {
        val info = if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(context.packageName, android.content.pm.PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION") context.packageManager.getPackageInfo(context.packageName, 0)
        }
        info.lastUpdateTime > info.firstInstallTime
    }.getOrDefault(false)
}
