package com.opentune.playback

import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.history.History
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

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
        assertEquals("symbol_library_music_rounded", tiles.single { it.mediaMetadata.title == "Empty" }.mediaMetadata.artworkUri?.lastPathSegment)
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
            // An id from before the tab (`downloads|<id>`) still plays on through every download, newest first.
            val legacy = MediaItem.Builder().setMediaId("${CarLibrary.DOWNLOADS}|${songs[0].videoId}").build()
            val queue = CarLibrary(context).resolve(listOf(legacy), 0, 0L)
            // (Other tests may leave downloads of their own in the store, so the whole list is read from it.)
            val all = com.opentune.data.download.Downloads.doneNow().sortedByDescending { it.addedAt }.map { it.song.videoId }
            assertEquals(all, queue.mediaItems.map { it.mediaId })
            assertTrue(all.indexOf(songs[2].videoId) < all.indexOf(songs[0].videoId))
            assertEquals(all.indexOf(songs[0].videoId), queue.startIndex)
        } finally {
            com.opentune.data.download.DownloadedLists.remove("PLmix")
            com.opentune.data.download.DownloadedLists.remove("PLfew")
            songs.forEach { s -> com.opentune.data.download.Downloads.put(s.videoId) { it!!.copy(state = com.opentune.data.download.DownloadState.FAILED) } }
        }
    }

    /** A fixed podcast library: one episode under way, one new, one show followed. */
    private class FakePodcasts(
        val shows: List<PodcastShow> = listOf(PodcastShow("MPSPshow", "The Show", "Host", "https://lh3.googleusercontent.com/show")),
    ) : PodcastSource {
        val started = PodcastEpisode("epStarted01", "Part one", "The Show", "MPSPshow", "https://lh3.googleusercontent.com/e1")
        val fresh = PodcastEpisode("epFreshNew2", "Part two", "The Show", "MPSPshow", "https://lh3.googleusercontent.com/e2")
        override fun following() = shows
        override fun inProgress() = listOf(started)
        // The newest of the show is also the one under way; it's listed once, under Continue listening.
        override suspend fun latest() = listOf(fresh, started)
        override suspend fun toTry() = listOf(PodcastShow("MPSPtry", "Try me"))
        override suspend fun episodesOf(browseId: String) = if (browseId == "MPSPshow") listOf(fresh, started) else emptyList()
    }

    @Test
    fun podcastsListCarryOnThenNewThenShows() = runBlocking {
        val fake = FakePodcasts()
        car.podcasts = fake
        val items = car.podcastItems()
        assertEquals(
            listOf(
                "${CarLibrary.PODCAST_CONTINUE}|${fake.started.videoId}",
                "${CarLibrary.PODCAST_NEW}|${fake.fresh.videoId}",
                "${CarLibrary.PODCAST_SHOW}MPSPshow",
            ),
            items.map { it.mediaId },
        )
        assertTrue(items.take(2).all { it.mediaMetadata.isPlayable == true })
        assertEquals(MediaMetadata.MEDIA_TYPE_PODCAST, items[2].mediaMetadata.mediaType)
        // Following none: shows to try instead.
        car.podcasts = FakePodcasts(shows = emptyList())
        assertEquals("${CarLibrary.PODCAST_SHOW}MPSPtry", car.podcastItems().last().mediaId)
    }

    @Test
    fun aShowListsItsEpisodes() = runBlocking {
        val fake = FakePodcasts()
        car.podcasts = fake
        val episodes = car.showItems("${CarLibrary.PODCAST_SHOW}MPSPshow")
        assertEquals(listOf(fake.fresh, fake.started).map { "${CarLibrary.PODCAST_SHOW}MPSPshow|${it.videoId}" }, episodes.map { it.mediaId })
        assertTrue(episodes.all { it.mediaMetadata.mediaType == MediaMetadata.MEDIA_TYPE_PODCAST_EPISODE })
    }

    @Test
    fun aNewEpisodeTappedAfterARestartStillKeepsItsPlace() = runBlocking {
        // A new CarLibrary is the app after a restart: nothing listed yet, as when Android Auto
        // plays an episode row it still shows from before.
        val fresh = CarLibrary(context).apply { podcasts = FakePodcasts() }
        val tapped = MediaItem.Builder().setMediaId("${CarLibrary.PODCAST_NEW}|epFreshNew2").build()
        val queue = fresh.resolve(listOf(tapped), 0, 0L)
        assertEquals(listOf("epFreshNew2"), queue.mediaItems.map { it.mediaId })
        assertEquals("Part two", queue.mediaItems.single().mediaMetadata.title.toString())
        assertTrue(Podcasts.isEpisode("epFreshNew2"))
    }

    @Test
    fun savedNewRowResumesAfterMovingToContinue() = runBlocking {
        val fake = FakePodcasts()
        val episode = fake.started
        Podcasts.starting(episode)
        Podcasts.savePosition(episode.videoId, 65_000L, 600_000L)
        val restarted = CarLibrary(context).apply { podcasts = fake }
        val tapped = MediaItem.Builder().setMediaId("${CarLibrary.PODCAST_NEW}|${episode.videoId}").build()
        val queue = restarted.resolve(listOf(tapped), 0, 0L)
        assertEquals(episode.videoId, queue.mediaItems.single().mediaId)
        assertEquals(episode.title, queue.mediaItems.single().mediaMetadata.title.toString())
        assertTrue(Podcasts.isEpisode(episode.videoId))
        assertEquals(65_000L, queue.startPositionMs)
        val initial = Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        assertTrue(!CarLibrary.hasExplicitEpisodeStart(queue.mediaItems.single(), initial))
        val early = restarted.resolve(listOf(tapped), 0, 2_000L)
        assertEquals(2_000L, early.startPositionMs)
        assertTrue(CarLibrary.hasExplicitEpisodeStart(early.mediaItems.single(), initial))
        assertTrue(!CarLibrary.hasExplicitEpisodeStart(early.mediaItems.single(), Player.MEDIA_ITEM_TRANSITION_REASON_SEEK))
        assertEquals(90_000L, restarted.resolve(listOf(tapped), 0, 90_000L).startPositionMs)
    }

    @Test
    fun playbackServiceKeepsAnExplicitStartInsideTheResumeWindow() = runBlocking {
        AppSettings.init(context)
        val settings = AppSettings.playback.value
        AppSettings.updatePlayback { it.copy(autoplay = false, preloadUpcoming = false, sponsorBlock = false, pauseListeningHistory = true) }
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val episode = FakePodcasts().started
            Podcasts.starting(episode)
            Podcasts.savePosition(episode.videoId, 65_000L, 600_000L)
            val tapped = MediaItem.Builder().setMediaId("${CarLibrary.PODCAST_NEW}|${episode.videoId}").build()
            val early = car.resolve(listOf(tapped), 0, 2_000L)
            val carInfo = MediaSession.ControllerInfo.createTestOnlyControllerInfo("car", 0, 0, 0, 0, true, Bundle.EMPTY, true)
            val player = service.get().onGetSession(carInfo)!!.player
            player.setMediaItems(early.mediaItems, early.startIndex, early.startPositionMs)
            assertEquals(2_000L, player.currentPosition)
        } finally {
            service.destroy()
            AppSettings.updatePlayback { settings }
        }
    }

    @Test
    fun allDestinationsRemainReachableWhenTabsAreLimited() = runBlocking {
        val browser = MediaSession.ControllerInfo.createTestOnlyControllerInfo("car", 0, 0, 0, 0, true, Bundle.EMPTY, true)
        val all = listOf(CarLibrary.HOME, CarLibrary.LIBRARY, CarLibrary.PODCASTS, CarLibrary.DOWNLOADS)
        for (limit in listOf(1, 2, 3, 4, 2, 0)) {
            car.rootRequested(browser, Bundle().apply { putInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, limit) })
            val tabs = car.children(CarLibrary.ROOT, browser)
            assertEquals(if (limit == 0) 4 else limit, tabs.size)
            val folder = if (limit == 1) tabs.single().mediaId else CarLibrary.LIBRARY
            val visible = (tabs + car.children(folder, browser)).map { it.mediaId }.filter { it in all }
            assertEquals(all, visible)
            val downloads = car.children(visible.last(), browser)
            assertEquals(CarLibrary.DOWNLOADS_ALL, downloads.first().mediaId)
        }
    }

    @Test
    fun theRootIsTrimmedToWhatABrowserCanShow() {
        assertEquals(4, car.rootTabs(0).size)
        assertEquals(listOf(CarLibrary.HOME, CarLibrary.LIBRARY, CarLibrary.PODCASTS), car.rootTabs(3).map { it.mediaId })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun invalidArtworkIsNeverPublishedAndCanBeRetried() {
        val file = java.io.File(context.cacheDir, "test-cover")
        fun cache(bytes: ByteArray, type: String) =
            bytes.toResponseBody(type.toMediaType()).use { ArtworkProvider.cacheImage(it, file) }
        val cover = java.io.ByteArrayOutputStream().apply {
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        try {
            assertNull(cache("<html>error</html>".toByteArray(), "image/jpeg"))
            assertNull(cache(cover.copyOf(16), "image/png"))
            assertNull(cache(cover, "text/plain"))
            assertTrue(!file.exists())
            assertEquals(file, cache(cover, "application/octet-stream"))
            assertTrue(file.readBytes().contentEquals(cover))
            assertEquals(file, cache(cover, "image/png"))
        } finally {
            file.delete()
        }
    }

    @Test
    fun artworkBiggerThanTheCapIsRefused() {
        assertTrue(ArtworkProvider.fitsCover(4096, 4096))
        assertTrue(!ArtworkProvider.fitsCover(4097, 4096))
        assertTrue(!ArtworkProvider.fitsCover(0, 16))
        assertTrue(!ArtworkProvider.fitsCover(Int.MAX_VALUE, Int.MAX_VALUE))
        val out = java.io.ByteArrayOutputStream()
        assertTrue(ArtworkProvider.copyCapped(ByteArray(10).inputStream(), out, 10))
        assertEquals(10, out.size())
        assertTrue(!ArtworkProvider.copyCapped(ByteArray(11).inputStream(), java.io.ByteArrayOutputStream(), 10))
    }

    @Test
    fun anUntypedCoverIsKeptOnlyIfItStartsAsAnImage() {
        fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        assertTrue(ArtworkProvider.isImageHeader(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertTrue(ArtworkProvider.isImageHeader(bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A)))
        assertTrue(ArtworkProvider.isImageHeader("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray()))
        assertTrue(!ArtworkProvider.isImageHeader("<html><body>".toByteArray()))
        assertTrue(!ArtworkProvider.isImageHeader("RIFF\u0000\u0000\u0000\u0000WAVE".toByteArray()))
        assertTrue(!ArtworkProvider.isImageHeader(ByteArray(0)))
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
