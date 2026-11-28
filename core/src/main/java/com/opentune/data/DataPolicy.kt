package com.opentune.data

import android.content.Context
import android.net.ConnectivityManager
import com.opentune.data.settings.AppSettings

/**
 * Whether bytes should be spent carefully right now.
 *
 * Measured on a phone (issue #48): one tap on play, a minute heard and a pause
 * cost about 21 MB, most of it fetched ahead and never played, and a cold
 * start with nothing playing cost over 2 MB. None of that matters on an
 * unmetered connection and all of it does on a data plan, so everything that
 * fetches ahead of need asks here first: how far the player buffers, whether
 * artwork is mirrored, how often Home and the account's history are read
 * again.
 *
 * Careful means any of: the network in use is metered (mobile data, or Wi-Fi
 * the phone marks as metered, such as another phone's hotspot), the app's own
 * Data saver is on (Settings), or Android's Data Saver is on.
 */
object DataPolicy {
    private var connectivity: ConnectivityManager? = null

    @Volatile private var cached = false
    @Volatile private var cachedAtNanos = 0L
    @Volatile private var known = false

    fun init(context: Context) {
        connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    }

    /**
     * True when data should be saved. Held for a moment: the player asks many
     * times a second while it plays, and each real answer is a call into the
     * system.
     */
    fun saving(): Boolean {
        val now = System.nanoTime()
        if (known && now - cachedAtNanos < HOLD_NANOS) return cached
        val value = AppSettings.playback.value.dataSaver || AppSettings.onMeteredNetwork() || systemDataSaver()
        cached = value
        cachedAtNanos = now
        known = true
        return value
    }

    /** Forget the held answer: the Data saver switch was just turned. */
    fun refresh() {
        known = false
    }

    private fun systemDataSaver(): Boolean = runCatching {
        connectivity?.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
    }.getOrDefault(false)

    private const val HOLD_NANOS = 2_000_000_000L
}
