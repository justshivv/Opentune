package com.opentune.data.innertube

import android.content.SharedPreferences
import androidx.core.content.edit
import com.metrolist.innertubex.extraction.PlayerConfig
import com.metrolist.innertubex.extraction.YtConfigParser
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * InnerTubeX's page config, kept on the phone between launches.
 *
 * To learn which player YouTube is serving, InnerTubeX downloads a whole
 * watch page and reads five short values out of it. It asks twice, once as a
 * signed-out visitor and once with the account's cookies, and holds the
 * answers in memory only. Measured at a fresh start with nothing playing
 * (issue #48), those two pages were 0.86 MB, the largest single thing the
 * app fetched before a song was even chosen.
 *
 * The values change when YouTube ships a new player, every few days, not
 * between one launch and the next. So each answer is kept for [KEEP_MS] and
 * handed back in place of the download; the signed-in one only to the same
 * cookie it was read with. [forget] drops both: a stream YouTube refused may
 * mean the player has moved on, and the next ask reads the page afresh.
 *
 * Two asks at once for the same answer wait for one download rather than
 * making two.
 */
internal class KeptYtConfigParser(
    private val delegate: YtConfigParser,
    private val prefs: () -> SharedPreferences?,
    private val cookie: () -> String?,
    private val now: () -> Long = System::currentTimeMillis,
) : YtConfigParser {
    private val signedOut = Mutex()
    private val signedIn = Mutex()

    override suspend fun fetchConfig(videoId: String, useLoginCookies: Boolean): PlayerConfig =
        (if (useLoginCookies) signedIn else signedOut).withLock {
            val who = if (useLoginCookies) cookie()?.let(::digest).orEmpty() else ""
            read(useLoginCookies, who) ?: delegate.fetchConfig(videoId, useLoginCookies).also { write(useLoginCookies, who, it) }
        }

    // Its own page, asked for rarely: not kept.
    override suspend fun fetchEmbeddedConfig(videoId: String, useLoginCookies: Boolean): PlayerConfig =
        delegate.fetchEmbeddedConfig(videoId, useLoginCookies)

    fun forget() {
        prefs()?.edit { for (name in listOf(OUT, IN)) for (key in KEYS) remove(name + key) }
    }

    private fun read(login: Boolean, who: String): PlayerConfig? {
        val p = prefs() ?: return null
        val name = if (login) IN else OUT
        val at = p.getLong(name + AT, 0L)
        val t = now()
        if (at <= 0L || t < at || t - at > KEEP_MS) return null
        if (p.getString(name + WHO, "") != who) return null
        val player = p.getString(name + PLAYER, null)?.takeIf { it.isNotBlank() } ?: return null
        return PlayerConfig(
            player,
            p.getInt(name + STS, 0).takeIf { it > 0 },
            p.getString(name + VISITOR, null)?.takeIf { it.isNotBlank() },
            p.getString(name + VERSION, null)?.takeIf { it.isNotBlank() },
            p.getString(name + FLAGS, null)?.takeIf { it.isNotBlank() },
        )
    }

    private fun write(login: Boolean, who: String, config: PlayerConfig) {
        // Without the player's address there's nothing worth keeping: let the next ask try again.
        val player = config.playerUrl?.takeIf { it.isNotBlank() } ?: return
        val name = if (login) IN else OUT
        prefs()?.edit {
            putLong(name + AT, now())
            putString(name + WHO, who)
            putString(name + PLAYER, player)
            putInt(name + STS, config.signatureTimestamp ?: 0)
            putString(name + VISITOR, config.visitorData)
            putString(name + VERSION, config.clientVersion)
            putString(name + FLAGS, config.encryptedHostFlags)
        }
    }

    private fun digest(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private companion object {
        /** A few hours: well inside the days a player stays current, long enough to cover a day's launches. */
        const val KEEP_MS = 6L * 60 * 60 * 1000
        const val OUT = "page_out_"
        const val IN = "page_in_"
        const val AT = "at"
        const val WHO = "who"
        const val PLAYER = "player"
        const val STS = "sts"
        const val VISITOR = "visitor"
        const val VERSION = "version"
        const val FLAGS = "flags"
        val KEYS = listOf(AT, WHO, PLAYER, STS, VISITOR, VERSION, FLAGS)
    }
}
