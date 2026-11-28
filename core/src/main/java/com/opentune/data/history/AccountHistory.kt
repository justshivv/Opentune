package com.opentune.data.history

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.content.edit
import com.opentune.data.DataPolicy
import com.opentune.data.DebugLog as Log
import com.opentune.data.account.AccountStore
import com.opentune.data.innertube.Innertube
import com.opentune.data.innertube.InnertubeParser
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Listens made outside OpenTune (YouTube Music, or any app on the same
 * account) come into OpenTune's history: Recents, Replay, the stats and the
 * mixes built from them. OpenTune already reports its own plays to the
 * account; this reads the account's history back when the app comes to the
 * front, at most every few minutes, and adds what isn't here yet.
 *
 * The account's history page is some 160 KB (measured, issue #48), and the
 * few minutes were counted from when the app last started, so every fresh
 * start read it again. The time of the last read is kept on the phone now,
 * for the account it was read for, and on a metered connection (see
 * [DataPolicy]) the page is read every few hours rather than every few
 * minutes: what was played elsewhere still arrives, later in the day.
 */
object AccountHistory {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var lastAt = 0L
    private var prefs: SharedPreferences? = null
    private const val EVERY_MS = 5 * 60_000L
    private const val SAVING_EVERY_MS = 3 * 60 * 60_000L

    fun init(context: Context) {
        prefs = context.getSharedPreferences("account_history", Context.MODE_PRIVATE)
    }

    fun syncSoon(force: Boolean = false) {
        val pb = AppSettings.playback.value
        if (!pb.importAccountHistory) return
        if (!AccountStore.signedIn.value) return
        val now = SystemClock.elapsedRealtime()
        if (!force && lastAt != 0L && now - lastAt < EVERY_MS) return
        if (job?.isActive == true) return
        val key = "read_at_" + (AccountStore.accounts.value.firstOrNull { it.active }?.id ?: "")
        if (!force && !due(prefs?.getLong(key, 0L) ?: 0L, System.currentTimeMillis(), DataPolicy.saving())) return
        lastAt = now
        job = scope.launch {
            runCatching {
                val sections = InnertubeParser.parseHistory(Innertube.browse("FEmusic_history"))
                History.mergeAccount(sections)
                prefs?.edit { putLong(key, System.currentTimeMillis()) }
            }.onFailure { Log.w("AccountHistory", "Couldn't read the account's history", it) }
        }
    }

    /** Whether the account's history, last read at [readAtMs], is due to be read again at [nowMs]. */
    internal fun due(readAtMs: Long, nowMs: Long, saving: Boolean): Boolean {
        // Never read, or a clock set back since: read.
        if (readAtMs <= 0L || nowMs < readAtMs) return true
        return nowMs - readAtMs >= if (saving) SAVING_EVERY_MS else EVERY_MS
    }
}
