package com.opentune.ui.browse

import com.opentune.data.Collection
import com.opentune.data.library.CachedCollection
import com.opentune.data.model.Song
import com.opentune.data.model.UiState
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class CollectionLoaderTest {
    private val first = Collection("VLmix", "Chill mix", "", null, listOf(Song("one", "First", "Artist", null)))
    private val whole = first.copy(songs = (1..250).map { Song("s$it", "Song $it", "Artist", null, "3:00") })
    private val now = 10_000_000L
    private fun kept(c: Collection, ago: Long) = CachedCollection(c, now - ago)

    private fun loader(
        fetch: suspend ((Collection) -> Unit) -> Collection,
        cached: CachedCollection? = null,
        peek: CachedCollection? = null,
    ) = CollectionLoader("VLmix", "test", fetch = fetch, cached = { cached }, peek = { peek }, now = { now })

    @Test fun previewIsVisibleButListPlaybackWaitsForAll1400Tracks() {
        val all = first.copy(songs = (1..1400).map { Song("s$it", "Song $it", "Artist", null) })
        val preview = all.copy(songs = all.songs.take(100))
        val pending = CollectionPresentation(preview, UiState.Loading)
        assertSame(preview, (pending.state as UiState.Success).data)
        assertFalse(pending.canStartQueue)

        // The result may reach the screen before the last preview emission.
        val ready = CollectionPresentation(preview, UiState.Success(all))
        assertTrue(ready.canStartQueue)
        assertSame(all, (ready.state as UiState.Success).data)
    }

    @Test fun failedContinuationLeavesThePreviewToPlayAndRetry() {
        val page = CollectionPresentation(first, UiState.Error("Timed out"))
        assertSame(first, (page.state as UiState.Success).data)
        assertTrue(page.canStartQueue)
        // Nothing read at all: there's only the error to show.
        assertFalse(CollectionPresentation(null, UiState.Error("Timed out")).canStartQueue)
    }

    @Test fun firstTracksAreUsableWhileLaterPagesArePending() {
        val later = CompletableDeferred<Collection>()
        val loader = loader(fetch = { progress -> progress(first); later.await() })
        ShadowLooper.idleMainLooper()
        assertEquals(first, loader.preview.value)
        assertTrue(loader.state.value is UiState.Loading)
        val complete = first.copy(songs = first.songs + Song("two", "Second", "Artist", null))
        later.complete(complete)
        ShadowLooper.idleMainLooper()
        assertEquals(complete, loader.preview.value)
        assertTrue(loader.state.value is UiState.Success)
    }

    @Test fun continuationFailureKeepsTracksAndCanBeRetried() {
        var attempts = 0
        val later = CompletableDeferred<Collection>()
        val loader = loader(fetch = { progress ->
            progress(first)
            if (attempts++ == 0) later.await() else first
        })
        ShadowLooper.idleMainLooper()
        later.completeExceptionally(java.io.IOException("Page timed out"))
        ShadowLooper.idleMainLooper()
        assertEquals(first, loader.preview.value)
        assertTrue(loader.state.value is UiState.Error)
        loader.reload()
        ShadowLooper.idleMainLooper()
        assertTrue(loader.state.value is UiState.Success)
        assertEquals(2, attempts)
    }

    @Test fun aPageCheckedMomentsAgoOpensWholeWithoutReadingItsPages() {
        var requests = 0
        val loader = loader(fetch = { requests++; whole }, cached = kept(whole, ago = 30_000))
        ShadowLooper.idleMainLooper()
        assertEquals(0, requests)
        assertEquals(250, loader.preview.value?.songs?.size)
        assertEquals(whole, (loader.state.value as UiState.Success).data)
    }

    @Test fun aKeptPageOpensWholeAndIsCheckedQuietlyWithoutShrinking() {
        val finished = CompletableDeferred<Collection>()
        val seen = mutableListOf<Int?>()
        val loader = loader(fetch = { page -> page(first); finished.await() }, cached = kept(whole, ago = 60 * 60_000L))
        ShadowLooper.idleMainLooper()
        // Whole from the start, its count final: Play and Shuffle have every song.
        seen += loader.preview.value?.songs?.size
        assertTrue(loader.state.value is UiState.Success)
        finished.complete(whole.copy())
        ShadowLooper.idleMainLooper()
        seen += loader.preview.value?.songs?.size
        assertEquals(listOf<Int?>(250, 250), seen)
        // Nothing changed: the very same list stays, so nothing is drawn again.
        assertSame(whole, loader.preview.value)
    }

    @Test fun aChangeFoundByTheCheckReplacesTheListInItsNewOrder() {
        val changed = whole.copy(songs = listOf(Song("new", "Brand new", "Artist", null)) + whole.songs.reversed())
        val loader = loader(fetch = { page -> page(first); changed }, cached = kept(whole, ago = 60 * 60_000L))
        ShadowLooper.idleMainLooper()
        assertEquals(changed.songs.map { it.videoId }, loader.preview.value?.songs?.map { it.videoId })
        assertEquals(changed, (loader.state.value as UiState.Success).data)
    }

    @Test fun aCheckThatCantConnectLeavesTheListAsItWas() {
        val loader = loader(fetch = { throw java.io.IOException("offline") }, cached = kept(whole, ago = 60 * 60_000L))
        ShadowLooper.idleMainLooper()
        assertSame(whole, loader.preview.value)
        // No "Some tracks couldn't load" under a list that is whole.
        assertTrue(loader.state.value is UiState.Success)
    }

    @Test fun refreshGoesPastTheCopyKept() {
        var requests = 0
        val refreshed = whole.copy(title = "Updated mix")
        val loader = loader(fetch = { requests++; refreshed }, cached = kept(whole, ago = 10_000))
        ShadowLooper.idleMainLooper()
        assertEquals(0, requests)
        loader.reload()
        ShadowLooper.idleMainLooper()
        assertEquals(1, requests)
        assertEquals(refreshed, loader.preview.value)
    }

    @Test fun aPageInThisSessionsMemoryPaintsInTheFirstFrame() {
        val loader = loader(fetch = { error("not read") }, peek = kept(whole, ago = 5_000))
        // Before anything has run.
        assertSame(whole, loader.preview.value)
        assertTrue(loader.state.value is UiState.Success)
    }

    @Test fun aCopyChangedHereIsCheckedWhenOpened() {
        var requests = 0
        val loader = loader(fetch = { requests++; whole }, cached = CachedCollection(whole, savedAt = 0L))
        ShadowLooper.idleMainLooper()
        assertEquals(1, requests)
    }

    @Test fun offTheListGrowsAsItsPagesArrive() {
        // With Cache playlists off nothing is kept, so the page reads as it always did.
        val later = CompletableDeferred<Collection>()
        val loader = loader(fetch = { page -> page(first); later.await() }, cached = null, peek = null)
        ShadowLooper.idleMainLooper()
        assertEquals(1, loader.preview.value?.songs?.size)
        later.complete(whole)
        ShadowLooper.idleMainLooper()
        assertEquals(250, loader.preview.value?.songs?.size)
    }
}
