package com.opentune.ui

import android.content.Context
import android.content.Intent
import android.content.pm.verify.domain.DomainVerificationManager
import android.content.pm.verify.domain.DomainVerificationUserState
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * Whether YouTube Music links open in NepTune. The domains aren't ours, so Android can't verify
 * them for us: from Android 12 a link opens in the browser until the listener turns them on in
 * the app's "Open by default" page. Only the listener can do that, so the app reads the state
 * and opens the page; it never changes it.
 */
object LinkHandling {
    /** The host a shared YouTube Music link uses. Its mobile twin is listed beside it in the manifest. */
    const val HOST = "music.youtube.com"

    /**
     * True when Android sends YouTube Music links here, false when it doesn't, and null below
     * Android 12, where Android asks which app to use instead and doesn't tell the app.
     */
    fun enabled(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val manager = context.getSystemService(DomainVerificationManager::class.java) ?: return null
        val state = runCatching { manager.getDomainVerificationUserState(context.packageName) }.getOrNull() ?: return null
        if (!state.isLinkHandlingAllowed) return false
        val host = state.hostToStateMap[HOST] ?: return null
        return host != DomainVerificationUserState.DOMAIN_STATE_NONE
    }

    /** The page where the listener turns the links on: "Open by default" from Android 12, the app's info page before it. */
    fun settingsIntent(context: Context): Intent {
        val uri = Uri.parse("package:${context.packageName}")
        val action = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Settings.ACTION_APP_OPEN_BY_DEFAULT_SETTINGS else Settings.ACTION_APPLICATION_DETAILS_SETTINGS
        return Intent(action, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Opens [settingsIntent], falling back to the app's info page where a phone has no "Open by default" page. */
    fun openSettings(context: Context) {
        runCatching { context.startActivity(settingsIntent(context)) }.onFailure {
            runCatching {
                context.startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        }
    }
}
