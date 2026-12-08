package com.opentune.data.library

import android.content.Context
import androidx.core.content.edit
import com.opentune.data.innertube.Innertube
import com.opentune.data.innertube.InnertubeParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * The year each album came out, for sorting a list's songs by release date. A song carries its
 * album's id but no date, so each album's page is asked once and its year kept for good.
 * An album with no year on its page is kept as 0, so it isn't asked again; a failed request
 * isn't kept, and is asked again next time.
 */
object ReleaseYears {
    private const val PREFS = "release-years"
    private const val AT_ONCE = 4

    private val _known = MutableStateFlow<Map<String, Int>>(emptyMap())
    /** Album id to year, 0 where the album's page gave none. */
    val known: StateFlow<Map<String, Int>> = _known.asStateFlow()

    @Volatile private var loaded = false

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val saved = prefs(context).all.mapNotNull { (id, year) -> (year as? Int)?.let { id to it } }.toMap()
            _known.update { saved + it }
            loaded = true
        }
    }

    /** Whether [albumId] is an album page that can be asked for its year. */
    fun askable(albumId: String?): Boolean = albumId != null && albumId.startsWith("MPRE")

    /** Looks up the years not known yet for [albumIds]; those found arrive in [known]. */
    suspend fun load(context: Context, albumIds: Collection<String?>) {
        ensureLoaded(context)
        val wanted = albumIds.filterNotNull().filter(::askable).distinct().filter { it !in _known.value }
        if (wanted.isEmpty()) return
        val gate = Semaphore(AT_ONCE)
        coroutineScope {
            wanted.map { id ->
                async {
                    gate.withPermit {
                        val year = try {
                            InnertubeParser.parseBrowseHeader(Innertube.browse(id))?.subtitle?.let(::yearOf) ?: 0
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            return@withPermit
                        }
                        _known.update { it + (id to year) }
                        prefs(context).edit { putInt(id, year) }
                    }
                }
            }.awaitAll()
        }
    }

    /** The year in an album page's line, "Album • Sela • 2019"; null without one. */
    fun yearOf(subtitle: String): Int? =
        subtitle.split('•').map { it.trim() }.lastOrNull { it.length == 4 && it.all(Char::isDigit) }
            ?.toInt()?.takeIf { it in 1900..2100 }
}
