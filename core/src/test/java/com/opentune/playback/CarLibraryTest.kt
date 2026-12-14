package com.opentune.playback

import android.app.Application
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class CarLibraryTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val car = CarLibrary(context)
    private val songs = listOf(
        Song("aaaaaaaaaa1", "First", "One", "https://lh3.googleusercontent.com/a=w60-h60"),
        Song("bbbbbbbbbb2", "Second", "Two", null),
        Song("cccccccccc3", "Third", "Three", null),
    )

    @Before
    fun likeSongs() {
        LibraryStore.init(context)
        // setLiked puts each newest first, so like in reverse to keep the order.
        songs.reversed().forEach { LibraryStore.setLiked(it, true) }
    }

    @Test
    fun rootHasFourTabsWithIcons() = runBlocking {
        val tabs = car.children(CarLibrary.ROOT, null)
        assertEquals(listOf(CarLibrary.HOME, CarLibrary.LIBRARY, CarLibrary.PODCASTS, CarLibrary.DOWNLOADS), tabs.map { it.mediaId })
        assertTrue(tabs.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
        // Android Auto draws a tab's icon from a resource URI.
        assertTrue(tabs.all { it.mediaMetadata.artworkUri?.scheme == "android.resource" })
    }

    @Test
    fun libraryIsAGridWhoseTilesAllHaveArt() = runBlocking {
        val tab = car.children(CarLibrary.ROOT, null).single { it.mediaId == CarLibrary.LIBRARY }
        assertEquals(
            androidx.media3.session.MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_GRID_ITEM,
            tab.mediaMetadata.extras?.getInt(androidx.media3.session.MediaConstants.EXTRAS_KEY_CONTENT_STYLE_BROWSABLE),
        )
        LibraryStore.createPlaylist("Empty")
        val tiles = car.libraryItems()
        // Downloads is a tab of its own now.
        assertTrue(tiles.none { it.mediaId == CarLibrary.DOWNLOADS })
        // A grid tile with no artwork shows Android Auto's broken-image triangle.
        assertTrue(tiles.all { it.mediaMetadata.artworkUri != null })
        assertEquals("ic_car_library", tiles.single { it.mediaMetadata.title == "Empty" }.mediaMetadata.artworkUri?.lastPathSegment)
    }

    @Test
    fun downloadedShowsAllThenEachDownloadedList() = runBlocking {
        val done = com.opentune.data.download.DownloadState.DONE
        // First and third on the phone; the second still to come.
        songs.forEachIndexed { i, s ->
            val ref = com.opentune.data.library.SongRef(s.videoId, s.title, s.artist, s.thumbnailUrl)
            com.opentune.data.download.Downloads.put(s.videoId) {
                com.opentune.data.download.DownloadEntry(ref, if (i == 1) com.opentune.data.download.DownloadState.QUEUED else done, addedAt = i.toLong())
            }
        }
        com.opentune.data.download.DownloadedLists.save("PLmix", "Road trip", "", null, songs.map { it.videoId })
        // One picked on its own: too few to show as a list, as on the app's Downloads page.
        com.opentune.data.download.DownloadedLists.noteSongs("PLfew", "Few", "", null, songs.take(1).map { it.videoId })
        try {
            val tiles = car.children(CarLibrary.DOWNLOADS, null)
            assertEquals(listOf(CarLibrary.DOWNLOADS_ALL, "${CarLibrary.DOWNLOADED_LIST}PLmix"), tiles.map { it.mediaId })
            assertTrue(tiles.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.artworkUri != null })
            // A list opens to its downloaded songs, in its own order.
            val list = car.children("${CarLibrary.DOWNLOADED_LIST}PLmix", null)
            assertEquals(listOf(songs[0], songs[2]).map { "${CarLibrary.DOWNLOADED_LIST}PLmix|${it.videoId}" }, list.map { it.mediaId })
        } finally {
            com.opentune.data.download.DownloadedLists.remove("PLmix")
            com.opentune.data.download.DownloadedLists.remove("PLfew")
            songs.forEach { s -> com.opentune.data.download.Downloads.put(s.videoId) { it!!.copy(state = com.opentune.data.download.DownloadState.FAILED) } }
        }
    }

    @Test
    fun aFeedShowsCoverIsOneTheCarMayFetch() {
        // Followed podcast feeds keep their covers on Apple's or the feed's own host.
        val cover = "https://example.org/show.jpg"
        val uri = CarArtwork.uriFor(context, null, cover)
        assertEquals("content", uri?.scheme)
        assertTrue(CarArtwork.wasIssued(uri!!.getQueryParameter("u")!!))
        assertTrue(!CarArtwork.wasIssued("https://example.org/other.jpg"))
    }

    @Test
    fun libraryOpensLiked() = runBlocking {
        val library = car.children(CarLibrary.LIBRARY, null)
        assertEquals(CarLibrary.LIKED, library.first().mediaId)
        val liked = car.children(CarLibrary.LIKED, null)
        assertEquals(songs.map { "${CarLibrary.LIKED}|${it.videoId}" }, liked.map { it.mediaId })
        assertTrue(liked.all { it.mediaMetadata.isPlayable == true })
        // Artwork goes through the app's content provider, which Android Auto can read.
        assertEquals("content", liked.first().mediaMetadata.artworkUri?.scheme)
    }

    @Test
    fun tappingASongQueuesItsListFromThere() = runBlocking {
        val tapped = car.children(CarLibrary.LIKED, null)[1]
        val queue = car.resolve(listOf(tapped), 0, 0L)
        assertEquals(songs.map { it.videoId }, queue.mediaItems.map { it.mediaId })
        assertEquals(1, queue.startIndex)
        // Plain queue items, as the app's own player builds them.
        assertEquals("opentune", queue.mediaItems[1].localConfiguration?.uri?.scheme)
    }

    @Test
    fun aSongFromALooseRowPlaysAloneForItsRadio() {
        // Home's rows (Quick picks, Listen again), Recent and search results: the tapped song alone,
        // so its radio comes next rather than the row's other, unrelated songs.
        for (parent in listOf("${CarLibrary.HOME_SHELF}0", "${CarLibrary.HOME_SHELF}11", CarLibrary.RECENT, CarLibrary.SEARCH, "podcast-new", "podcast-show:MPSPx")) {
            val (queue, start) = car.queueFor(parent, songs, 1)
            assertEquals(parent, listOf(songs[1]), queue)
            assertEquals(parent, 0, start)
        }
    }

    @Test
    fun aSongFromAListPlaysOnThroughTheList() {
        for (parent in listOf(CarLibrary.LIKED, CarLibrary.DOWNLOADS_ALL, "${CarLibrary.DOWNLOADED_LIST}PLx", CarLibrary.RADIO, "playlist:p1", "collection:MPREb_x", "artist:UCx", "server-album:7")) {
            val (queue, start) = car.queueFor(parent, songs, 2)
            assertEquals(parent, songs, queue)
            assertEquals(parent, 2, start)
        }
    }

    @Test
    fun tappingARecentSongQueuesItAlone() = runBlocking {
        History.init(context)
        // The same songs as Liked, so the voice request's test finds the same ones either way.
        History.importJson(JsonArray(songs.mapIndexed { i, s ->
            buildJsonObject {
                put("videoId", s.videoId); put("title", s.title); put("artist", s.artist)
                put("playedAt", System.currentTimeMillis() - i * 60_000L); put("listenedMs", 200_000L)
            }
        }))
        val tapped = car.children(CarLibrary.RECENT, null).first { it.mediaId.endsWith(songs[1].videoId) }
        val queue = car.resolve(listOf(tapped), 0, 0L)
        assertEquals(listOf(songs[1].videoId), queue.mediaItems.map { it.mediaId })
        assertEquals(0, queue.startIndex)
    }

    @Test
    fun appItemsPassThroughWithTheirUri() = runBlocking {
        val fromApp = MediaItem.Builder().setMediaId(songs[0].videoId)
            .setMediaMetadata(MediaMetadata.Builder().setTitle("First").build()).build()
        val queue = car.resolve(listOf(fromApp, fromApp), 1, 5_000L)
        assertEquals(listOf(songs[0].videoId, songs[0].videoId), queue.mediaItems.map { it.mediaId })
        assertEquals(1, queue.startIndex)
        assertEquals(5_000L, queue.startPositionMs)
        assertEquals("opentune", queue.mediaItems[0].localConfiguration?.uri?.scheme)
    }

    @Test
    fun blankVoiceRequestPlaysLikedWithoutHistory() = runBlocking {
        val spoken = MediaItem.Builder()
            .setRequestMetadata(MediaItem.RequestMetadata.Builder().setSearchQuery("").build())
            .build()
        val queue = car.resolve(listOf(spoken), 0, 0L)
        assertEquals(songs.map { it.videoId }.toSet(), queue.mediaItems.map { it.mediaId }.toSet())
    }
}
