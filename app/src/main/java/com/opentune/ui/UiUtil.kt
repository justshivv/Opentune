package com.opentune.ui

import androidx.compose.runtime.Composable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.opentune.data.MusicRepository
import com.opentune.data.model.BrowseType
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.model.UiState
import io.ktor.client.plugins.ResponseException
import java.io.IOException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Something a person can read, rather than a stack of HTML from a refused request. */
fun friendlyError(e: Throwable): String = when (e) {
    is UnknownHostException -> "You're offline. Check your connection and try again."
    is ResponseException -> when (e.response.status.value) {
        403, 429 -> "YouTube Music turned the request away. Wait a moment and try again."
        in 500..599 -> "YouTube Music is having trouble right now."
        else -> com.opentune.i18n.Tr.f("YouTube Music answered with an error ({0}).", e.response.status.value)
    }
    is IOException -> "Network error. Check your connection and try again."
    else -> e.message?.take(160) ?: "Something went wrong."
}

fun formatTime(ms: Long): String {
    val totalSeconds = (ms / 1000).coerceAtLeast(0)
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

fun ShelfItem.toSong(): Song? = videoId?.let {
    // The credit, not the card's first word: "Song • Karan Aujla" played as by "Song", which then
    // looked its lyrics up under that name and found another song's.
    Song(videoId = it, title = title, artist = com.opentune.data.innertube.InnertubeParser.artistFromSubtitle(subtitle), thumbnailUrl = thumbnailUrl, isVideo = video, isExplicit = explicit.takeIf { e -> e })
}

fun ShelfItem.type(): BrowseType? = browseId?.let(MusicRepository::typeOf)

/** The album or playlist page this card opens, which can grow out of its cover; null for anything else. */
fun ShelfItem.opens(): String? = browseId?.takeIf { type().let { it == BrowseType.ALBUM || it == BrowseType.PLAYLIST } }

/** What a long press on this card opens: an album's or playlist's menu, or a song's. Artists have none. */
fun ShelfItem.cardMenu(): com.opentune.ui.components.CardMenu? {
    val type = type()
    val id = browseId
    return when {
        id != null && (type == BrowseType.ALBUM || type == BrowseType.PLAYLIST) ->
            com.opentune.ui.components.CardMenu.ForList(com.opentune.ui.components.MenuList(id, title, subtitle, thumbnailUrl, type))
        id == null -> toSong()?.let { com.opentune.ui.components.CardMenu.ForSong(it) }
        else -> null
    }
}

/**
 * What screens loaded recently, by loader key, so going back to a page shows
 * it at once instead of a spinner. Entries are only a head start: anything
 * older than [FRESH_MS] is shown and then fetched again in the background.
 */
internal object ScreenCache {
    @Synchronized fun clear() { entries.clear() }
    private class Entry(val value: Any?, val at: Long)

    private val entries = object : LinkedHashMap<String, Entry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?) = size > MAX_ENTRIES
    }

    @Synchronized
    fun get(key: String): Pair<Any?, Long>? = entries[key]?.let { it.value to it.at }

    @Synchronized
    fun put(key: String, value: Any?, at: Long = System.currentTimeMillis()) {
        entries[key] = Entry(value, at)
    }

    @Synchronized
    fun invalidate(key: String) { entries[key]?.let { entries[key] = Entry(it.value, 0L) } }

    const val FRESH_MS = 2 * 60 * 1000L

    /**
     * While data is being saved (see [com.opentune.data.DataPolicy]) a page counts as fresh for
     * longer: coming back to it shows what's there rather than fetching it again. Asking to
     * refresh still fetches at once.
     */
    const val SAVING_FRESH_MS = 30 * 60 * 1000L

    /** How old a page may be, right now, before it's quietly fetched again. */
    fun freshMs(): Long = if (com.opentune.data.DataPolicy.saving()) SAVING_FRESH_MS else FRESH_MS

    private const val MAX_ENTRIES = 48
}

/**
 * Loads one thing for a screen, survives rotation, and can be retried or
 * refreshed. [refreshing] is a reload that keeps the old content on screen.
 * A page seen recently starts from [ScreenCache] and refreshes quietly.
 */
class LoaderViewModel<T>(private val key: String, private val load: suspend () -> T, private val saved: suspend () -> T? = { null }) : ViewModel() {
    private val _state = MutableStateFlow<UiState<T>>(UiState.Loading)
    val state = _state.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    val refreshing = _refreshing.asStateFlow()

    init {
        val cached = ScreenCache.get(key)
        if (cached != null) {
            @Suppress("UNCHECKED_CAST")
            _state.value = UiState.Success(cached.first as T)
            if (System.currentTimeMillis() - cached.second > ScreenCache.freshMs()) reload(keepContent = true, quiet = true)
        } else {
            viewModelScope.launch {
                saved()?.let { _state.value = UiState.Success(it) }
                reload(keepContent = true, quiet = true)
            }
        }
    }

    private var loading: kotlinx.coroutines.Job? = null

    /**
     * Loads again. A reload still on its way is called off: the newer one is what's wanted
     * (after an account switch, say), and the older finishing last would put back what it
     * found, and end the newer one's [refreshing] before it was done.
     */
    fun reload(keepContent: Boolean = false, quiet: Boolean = false) {
        loading?.cancel()
        loading = viewModelScope.launch {
            val hasContent = keepContent && _state.value is UiState.Success
            if (hasContent) {
                if (!quiet) _refreshing.value = true
            } else {
                _state.value = UiState.Loading
            }
            _state.value = try {
                UiState.Success(load().also { ScreenCache.put(key, it) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (hasContent) _state.value else UiState.Error(friendlyError(e))
            }
            _refreshing.value = false
        }
    }
}

@Composable
fun <T> rememberLoader(key: String, saved: suspend () -> T? = { null }, load: suspend () -> T): LoaderViewModel<T> =
    viewModel(key = key) { LoaderViewModel(key, load, saved) }
