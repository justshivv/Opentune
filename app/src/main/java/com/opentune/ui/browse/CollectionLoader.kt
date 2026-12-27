package com.opentune.ui.browse

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.opentune.data.Collection
import com.opentune.data.ContentFilter
import com.opentune.data.MusicRepository
import com.opentune.data.library.CachedCollection
import com.opentune.data.library.LibraryCache
import com.opentune.data.model.UiState
import com.opentune.ui.friendlyError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * An album or playlist page's songs. Partial pages belong to the ViewModel, so rotating never
 * loses an in-flight page.
 *
 * A page kept on the phone ([LibraryCache], Settings › Cache playlists) opens whole, its count
 * and length final from the start, and is then read again quietly: the list is replaced only
 * if something changed, and only once every page of it is in, so it never shrinks to the first
 * page and grows again. One checked in the last [RECHECK_MS] isn't read again unless asked.
 */
internal class CollectionLoader(
    private val browseId: String,
    private val owner: String,
    private val fetch: suspend ((Collection) -> Unit) -> Collection = { progress -> MusicRepository.collection(browseId, progress) },
    private val cached: suspend () -> CachedCollection? = {
        withContext(Dispatchers.IO) { LibraryCache.snapshot(browseId, owner)?.filtered() }
    },
    peek: () -> CachedCollection? = { LibraryCache.peek(browseId, owner)?.filtered() },
    private val now: () -> Long = System::currentTimeMillis,
) : ViewModel() {
    // Seeded from the session's memory: a playlist opened before in this
    // session paints in its first frame, with no skeleton at all.
    private val seed = peek()
    private val _preview = MutableStateFlow(seed?.collection)
    val preview = _preview.asStateFlow()
    private val _state = MutableStateFlow<UiState<Collection>>(seed?.let { UiState.Success(it.collection) } ?: UiState.Loading)
    val state = _state.asStateFlow()
    private var job: Job? = null

    /** The preview is a whole list (kept, or read to its end), not the first pages of one. */
    private var complete = seed != null

    /** When the list shown was last read from YouTube Music; 0 for unknown. */
    private var checkedAt = seed?.savedAt ?: 0L

    init { reload(force = false) }

    /**
     * Reads the page again. [force] (Refresh, Retry) always goes to YouTube Music, past the copy
     * kept, which it then replaces; otherwise a whole list checked moments ago is left as it is.
     */
    fun reload(force: Boolean = true) {
        job?.cancel()
        job = viewModelScope.launch {
            try {
                if (_preview.value == null) {
                    cached()?.let {
                        _preview.value = it.collection
                        complete = true
                        checkedAt = it.savedAt
                    }
                }
                val shown = _preview.value
                if (shown != null && complete) {
                    _state.value = UiState.Success(shown)
                    if (!force && checkedAt > 0 && now() - checkedAt in 0 until RECHECK_MS) return@launch
                } else {
                    _state.value = UiState.Loading
                }
                // Keep a complete list steady while refreshing. A new first page must not
                // shrink a 400-song list back to 100 and force it to grow again on every visit.
                val keepComplete = complete
                val read = fetch { if (!keepComplete) _preview.value = it }
                checkedAt = now()
                complete = true
                // Unchanged: the same list stays, so nothing on the page is drawn again.
                if (read != _preview.value) _preview.value = read
                _state.value = UiState.Success(_preview.value ?: read)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val shown = _preview.value
                // A quiet check that couldn't reach YouTube Music leaves the whole list as it was.
                _state.value = if (complete && shown != null && !force) UiState.Success(shown) else UiState.Error(friendlyError(e))
            }
        }
    }

    companion object {
        /** A page read whole this recently isn't read again just for being opened. */
        const val RECHECK_MS = 2 * 60 * 1000L
    }
}

private fun CachedCollection.filtered() = copy(collection = collection.copy(songs = ContentFilter.songs(collection.songs)))

/**
 * What an album or playlist page shows. While its pages are still coming in, the first ones can be
 * browsed, but Play and Shuffle wait for the rest: a queue started early held only those songs.
 * If the rest fail to load, they work with the songs there are.
 */
internal class CollectionPresentation(preview: Collection?, result: UiState<Collection>) {
    // The two flows may reach Compose in different frames. Always prefer the finished list.
    val state: UiState<Collection> = if (result is UiState.Success) result else preview?.let { UiState.Success(it) } ?: result
    val canStartQueue = result !is UiState.Loading && (state as? UiState.Success)?.data?.songs?.isNotEmpty() == true
}
