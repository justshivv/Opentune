package com.opentune.ui.components

import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.size.Size
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class OneFetchPerImageTest {
    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()
    private val cover = "https://yt3.googleusercontent.com/abc=w1200-h1200-l90-rj"

    /** The rest of Coil, for one request: counts how many are inside at once, and waits to be let go. */
    private inner class Rest(data: Any, private val release: CompletableDeferred<Unit>? = null) : Interceptor.Chain {
        override val request: ImageRequest = ImageRequest.Builder(context).data(data).build()
        override val size: Size = Size.ORIGINAL
        override fun withRequest(request: ImageRequest): Interceptor.Chain = this
        override fun withSize(size: Size): Interceptor.Chain = this
        override suspend fun proceed(): ImageResult {
            inside++
            most = maxOf(most, inside)
            entered++
            release?.await()
            inside--
            return ErrorResult(null, request, IllegalStateException("not fetched in a test"))
        }
    }

    private var inside = 0
    private var most = 0
    private var entered = 0

    /** Four asks for a song's cover at once used to be four downloads of it. */
    @Test fun theSamePictureIsFetchedOneAskAtATime() = runBlocking {
        val gate = OneFetchPerImage()
        val release = CompletableDeferred<Unit>()
        val asks = List(4) { async { gate.intercept(Rest(cover, release)) } }
        yield()
        // One is fetching; the other three are waiting for it rather than fetching too.
        assertEquals(1, entered)
        release.complete(Unit)
        asks.awaitAll()
        assertEquals(4, entered)
        assertEquals(1, most)
    }

    @Test fun differentPicturesDoNotWaitOnEachOther() = runBlocking {
        val gate = OneFetchPerImage()
        val release = CompletableDeferred<Unit>()
        val asks = listOf(cover, cover.replace("abc", "xyz"), cover.replace("w1200-h1200", "w160-h160"))
            .map { async { gate.intercept(Rest(it, release)) } }
        yield()
        assertEquals(3, entered)
        release.complete(Unit)
        asks.awaitAll()
        assertEquals(3, most)
    }

    @Test fun whatIsNotDownloadedIsNeverHeldUp() = runBlocking {
        val gate = OneFetchPerImage()
        val release = CompletableDeferred<Unit>()
        val asks = List(2) { async { gate.intercept(Rest("file:///data/user/0/com.opentune/files/cover.jpg", release)) } }
        yield()
        assertEquals(2, entered)
        release.complete(Unit)
        asks.awaitAll()
    }

    @Test fun anAskThatGivesUpLetsTheNextThrough() = runBlocking {
        val gate = OneFetchPerImage()
        val stuck = CompletableDeferred<Unit>()
        val first = async { gate.intercept(Rest(cover, stuck)) }
        yield()
        val second = async { gate.intercept(Rest(cover)) }
        yield()
        assertEquals(1, entered)
        first.cancel()
        second.await()
        assertEquals(2, entered)
    }
}
