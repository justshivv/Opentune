package com.opentune.playback

import android.app.Application
import android.graphics.Bitmap
import android.os.Bundle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaConstants
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.MusicRepository
import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.download.DownloadEntry
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.history.History
import com.opentune.data.library.SongRef
import com.opentune.data.model.ShelfItem
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.buffer
import okio.source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
        car.online = { true }
        car.loadBook = { _, _ -> throw IOException("No catalogue") }
        LibraryStore.init(context)
        // setLiked puts each newest first, so like in reverse to keep the order.
        songs.reversed().forEach { LibraryStore.setLiked(it, true) }
    }

    @Test
    fun rootHasFourTabsWithIcons() = runBlocking {
        val tabs = car.children(CarLibrary.ROOT, null)
        assertEquals(listOf(CarLibrary.HOME, CarLibrary.RECENT, CarLibrary.BROWSE, CarLibrary.LIBRARY), tabs.map { it.mediaId })
        assertTrue(tabs.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.isPlayable == false })
        // Android Auto draws a tab's icon from a resource URI.
        assertTrue(tabs.all { it.mediaMetadata.artworkUri?.scheme == "android.resource" })
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun iconsAreWhite() = runBlocking {
        // Robolectric's Windows build can't read a path's ".5" (it wants "0.5").
        assumeNotWindows()
        val rows = car.children(CarLibrary.ROOT, null) + car.libraryItems()
        val icons = rows.mapNotNull { it.mediaMetadata.artworkUri }.filter { it.scheme == "android.resource" }.map { it.lastPathSegment!! }.toSet()
        assertTrue(icons.size > 4)
        icons.forEach { name ->
            val icon = context.getDrawable(context.resources.getIdentifier(name, "drawable", context.packageName))!!
            val bitmap = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
            icon.setBounds(0, 0, 48, 48)
            icon.draw(android.graphics.Canvas(bitmap))
            val solid = (0 until 48 * 48).map { bitmap.getPixel(it % 48, it / 48) }.filter { android.graphics.Color.alpha(it) == 255 }
            assertTrue(name, solid.isNotEmpty() && solid.all { it == android.graphics.Color.WHITE })
        }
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
        assertEquals(listOf(CarLibrary.DOWNLOADS, CarLibrary.LIKED), tiles.take(2).map { it.mediaId })
        // A grid tile with no artwork shows Android Auto's broken-image triangle.
        assertTrue(tiles.all { it.mediaMetadata.artworkUri != null })
        assertEquals(
            MediaConstants.EXTRAS_VALUE_CONTENT_STYLE_CATEGORY_GRID_ITEM,
            tiles.single { it.mediaId == CarLibrary.PODCASTS }.mediaMetadata.extras?.getInt(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_SINGLE_ITEM),
        )
        assertTrue(tiles.any { it.mediaId == CarLibrary.PODCASTS })
        assertTrue(tiles.any { it.mediaId == CarLibrary.BOOKS })
        val playlists = car.children(tiles.single { it.mediaMetadata.title == "Playlists" }.mediaId, null)
        assertTrue(playlists.none { it.mediaId == CarLibrary.LIKED })
        assertTrue(playlists.single { it.mediaMetadata.title == "Empty" }.mediaMetadata.artworkUri != null)
    }

    @Test
    fun downloadedPlaylistsShowMusicAndKeepLegacyIds() = runBlocking {
        val done = com.opentune.data.download.DownloadState.DONE
        // First and third on the phone; the second still to come.
        songs.forEachIndexed { i, s ->
            val ref = com.opentune.data.library.SongRef(s.videoId, s.title, s.artist, s.thumbnailUrl)
            val file = java.io.File(context.cacheDir, s.videoId).apply { writeText("local audio") }
            com.opentune.data.download.Downloads.put(s.videoId) {
                com.opentune.data.download.DownloadEntry(ref, if (i == 1) com.opentune.data.download.DownloadState.QUEUED else done,
                    path = file.path, addedAt = i.toLong())
            }
        }
        com.opentune.data.download.DownloadedLists.save("PLmix", "Road trip", "", null, songs.map { it.videoId })
        // One picked on its own: too few to show as a list, as on the app's Downloads page.
        com.opentune.data.download.DownloadedLists.noteSongs("PLfew", "Few", "", null, songs.take(1).map { it.videoId })
        try {
            val tiles = car.children(CarLibrary.DOWNLOAD_PLAYLISTS, null)
            assertEquals(listOf(CarLibrary.DOWNLOAD_TRACKS, "${CarLibrary.DOWNLOADED_LIST}PLmix"), tiles.map { it.mediaId })
            assertTrue(tiles.all { it.mediaMetadata.isBrowsable == true && it.mediaMetadata.artworkUri != null })
            // A list opens to its downloaded songs, in its own order.
            val list = car.children("${CarLibrary.DOWNLOADED_LIST}PLmix", null).drop(1) // Shuffle
            assertEquals(listOf(songs[0], songs[2]).map { "${CarLibrary.DOWNLOADED_LIST}PLmix|${it.videoId}" }, list.map { it.mediaId })
            // An id from before the tab (`downloads|<id>`) still plays on through every download, newest first.
            val legacy = MediaItem.Builder().setMediaId("${CarLibrary.DOWNLOADS}|${songs[0].videoId}").build()
            val queue = CarLibrary(context).resolve(listOf(legacy), 0, 0L)
            // (Other tests may leave downloads of their own in the store, so the whole list is read from it.)
            val all = com.opentune.data.download.Downloads.doneNow().sortedByDescending { it.addedAt }
                .map { it.song.videoId }.filter { com.opentune.data.download.Downloads.fileFor(it) != null }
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
        override suspend fun latest(previous: List<PodcastEpisode>) = listOf(fresh, started)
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
        val fresh = CarLibrary(context).apply {
            online = { true }
            podcasts = FakePodcasts()
        }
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
        val all = listOf(CarLibrary.HOME, CarLibrary.RECENT, CarLibrary.BROWSE, CarLibrary.LIBRARY)
        for (limit in listOf(1, 2, 3, 4, 2, 0)) {
            car.rootRequested(browser, Bundle().apply { putInt(MediaConstants.EXTRAS_KEY_ROOT_CHILDREN_LIMIT, limit) })
            val tabs = car.children(CarLibrary.ROOT, browser)
            val expected = when (limit) {
                1 -> listOf("browse")
                2 -> listOf(CarLibrary.HOME, CarLibrary.LIBRARY)
                3 -> listOf(CarLibrary.HOME, CarLibrary.RECENT, CarLibrary.LIBRARY)
                else -> all
            }
            assertEquals(expected, tabs.map { it.mediaId })
            if (limit == 1) assertEquals(all, car.children("browse", browser).map { it.mediaId })
            val library = car.children(CarLibrary.LIBRARY, browser).map { it.mediaId }
            val hidden = if (limit in 2..3) all - expected.toSet() else emptyList()
            assertEquals(hidden + CarLibrary.DOWNLOADS, library.take(hidden.size + 1))
            assertEquals(listOf("Playlists", "Albums", "Artists", "Podcasts"),
                car.children(CarLibrary.DOWNLOADS, browser).map { it.mediaMetadata.title.toString() })
        }
    }

    @Test
    fun browseListsAllSourcesAndReusesCachedEpisodesOffline() = runBlocking {
        val fake = FakePodcasts()
        car.podcasts = fake
        car.loadReleases = { listOf(com.opentune.data.model.HomeShelf("Releases",
            listOf(ShelfItem("New", "Artist", null, songs[0].videoId, null)))) }
        car.loadMoods = { listOf(com.opentune.data.model.MoodGenreSection("Relax",
            listOf(com.opentune.data.model.MoodGenre("Acoustic", "FEmusic_moods", "acoustic:1")))) }
        assertEquals(listOf(CarLibrary.RELEASES, CarLibrary.PODCAST_NEW, CarLibrary.MOODS, CarLibrary.RADIO),
            car.children(CarLibrary.BROWSE, null).map { it.mediaId })
        assertEquals("Acoustic", car.children(CarLibrary.MOODS, null).single().mediaMetadata.title)
        assertEquals("New", car.children(CarLibrary.RELEASES, null).single().mediaMetadata.title)
        assertEquals("Part two", car.children(CarLibrary.PODCAST_NEW, null).first().mediaMetadata.title)
        withDownloadedFiles(listOf(fake.fresh.videoId, songs[0].videoId)) {
            car.online = { false }
            assertTrue(car.children(CarLibrary.BROWSE, null).any { it.mediaId == CarLibrary.PODCAST_NEW })
            assertEquals("Part two", car.children(CarLibrary.PODCAST_NEW, null).first().mediaMetadata.title)
            assertEquals("New", car.children(CarLibrary.RELEASES, null).single().mediaMetadata.title)
        }
    }

    @Test
    fun carRadioClearsShuffleForThePhoneAndTheSharedQueue() {
        val phone = PlayerConnection(context)
        SingleSongPlayback.attach(phone)
        try {
            SmartShuffle.startList(songs)
            SmartShuffle.setOn(true)
            assertTrue(SmartShuffle.on.value)
            var queued = emptyList<MediaItem>()
            var playing = false
            var shuffle = true
            val player = java.lang.reflect.Proxy.newProxyInstance(
                Player::class.java.classLoader, arrayOf(Player::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "getShuffleModeEnabled" -> shuffle
                    "setShuffleModeEnabled" -> { shuffle = args!![0] as Boolean; null }
                    "getMediaItemCount" -> 0
                    "setMediaItems" -> { queued = (args!![0] as List<*>).filterIsInstance<MediaItem>(); null }
                    "prepare" -> null
                    "play" -> { playing = true; null }
                    else -> error(method.name)
                }
            } as Player
            player.startSingleSong(songs.first(), "Test radio")
            assertTrue(playing && !shuffle)
            assertEquals(songs.first().videoId, queued.single().mediaId)
            assertEquals("Test radio", phone.source.value)
            assertEquals(ShuffleMode.OFF, phone.shuffleMode.value)
            assertTrue(!SmartShuffle.on.value)
            assertNull(SmartShuffle.origin.value)
        } finally {
            phone.disconnect()
        }
    }

    @Test
    fun independentlyDownloadedAlbumKeepsTiesInInsertionOrder() = runBlocking {
        val ids = listOf("albumLater1", "albumFirst2", "albumFirst3")
        withDownloadedFiles(ids) {
            ids.forEachIndexed { index, id ->
                Downloads.put(id) { entry ->
                    val track = requireNotNull(entry)
                    track.copy(song = track.song.copy(albumName = "Same time"), addedAt = if (index == 0) 2L else 1L)
                }
            }
            val album = car.children(CarLibrary.DOWNLOAD_ALBUMS, null).single { it.mediaMetadata.title == "Same time" }
            val rows = car.children(album.mediaId, null)
            assertEquals(listOf(ids[1], ids[2], ids[0]), rows.map { it.mediaId.substringAfter('|') })
        }
    }

    @Test
    fun unvalidatedNetworkStillTriesFollowedShowsAndEmptyBooksReportsOffline() = runBlocking {
        car.online = { false }
        car.podcasts = FakePodcasts()
        assertEquals(2, car.showItems(CarLibrary.PODCAST_SHOW + "MPSPshow").size)
        assertTrue(runCatching { car.children(CarLibrary.BOOKS, null) }.exceptionOrNull() is IOException)
    }

    @Test
    fun onlyBooksWithAFallbackUseTheShortDeadline() = runBlocking {
        Audiobooks.init(context)
        val calls = mutableListOf<Long>()
        car.loadBook = { _, timeout ->
            calls.add(timeout)
            throw IOException("Offline")
        }
        runCatching { car.children(CarLibrary.BOOK_PAGE + "unopened", null) }
        Audiobooks.save("book:cached/1", 40_000, "Book", "Author")
        val fallback = car.children(CarLibrary.BOOK_PAGE + "cached", null).single()
        car.resolve(listOf(fallback), 0, 0L)
        assertEquals(listOf(0L, 3000L), calls)
    }

    @Test
    fun aLongPlaylistShowsItsSongsThenTheRestByPage() = runBlocking {
        val long = (1..250).map { Song("long%07d".format(it), "Song $it", "Artist", null) }
        val id = LibraryStore.createPlaylist("Long")
        LibraryStore.addAllToPlaylist(id, long)
        fun titles(rows: List<MediaItem>) = rows.map { it.mediaMetadata.title.toString() }
        fun browser() = CarLibrary(context).apply { online = { true } }
        try {
            car.online = { true }
            val first = car.children("playlist:$id", null)
            assertEquals(listOf("Shuffle", "Song 1"), titles(first.take(2)))
            assertEquals(listOf(102, "Next", "101–200"), listOf(first.size, titles(first).last(), first.last().mediaMetadata.subtitle))
            // Each on its own, as after the app was closed.
            val second = browser().children(first.last().mediaId, null)
            assertEquals(listOf(101, "Song 101", "201–250"), listOf(second.size, titles(second).first(), second.last().mediaMetadata.subtitle))
            assertEquals(50, browser().children(second.last().mediaId, null).size)
            // A song from any of them plays on through the whole list, and Shuffle plays all of it.
            val tapped = MediaItem.Builder().setMediaId(second.first().mediaId).build()
            for (b in listOf(car, browser())) b.resolve(listOf(tapped), 0, 0L).let { assertEquals(listOf(250, 100), listOf(it.mediaItems.size, it.startIndex)) }
            val shuffled = browser().resolve(listOf(MediaItem.Builder().setMediaId(first.first().mediaId).build()), 0, 0L)
            assertEquals(long.map { it.videoId }.toSet(), shuffled.mediaItems.map { it.mediaId }.toSet())
            // Played as the phone's own shuffle: the button shows on, and off puts the list's order back.
            val service = Robolectric.buildService(PlaybackService::class.java).create()
            try {
                val session = service.get().onGetSession(MediaSession.ControllerInfo.createTestOnlyControllerInfo("car", 0, 0, 0, 0, true, Bundle.EMPTY, true))!!
                val player = session.player
                val ids = long.map { it.videoId }
                fun order() = player.upcomingPlayOrder().map { player.getMediaItemAt(it).mediaId }
                fun button() = session.mediaButtonPreferences.any { it.icon == androidx.media3.session.CommandButton.ICON_SHUFFLE_ON }
                suspend fun start(queue: MediaSession.MediaItemsWithStartPosition, all: Boolean) =
                    CarQueue.start(player, queue, all).let { player.setMediaItems(it.mediaItems, it.startIndex, it.startPositionMs) }
                fun list(songs: List<Song>, at: Int) = MediaSession.MediaItemsWithStartPosition(songs.map { it.toMediaItem() }, at, 0L)
                start(shuffled, true)
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                assertTrue(button() && !player.shuffleModeEnabled)
                assertTrue(order() != ids)
                assertEquals(ids.toSet(), order().toSet())
                // A song picked while it's on plays first, and every other one after it.
                start(list(long, 100), false)
                assertEquals(ids[100], order().first())
                assertTrue(order() != ids.drop(100))
                assertEquals(ids.toSet(), order().toSet())
                // Pressed twice more in a row: on again, then off, with nothing lost or played twice.
                val button = PlayerConnection(context)
                button.toggleShuffle(player)
                assertEquals(listOf(ids[100]) + (ids - ids[100]), order())
                button.toggleShuffle(player)
                assertTrue(CarQueue.shuffling(player) && order() != listOf(ids[100]) + (ids - ids[100]))
                button.toggleShuffle(player)
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                assertEquals(listOf(ids[100]) + (ids - ids[100]), order())
                assertTrue(!button())
                // Songs queued by hand on the phone still come next, shuffled or not.
                player.addMediaItem(1, Song("byhand00001", "Queued", "Artist", null, queueTier = com.opentune.data.model.QueueTier.USER).toMediaItem())
                start(list(long, 5), false)
                assertEquals(listOf(ids[5], "byhand00001", ids[6]), order().take(3))
                button.toggleShuffle(player)
                start(list(long, 5), false)
                assertEquals(listOf(ids[5], "byhand00001"), order().take(2))
                assertTrue(order().drop(2) != ids - ids[5])
                // One handed over with no song picked stays shuffled too.
                start(list(long, 100), true)
                CarQueue.start(player, list(long, -1), false).let { q ->
                    assertEquals(0, q.startIndex)
                    assertEquals("byhand00001", q.mediaItems[1].mediaId)
                    assertTrue(q.mediaItems.map { it.mediaId }.minus("byhand00001").let { it != ids && it.toSet() == ids.toSet() })
                }
                player.clearMediaItems()
                // One started on an episode still shuffles, and a queue put back from last time stays shuffled.
                val mixed = listOf(Song("book:first/1.mp3", "Chapter", "Reader", null)) + long.take(60)
                start(list(mixed, 0), true)
                assertTrue(CarQueue.shuffling(player) && order() != mixed.map { it.videoId })
                val kept = CarQueue.order()
                assertEquals(mixed.map { it.videoId }.toSet() - order().first(), kept!!.toSet())
                SingleSongPlayback.reset(null, null)
                val back = mixed.map { it.toMediaItem() }
                val byId = back.associateBy { it.mediaId }
                val playing = order()
                player.setMediaItems(playing.map(byId::getValue), 0, 0L)
                CarQueue.restored(back, 0, kept)
                assertTrue(CarQueue.shuffling(player))
                // Off, it goes back to the list's own order, though the app was closed in between.
                button.toggleShuffle(player)
                assertEquals(playing.take(1) + (mixed.map { it.videoId } - playing.first()), order())
                // Radio stations stay in the order they're listed in.
                start(shuffled, true)
                val stations = (1..5).map { Song("radio:$it", "Station $it", "", null) }
                start(list(stations, 1), false)
                assertEquals(stations.drop(1).map { it.videoId }, order())
                // A book's chapters keep their order, and shuffle goes off.
                start(shuffled, true)
                val chapters = (1..3).map { Song("book:shuffled/$it.mp3", "Chapter $it", "Reader", null) }
                start(list(chapters, 1), false)
                assertEquals(chapters.drop(1).map { it.videoId }, order())
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                assertTrue(!button())
            } finally {
                SingleSongPlayback.reset(null, null)
                service.destroy()
            }
        } finally {
            LibraryStore.deletePlaylist(id)
        }
    }

    @Test
    fun releaseAndMoodShelvesKeepItemsBeyondEightAndPageBeyondOneHundred() = runBlocking {
        val rows = (1..101).map { ShelfItem("Track $it", "Artist", null, "track$it", null) }
        val shelf = com.opentune.data.model.HomeShelf("New", rows)
        car.loadReleases = { listOf(shelf) }
        car.loadMood = { _, _ -> listOf(shelf) }
        for (parent in listOf(CarLibrary.RELEASES, "mood:calm:quiet")) {
            val pages = car.children(parent, null)
            assertEquals(2, pages.size)
            assertEquals(100, car.children(pages.first().mediaId, null).size)
            val last = car.children(pages.last().mediaId, null).single()
            assertEquals("Track 101", last.mediaMetadata.title)
            val cold = CarLibrary(context).apply {
                online = { true }
                loadReleases = car.loadReleases
                loadMood = car.loadMood
            }
            val old = MediaItem.Builder().setMediaId(last.mediaId).build()
            assertEquals("Track 101", cold.resolve(listOf(old), 0, 0L).mediaItems.single().mediaMetadata.title)
        }
    }

    @Test
    fun moodPagesRefreshAfterExpiryAndSurviveARefreshFailure() = runBlocking {
        var now = 0L
        var calls = 0
        car.elapsedMs = { now }
        car.loadMood = { _, _ ->
            calls++
            if (calls == 3) throw IOException("Weak signal")
            listOf(com.opentune.data.model.HomeShelf("Mood", listOf(ShelfItem("Track $calls", "Artist", null, "track$calls", null))))
        }
        suspend fun title() = car.children("mood:calm:quiet", null).single().mediaMetadata.title
        assertEquals("Track 1", title())
        assertEquals("Track 1", title())
        now += 601_000
        assertEquals("Track 2", title())
        now += 601_000
        assertEquals("Track 2", title())
        assertEquals("Track 4", title())
    }

    @Test
    fun offlineRecentsAndShortcutsFindAnAlbumAfterMemoryIsCleared() = runBlocking {
        val cache = com.opentune.data.library.LibraryCache
        val store = com.opentune.data.history.ListenedCollections
        val id = "MPREb_album"
        val enabled = AppSettings.library.value.cachePlaylists
        AppSettings.updateLibrary { it.copy(cachePlaylists = true) }
        cache.init(context)
        store.init(context)
        try {
            cache.save(com.opentune.data.Collection(id, "Saved", "Artist", null, songs), cache.owner())
            cache.dropMemory()
            val page = File(context.filesDir, "library-cache/pages").listFiles()!!.single { it.name.endsWith(".json") }
            assertTrue(page.setLastModified(1_000_000L))
            assertNull(cache.peek(id))
            store.played(id, "Saved", "Artist", null)
            car.online = { false }
            withDownloadedFiles(listOf(songs.first().videoId)) {
                assertTrue(car.children(CarLibrary.RECENT, null).any { it.mediaId.endsWith(id) })
                assertNull(cache.peek(id))
                assertEquals(1_000_000L, page.lastModified())
                assertTrue(car.children(CarLibrary.HOME, null).any { it.mediaId.endsWith(id) })
                assertNull(cache.peek(id))
            }
        } finally {
            store.clear()
            cache.clearPlaylists()
            AppSettings.updateLibrary { it.copy(cachePlaylists = enabled) }
        }
    }

    @Test
    fun savedIdsCannotRecreateAnExplicitSongAfterFiltering() = runBlocking {
        car.hideExplicit = { true }
        val song = songs.first().copy(isExplicit = true)
        LibraryStore.setLiked(song, false)
        LibraryStore.setLiked(song, true)
        car.loadReleases = { listOf(com.opentune.data.model.HomeShelf("New",
            listOf(ShelfItem("Hidden", "Artist", null, song.videoId, null, explicit = true)))) }
        // A stale download can predate the explicit label in the new listing.
        Downloads.put(song.videoId) { DownloadEntry(SongRef.of(song.copy(isExplicit = false)), DownloadState.FAILED) }
        for (key in listOf("liked", "releases:0")) {
            val row = MediaItem.Builder().setMediaId("$key|${song.videoId}").build()
            assertTrue(runCatching { car.resolve(listOf(row), 0, 0L) }.exceptionOrNull() is UnsupportedOperationException)
        }
    }

    @Test
    fun missingRowsNeedAnExplicitLabelToBeRejected() = runBlocking {
        car.hideExplicit = { true }
        val id = songs.last().videoId
        val row = MediaItem.Builder().setMediaId("liked|$id").build()
        LibraryStore.setLiked(songs.last(), false)
        assertEquals(id, car.resolve(listOf(row), 0, 0L).mediaItems.single().mediaId)
        car.online = { false }
        val old = MediaItem.Builder().setMediaId("collection:VLmissing|$id").build()
        LibraryStore.createPlaylist("Explicit", songs.last().copy(isExplicit = true))
        assertTrue(runCatching { car.resolve(listOf(old), 0, 0L) }.exceptionOrNull() is UnsupportedOperationException)
    }

    @Test
    fun hiddenRowsStayHiddenWhenOnlyHistoryOrDiskKnowsTheLabel() = runBlocking {
        val cache = com.opentune.data.library.LibraryCache
        val enabled = AppSettings.library.value.cachePlaylists
        AppSettings.updateLibrary { it.copy(cachePlaylists = true) }
        cache.init(context)
        History.init(context)
        car.online = { false }
        car.hideExplicit = { true }
        val disk = songs[0].copy(videoId = "diskHidden1", isExplicit = true)
        val history = songs[1].copy(videoId = "pastHidden2", isExplicit = true)
        try {
            cache.save(com.opentune.data.Collection("VLhidden", "List", "", null, listOf(disk)), cache.owner())
            cache.dropMemory()
            History.record(history, 90_000)
            for (id in listOf(disk.videoId, history.videoId)) {
                val row = MediaItem.Builder().setMediaId("collection:VLhidden|$id").build()
                assertTrue(runCatching { car.toQueueItem(row) }.exceptionOrNull() is UnsupportedOperationException)
                assertTrue(runCatching { car.resolve(listOf(row), 0, 0L) }.exceptionOrNull() is UnsupportedOperationException)
            }
        } finally {
            cache.clearPlaylists()
            AppSettings.updateLibrary { it.copy(cachePlaylists = enabled) }
        }
    }

    @Test
    fun movedShelvesStillResolveByVideoId() = runBlocking {
        val rows = songs.map { com.opentune.data.model.HomeShelf(it.title,
            listOf(ShelfItem(it.title, it.artist, null, it.videoId, null))) }
        car.loadHome = { rows }
        car.loadReleases = { rows }
        car.loadMood = { _, _ -> rows }
        for (parent in listOf("home", "releases", "mood:calm:quiet")) {
            val item = MediaItem.Builder().setMediaId("$parent:0|${songs.last().videoId}").build()
            assertEquals("Third", car.resolve(listOf(item), 0, 0L).mediaItems.single().mediaMetadata.title)
        }
    }

    @Test
    fun cachedPlaylistTapImmediatelyUsesItsWholeQueue() = runBlocking {
        val cache = com.opentune.data.library.LibraryCache
        val enabled = AppSettings.library.value.cachePlaylists
        AppSettings.updateLibrary { it.copy(cachePlaylists = true) }
        cache.init(context)
        try {
            cache.save(com.opentune.data.Collection("VLcar", "List", "", null, songs), cache.owner())
            cache.dropMemory()
            withDownloadedFiles(listOf(songs[1].videoId)) {
                car.online = { false }
                val offline = car.children("collection:VLcar", null).single()
                car.online = { true }
                val restored = car.resolve(listOf(offline), 0, 0L)
                assertEquals(songs.map { it.videoId }, restored.mediaItems.map { it.mediaId })
                assertEquals(1, restored.startIndex)
                // Shuffle goes by the connection there is now, not the one the list was opened on.
                fun shuffle(parent: String) = MediaItem.Builder().setMediaId(CarLibrary.SHUFFLE + android.net.Uri.encode(parent)).build()
                for (parent in listOf("collection:VLcar", CarLibrary.LIKED)) {
                    car.online = { false }
                    car.children(parent, null)
                    car.online = { true }
                    assertEquals(3, car.resolve(listOf(shuffle(parent)), 0, 0L).mediaItems.size)
                    car.children(parent, null)
                    car.online = { false }
                    assertEquals(songs[1].videoId, car.resolve(listOf(shuffle(parent)), 0, 0L).mediaItems.single().mediaId)
                }
                car.online = { true }
            }
            val row = car.children("collection:VLcar", null)[2] // after Shuffle and the first song
            val resolved = kotlinx.coroutines.withTimeout(2_000) { car.resolve(listOf(row), 0, 0L) }
            assertEquals(songs.map { it.videoId }, resolved.mediaItems.map { it.mediaId })
            assertEquals(1, resolved.startIndex)
        } finally {
            cache.clearPlaylists()
            AppSettings.updateLibrary { it.copy(cachePlaylists = enabled) }
        }
    }

    @Test
    fun recentsIgnoreProgressTicksWithoutVisibleChanges() = runBlocking {
        Audiobooks.init(context)
        Audiobooks.save("book:recent/1", 20_000, "Recent", "Author")
        car.children(CarLibrary.RECENT, null)
        Audiobooks.save("book:recent/1", 35_000, "Recent", "Author")
        var notifications = 0
        car.notifyRecents { notifications++; true }
        Audiobooks.save("book:recent/1", 45_000, "Recent", "Author")
        car.notifyRecents { notifications++; true }
        assertEquals(1, notifications)
        Audiobooks.save("book:other/1", 25_000, "Other", "Author")
        car.notifyRecents { false }
        car.children(CarLibrary.RECENT, null)
        car.notifyRecents { notifications++; true }
        assertEquals(2, notifications)
    }

    @Test
    fun unvalidatedShowDoesNotReuseStaleNetworkRows() = runBlocking {
        val fake = FakePodcasts()
        car.podcasts = fake
        val parent = CarLibrary.PODCAST_SHOW + "MPSPshow"
        assertEquals(2, car.showItems(parent).size)
        car.online = { false }
        car.podcasts = object : PodcastSource by fake {
            override suspend fun episodesOf(browseId: String): List<PodcastEpisode> = throw IOException("Offline")
        }
        Podcasts.starting(fake.started)
        withDownloadedFiles(listOf(fake.started.videoId)) {
            assertTrue(car.showItems(parent).single().mediaId.endsWith(fake.started.videoId))
        }
        assertTrue(runCatching { car.showItems(parent) }.exceptionOrNull() is IOException)
    }

    @Test
    fun unvalidatedShowReturnsDownloadsThenPublishesLiveRows() = runBlocking {
        val fake = FakePodcasts()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val changed = kotlinx.coroutines.CompletableDeferred<String>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val browser = CarLibrary(context, background = scope, onRowsChanged = { key, _ -> changed.complete(key) })
        browser.online = { false }
        browser.podcasts = object : PodcastSource by fake {
            override suspend fun episodesOf(browseId: String): List<PodcastEpisode> {
                calls.incrementAndGet()
                release.await()
                return fake.episodesOf(browseId)
            }
        }
        val parent = CarLibrary.PODCAST_SHOW + "MPSPshow"
        Podcasts.starting(fake.started)
        try {
            withDownloadedFiles(listOf(fake.started.videoId)) {
                assertTrue(browser.showItems(parent).single().mediaId.endsWith(fake.started.videoId))
                release.complete(Unit)
                kotlinx.coroutines.withTimeout(5000) {
                    while (!changed.isCompleted) {
                        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                        kotlinx.coroutines.delay(10)
                    }
                }
                assertEquals(parent, changed.await())
                repeat(2) { assertEquals(2, browser.showItems(parent).size) }
                assertEquals(1, calls.get())
            }
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun filteredResumeStartsNextTrackAtZeroAndSkipsEmptyQueues() = runBlocking {
        val refs = songs.map(SongRef::of).mapIndexed { i, ref -> ref.copy(explicit = i == 1) }
        val browser = CarLibrary(context) { QueueStore.Saved(refs, 1, 35_000L) }
        browser.hideExplicit = { true }
        browser.online = { true }
        val result = requireNotNull(browser.resumeQueue())
        assertEquals(listOf(songs.first().videoId, songs.last().videoId), result.mediaItems.map { it.mediaId })
        assertEquals(1, result.startIndex)
        assertEquals(0L, result.startPositionMs)
        assertEquals("Third", browser.homeResumeItems().first().mediaMetadata.subtitle)
        val empty = CarLibrary(context) { QueueStore.Saved(listOf(refs[1]), 0, 35_000L) }
        empty.hideExplicit = { true }
        assertNull(empty.resumeQueue())
    }

    @Test
    fun resumeRejectsHiddenLiveSongAndWrapsAtEnd() = runBlocking {
        val hidden = songs.last().copy(isExplicit = true)
        val saved = QueueStore.Saved(listOf(SongRef.of(songs.first()), SongRef.of(hidden)), 1, 48_000L)
        val browser = CarLibrary(context) { saved }
        browser.hideExplicit = { true }
        browser.online = { true }
        val tile = browser.homeResumeItems().first()
        assertEquals("First", tile.mediaMetadata.subtitle)
        val resumed = browser.resolve(listOf(tile), 0, 0L, currentItem = hidden.toMediaItem())
        assertEquals(songs.first().videoId, resumed.mediaItems.single().mediaId)
        assertEquals(0, resumed.startIndex)
        assertEquals(0L, resumed.startPositionMs)
    }

    @Test
    fun aListWithoutItsExplicitSongsStartsAtTheSongPicked() {
        val list = listOf(songs[0].copy(isExplicit = true), songs[1], songs[2])
        assertEquals(listOf(songs[1], songs[2]) to 1, withoutExplicit(list, 2))
        assertEquals(listOf(songs[1], songs[2]) to 0, withoutExplicit(list, 0))
    }

    @Test
    fun explicitSongsLeaveTheQueueHoweverTheyCameIn() = runBlocking {
        val previous = AppSettings.library.value.hideExplicit
        QueueStore.init(context)
        val hidden = songs.last().copy(isExplicit = true)
        val saved = QueueStore.Saved(listOf(SongRef.of(hidden), SongRef.of(songs[1])), 0, 38_000L)
        AppSettings.updateLibrary { it.copy(hideExplicit = true) }
        QueueStore.save(saved)
        try {
            val service = Robolectric.buildService(PlaybackService::class.java).create()
            try {
                val controller = MediaSession.ControllerInfo.createTestOnlyControllerInfo("car", 0, 0, 0, 0, true, Bundle.EMPTY, true)
                val player = service.get().onGetSession(controller)!!.player
                fun queue(): List<String> {
                    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                    return (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
                }
                // The queue from last time, then songs added, then a queue made while they were allowed.
                assertEquals(listOf(songs[1].videoId), queue())
                assertEquals(0L, player.currentPosition)
                player.addMediaItems(0, listOf(hidden.toMediaItem(), songs[0].toMediaItem()))
                assertEquals(listOf(songs[0].videoId, songs[1].videoId), queue())
                AppSettings.updateLibrary { it.copy(hideExplicit = false) }
                player.addMediaItem(1, hidden.toMediaItem())
                assertEquals(3, queue().size)
                AppSettings.updateLibrary { it.copy(hideExplicit = true) }
                assertEquals(listOf(songs[0].videoId, songs[1].videoId), queue())
            } finally {
                service.destroy()
            }
            val kept = requireNotNull(QueueStore.load())
            assertEquals(listOf(songs[0].videoId, songs[1].videoId), kept.songs.map { it.videoId })
        } finally {
            QueueStore.clear()
            AppSettings.updateLibrary { it.copy(hideExplicit = previous) }
        }
    }

    @Test
    fun savedMixIdsUseUnfilteredDailyGenreAndDiscoverRows() = runBlocking {
        val daily = com.opentune.data.history.DailyMixes
        val snapshots = com.opentune.data.history.MixSnapshots
        val old = daily.latest
        val keys = listOf(snapshots.GENRES, snapshots.DISCOVER)
        val before = keys.associateWith { snapshots.mixes(it).value }
        car.hideExplicit = { true }
        try {
            for ((index, key) in (keys + "daily").withIndex()) {
                val hidden = songs.first().copy(videoId = "hiddenMix0$index", isExplicit = true)
                val mix = com.opentune.data.history.DailyMixes.Mix(key, key, "", listOf(hidden))
                if (key == "daily") daily.publish(listOf(mix)) else snapshots.save(key, listOf(mix))
                val row = MediaItem.Builder().setMediaId("mix:$key|${hidden.videoId}").build()
                assertTrue(runCatching { car.resolve(listOf(row), 0, 0L) }.exceptionOrNull() is UnsupportedOperationException)
            }
        } finally {
            daily.publish(old)
            before.forEach { (key, rows) -> snapshots.save(key, rows) }
        }
    }

    @Test
    fun browseOfflineWithoutCacheReportsAnError() = runBlocking {
        car.online = { false }
        try {
            car.children(CarLibrary.BROWSE, null)
            throw AssertionError("No cached rows or stations")
        } catch (_: IOException) {
            // The service reports a recoverable I/O error.
        }
    }

    @Test
    fun homeOpensFromThePhoneAndOfflineSectionsOnlyListPlayableContent() = runBlocking {
        val fake = FakePodcasts()
        val saved = QueueStore.Saved(songs.map(SongRef::of), index = 1, positionMs = 17_000L)
        val library = CarLibrary(context) { saved }
        library.podcasts = fake
        library.loadHome = { throw AssertionError("Home blocked on network") }
        library.online = { true }
        val online = library.children(CarLibrary.HOME, null)
        assertEquals(CarLibrary.RESUME_QUEUE, online.first().mediaId)
        assertTrue(online.any { it.mediaId.endsWith(fake.started.videoId) })
        library.online = { false }
        withDownloadedFiles(listOf(songs[1].videoId)) {
            val offline = library.children(CarLibrary.HOME, null)
            assertEquals(CarLibrary.RESUME_QUEUE, offline.first().mediaId)
            assertTrue(offline.none { it.mediaId.endsWith(fake.started.videoId) })
            assertTrue(library.children(CarLibrary.LIBRARY, null).any { it.mediaId == CarLibrary.LIKED })
            assertEquals(listOf("liked|${songs[1].videoId}"), library.children(CarLibrary.LIKED, null).map { it.mediaId })
            val old = MediaItem.Builder().setMediaId("home:3|${songs[1].videoId}").build()
            assertEquals(songs[1].videoId, library.resolve(listOf(old), 0, 0).mediaItems.single().mediaId)
        }
    }

    @Test
    fun downloadedBookOpensBeforeTheBackgroundRefreshReturns() = runBlocking {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob())
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val library = CarLibrary(context, background = scope)
        library.online = { true }
        library.loadBook = { _, _ ->
            started.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }
        try {
            val id = "book:local/1.mp3"
            withDownloadedFiles(listOf(id)) {
                val parent = CarLibrary.BOOK_PAGE + "local"
                val row = kotlinx.coroutines.withTimeout(5000) { library.children(parent, null).single() }
                kotlinx.coroutines.withTimeout(5000) { started.await() }
                assertEquals("$parent|$id", row.mediaId)
                assertEquals(id, library.resolve(listOf(row), 0, 0L).mediaItems.single().mediaId)
            }
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun homeUsesExistingMixesAndKeepsOnlyLocalTracksOffline() = runBlocking {
        val daily = com.opentune.data.history.DailyMixes
        val original = daily.latest
        try {
            daily.publish(listOf(com.opentune.data.history.DailyMixes.Mix("morning", "Morning", "Daily", songs)))
            val library = CarLibrary(context) { null }
            library.online = { true }
            library.loadHome = { throw AssertionError("Mix is already local") }
            val mix = library.children(CarLibrary.HOME, null).single { it.mediaId == "mix:morning" }
            val tracks = library.children(mix.mediaId, null)
            assertEquals(songs.size, tracks.size)
            assertEquals(1, library.resolve(listOf(tracks[1]), 0, 0L).startIndex)
            withDownloadedFiles(listOf(songs.last().videoId)) {
                library.online = { false }
                val track = library.children(mix.mediaId, null).single()
                assertEquals("mix:morning|${songs.last().videoId}", track.mediaId)
            }
        } finally {
            daily.publish(original)
        }
    }

    @Test
    fun recentsMergeRepeatedCollectionsWithMusicAndKeepOnlyDownloadsOffline() = runBlocking {
        val store = com.opentune.data.history.ListenedCollections
        store.init(context)
        store.clear()
        History.init(context)
        val now = System.currentTimeMillis()
        History.importJson(JsonArray(listOf(songs[0], songs[1], songs[0]).mapIndexed { index, song ->
            buildJsonObject {
                put("videoId", song.videoId)
                put("title", song.title)
                put("artist", song.artist)
                put("playedAt", now - (index + 1) * 60_000L)
                put("listenedMs", 45_000L)
            }
        }))
        store.played("VLrecent", "Recent list", "", null, now - 100)
        store.played("VLrecent", "Recent list", "", null, now)
        val recent = car.children(CarLibrary.RECENT, null)
        assertEquals("Recent list", recent.first().mediaMetadata.title)
        assertEquals(1, recent.count { it.mediaId.endsWith("VLrecent") })
        assertEquals(1, recent.count { it.mediaId.endsWith(songs.first().videoId) })
        assertTrue(car.children(CarLibrary.HOME, null).any { it.mediaId.endsWith("VLrecent") })
        car.online = { false }
        withDownloadedFiles(listOf(songs.first().videoId)) {
            assertEquals(listOf("recent|${songs.first().videoId}"), car.children(CarLibrary.RECENT, null).map { it.mediaId })
        }
        store.clear()
    }

    @Test
    fun resumeTileRestoresQueuePositionAndTiersAfterRestart() = runBlocking {
        val saved = QueueStore.Saved(
            songs.map(com.opentune.data.library.SongRef::of), index = 1, positionMs = 54_321L, source = "Road trip",
            tiers = listOf(com.opentune.data.model.QueueTier.CONTEXT, com.opentune.data.model.QueueTier.USER, com.opentune.data.model.QueueTier.AUTOPLAY),
        )
        val browser = CarLibrary(context) { saved }.apply { online = { true } }
        val tile = browser.homeResumeItems().first()
        assertEquals(CarLibrary.RESUME_QUEUE, tile.mediaId)
        val resolved = CarLibrary(context) { saved }.apply { online = { true } }.resolve(listOf(tile), 0, 0)
        assertEquals(songs.map { it.videoId }, resolved.mediaItems.map { it.mediaId })
        assertEquals(1, resolved.startIndex)
        assertEquals(54_321L, resolved.startPositionMs)
        assertEquals(saved.tiers, resolved.mediaItems.map { it.queueTier })
        assertEquals("Road trip", resolved.mediaItems[1].queueSource)
    }

    @Test
    fun downloadedEpisodesAndBooksPlayRealFilesAfterRestart() = runBlocking {
        val downloads = com.opentune.data.download.Downloads
        val episode = PodcastEpisode("carEpisode1", "An episode", "A show")
        Podcasts.starting(episode)
        val book = Song("book:carTest/01|extra.mp3", "Chapter one", "Reader", null, albumName = "A book")
        val missing = Song("book:carTest/02.mp3", "Chapter two", "Reader", null, albumName = "A book")
        val audio = listOf(episode.toSong(), book, missing)
        val file = java.io.File(context.cacheDir, "spoken-car-test").apply { writeText("local audio") }
        audio.forEach { song ->
            downloads.put(song.videoId) {
                com.opentune.data.download.DownloadEntry(
                    com.opentune.data.library.SongRef.of(song), com.opentune.data.download.DownloadState.DONE,
                    path = if (song == missing) null else file.path,
                )
            }
        }
        try {
            val show = car.children(CarLibrary.DOWNLOAD_PODCASTS, null).single { it.mediaMetadata.title == "A show" }
            assertTrue(car.children(CarLibrary.DOWNLOADS, null).any { it.mediaId == CarLibrary.DOWNLOAD_BOOKS })
            val bookFolder = car.children(CarLibrary.DOWNLOAD_BOOKS, null).single { it.mediaMetadata.title == "A book" }
            assertTrue(car.children(CarLibrary.DOWNLOAD_TRACKS, null).none { it.mediaId.endsWith(episode.videoId) || it.mediaId.endsWith(book.videoId) })
            for ((parent, id) in listOf(show.mediaId to episode.videoId, bookFolder.mediaId to book.videoId)) {
                val row = car.children(parent, null).single()
                assertEquals(MediaConstants.EXTRAS_VALUE_STATUS_DOWNLOADED,
                    row.mediaMetadata.extras?.getLong(MediaConstants.EXTRAS_KEY_DOWNLOAD_STATUS))
                val cold = CarLibrary(context).resolve(listOf(row), 0, 0L)
                assertEquals(id, cold.mediaItems.single().mediaId)
                assertEquals(android.net.Uri.fromFile(file), cold.mediaItems.single().localConfiguration?.uri)
                val added = CarLibrary(context).toQueueItem(row)
                assertEquals(id, added.mediaId)
                assertEquals(android.net.Uri.fromFile(file), added.localConfiguration?.uri)
            }
            assertEquals(book.videoId, car.toQueueItem(book.toMediaItem()).mediaId)
        } finally {
            file.delete()
            audio.forEach { song -> downloads.put(song.videoId) { it!!.copy(state = com.opentune.data.download.DownloadState.FAILED) } }
        }
    }

    @Test
    fun downloadsPastTheFirstHundredRemainReachableAndKeepTheirQueue() = runBlocking {
        val downloads = com.opentune.data.download.Downloads
        val file = java.io.File(context.cacheDir, "large-car-list").apply { writeText("local audio") }
        val ids = (1..101).map { "large-car-$it" }
        val listId = "PL-large-car-list"
        ids.forEach { id ->
            downloads.put(id) {
                com.opentune.data.download.DownloadEntry(com.opentune.data.library.SongRef(id, id, "Artist"),
                    com.opentune.data.download.DownloadState.DONE, path = file.path)
            }
        }
        com.opentune.data.download.DownloadedLists.save(listId, "Big list", "", null, ids)
        try {
            val pages = car.children(CarLibrary.DOWNLOADED_LIST + listId, null)
            // Shuffle, a hundred songs and the next page.
            assertEquals(102, pages.size)
            assertTrue(pages.last().mediaMetadata.isBrowsable == true)
            val item = car.children(pages.last().mediaId, null).single()
            val restored = CarLibrary(context).resolve(listOf(item), 0, 0)
            assertEquals(100, restored.startIndex)
            assertEquals(ids, restored.mediaItems.map { it.mediaId })
            assertTrue(restored.mediaItems.all { it.localConfiguration?.uri == android.net.Uri.fromFile(file) })
        } finally {
            com.opentune.data.download.DownloadedLists.remove(listId)
            file.delete()
            ids.forEach { id -> downloads.put(id) { it!!.copy(state = com.opentune.data.download.DownloadState.FAILED) } }
        }
    }

    @Test
    fun continueBooksExcludesAKnownFinishedBookAfterReloadingProgress() = runBlocking {
        val books = com.opentune.data.audiobooks.Audiobooks
        books.init(context)
        val first = "book:carFinished/01.mp3"
        val last = "book:carFinished/02.mp3"
        books.rememberChapters("carFinished", listOf(
            com.opentune.data.audiobooks.Audiobooks.Chapter(first, 1, "First", 60_000),
            com.opentune.data.audiobooks.Audiobooks.Chapter(last, 2, "Last", 60_000),
        ))
        books.save(first, 60_000L, "A book", "Reader", reachedEnd = true)
        assertTrue(car.homeResumeItems().any { it.mediaId == "${CarLibrary.BOOK_CONTINUE}|$first" })
        books.save(last, 60_000L, "A book", "Reader", reachedEnd = true)
        books.init(context)
        assertTrue(car.homeResumeItems().none { it.mediaId.startsWith("${CarLibrary.BOOK_CONTINUE}|book:carFinished/") })
    }

    @Test
    fun finishedChapterStartsAtTheBeginningEvenWithOldSavedProgress() = runBlocking {
        val book = "finished-book"
        val last = "book:$book/2.mp3"
        // A completed book saved by a build without the chapter-end fields.
        context.getSharedPreferences("audiobooks", 0).edit().putString("progress",
            """[{"book":"$book","chapter":"$last","pos":60000,"at":1,"title":"Book","author":"Reader","finished":true}]""")
            .commit()
        Audiobooks.init(context)
        val row = MediaItem.Builder().setMediaId("${CarLibrary.BOOK_PAGE}$book|$last").build()
        assertNull(Audiobooks.resumeAt(last))
        assertEquals(0L, car.resolve(listOf(row), 0, 0L).startPositionMs)
    }

    @Test
    fun chapterEndIsNeverAResumePointEvenWhenTheBookIsUnfinished() = runBlocking {
        val book = "repeat-book"
        val first = "book:$book/1.mp3"
        Audiobooks.init(context)
        Audiobooks.rememberChapters(book, listOf(
            Audiobooks.Chapter(first, 1, "First", 60_000),
            Audiobooks.Chapter("book:$book/2.mp3", 2, "Second", 60_000),
        ))
        Audiobooks.save(first, 60_000L, "Book", "Reader", reachedEnd = true)
        Audiobooks.init(context)
        val row = MediaItem.Builder().setMediaId("${CarLibrary.BOOK_PAGE}$book|$first").build()
        assertEquals(false, Audiobooks.progress.value[book]?.finished)
        assertNull(Audiobooks.resumeAt(first))
        assertEquals(0L, car.resolve(listOf(row), 0, 0L).startPositionMs)
        Audiobooks.save(first, 42_000L, "Book", "Reader", durationMs = 60_000L)
        assertEquals(42_000L, Audiobooks.resumeAt(first))
    }

    @Test
    fun continueBookResolvesTheChapterAndPositionAtTheTimeOfTheTap() = runBlocking {
        val book = "book-progress-changes"
        val first = "book:$book/1.mp3"
        val latest = "book:$book/2.mp3"
        Audiobooks.init(context)
        Audiobooks.save(first, 45_000L, "Book", "Reader")
        val tile = car.homeResumeItems().single { it.mediaId == "${CarLibrary.BOOK_CONTINUE}|$first" }
        Audiobooks.save(latest, 2_000L, "Book", "Reader")
        val queue = car.resolve(listOf(tile), 0, 45_000L)
        assertEquals(latest, queue.mediaItems[queue.startIndex].mediaId)
        assertEquals(2_000L, queue.startPositionMs)
        assertTrue(CarLibrary.hasExplicitEpisodeStart(queue.mediaItems[queue.startIndex], Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED))
    }

    @Test
    fun resumeTileKeepsTheLiveQueueIncludingItsPositionShuffleAndRepeat() = runBlocking {
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val controller = MediaSession.ControllerInfo.createTestOnlyControllerInfo("car", 0, 0, 0, 0, true, Bundle.EMPTY, true)
            val player = service.get().onGetSession(controller)!!.player
            val live = listOf(songs[1], songs[0]).map { it.toMediaItem() }
            player.setMediaItems(live, 1, 72_000L)
            player.shuffleModeEnabled = true
            player.repeatMode = Player.REPEAT_MODE_ALL
            val queueBefore = (0 until player.mediaItemCount).map(player::getMediaItemAt)
            assertEquals(live.map { it.mediaId }, queueBefore.map { it.mediaId })
            val tile = MediaItem.Builder().setMediaId(CarLibrary.RESUME_QUEUE).build()
            val resolved = CarLibrary(context) { error("The saved queue must not be read") }
                .resolve(listOf(tile), 0, 0L, currentItem = player.currentMediaItem)
            player.setMediaItems(resolved.mediaItems, resolved.startIndex, resolved.startPositionMs)
            assertEquals(queueBefore, (0 until player.mediaItemCount).map(player::getMediaItemAt))
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(72_000L, player.currentPosition)
            assertTrue(player.shuffleModeEnabled)
            assertEquals(Player.REPEAT_MODE_ALL, player.repeatMode)
        } finally {
            service.destroy()
        }
    }

    @Test
    fun downloadedBookUsesChapterNumbersThenSupportsOlderFilesWithoutCatalogueData() = runBlocking {
        Audiobooks.init(context)
        val known = "numbered-book"
        val old = "legacy-numbered-book"
        val one = "book:$known/z-last-name.mp3"
        val two = "book:$known/b-middle-name.mp3"
        val ten = "book:$known/a-first-name.mp3"
        Audiobooks.rememberChapters(known, listOf(
            Audiobooks.Chapter(ten, 10, "Tenth", 60_000),
            Audiobooks.Chapter(one, 1, "First", 60_000),
            Audiobooks.Chapter(two, 2, "Second", 60_000),
        ))
        Audiobooks.init(context)
        val older = (listOf(1, 2, 10, 11)).map { "book:$old/$it.mp3" }
        val ranked = listOf(one, two, ten)
        withDownloadedFiles(ranked + older) {
            val folders = car.children(CarLibrary.DOWNLOAD_BOOKS, null)
            val knownRows = car.children(folders.single { it.mediaId.endsWith(":$known") }.mediaId, null)
            val oldRows = car.children(folders.single { it.mediaId.endsWith(":$old") }.mediaId, null)
            assertEquals(ranked, knownRows.map { it.mediaId.substringAfter('|') })
            assertEquals(older, oldRows.map { it.mediaId.substringAfter('|') })
        }
    }

    @Test
    fun bookInLibraryPagesAllChaptersAndOldIdsStillQueueTheWholeBook() = runBlocking {
        val book = "long-library-book"
        val ids = (1..101).map { "book:$book/$it.mp3" }
        withDownloadedFiles(ids) {
            val parent = CarLibrary.BOOK_PAGE + book
            val pages = car.children(parent, null)
            assertEquals(2, pages.size)
            assertEquals(100, car.children(pages.first().mediaId, null).size)
            val last = car.children(pages.last().mediaId, null).single()
            assertEquals("$parent|${ids.last()}", last.mediaId)
            val queue = CarLibrary(context).resolve(listOf(last), 0, C.TIME_UNSET)
            assertEquals(ids, queue.mediaItems.map { it.mediaId })
            assertEquals(100, queue.startIndex)
        }
    }

    @Test
    fun accountPlaylistsRefreshEvenWithCacheAndUseItOnlyWhenNeeded() = runBlocking {
        val cached = listOf(ShelfItem("Old", "", null, null, "PLOld"))
        val updated = listOf(ShelfItem("New", "", null, null, "PLNew"))
        assertEquals(updated, car.accountPlaylists(cached, online = true) { updated })
        assertEquals(emptyList<ShelfItem>(), car.accountPlaylists(cached, online = true) { emptyList() })
        assertEquals(cached, car.accountPlaylists(cached, online = true) { throw IOException("Disconnected during refresh") })
        assertEquals(cached, car.accountPlaylists(cached, online = false) { error("An offline browse must not fetch playlists") })
    }

    @Test
    fun continueAfterChapterEndUsesNextDownloadedFileWithoutNetwork() = runBlocking {
        val ids = listOf("book:timer/1.mp3", "book:timer/2.mp3")
        Audiobooks.init(context)
        Audiobooks.rememberChapters("timer", ids.mapIndexed { i, id -> Audiobooks.Chapter(id, i + 1, id, 60_000L) })
        Audiobooks.save(ids.first(), 60_000L, "Timer", "Reader", reachedEnd = true)
        val saved = Audiobooks.progress.value.getValue("timer")
        assertEquals(1, saved.resumeIndex(ids))
        withDownloadedFiles(ids) {
            car.loadBook = { _, _ -> throw AssertionError("Unexpected network request") }
            car.loadPopular = { throw AssertionError("Recommendations blocked local books") }
            assertTrue(car.children(CarLibrary.BOOKS, null).any { it.mediaId == CarLibrary.BOOK_PAGE + "timer" })
            val tile = car.homeResumeItems().single { it.mediaId.endsWith(ids.first()) }
            val queue = car.resolve(listOf(tile), 0, 0)
            assertEquals(ids.last(), queue.mediaItems[queue.startIndex].mediaId)
            assertEquals("file", queue.mediaItems[queue.startIndex].localConfiguration?.uri?.scheme)
            assertEquals(0L, queue.startPositionMs)
        }
    }

    @Test
    fun timerAtDurationFinishesTheLastChapterWithoutAnEndedEvent() {
        Audiobooks.init(context)
        val ids = listOf("book:sleep/1", "book:sleep/2")
        Audiobooks.save(ids.last(), 30_000, "Sleep", "Author", durationMs = 30_000, queueChapters = ids)
        assertTrue(Audiobooks.progress.value.getValue("sleep").finished)
    }

    @Test
    fun endedChapterUsesStoredOrderAndNewlyDiscoveredLastRestarts() = runBlocking {
        Audiobooks.init(context)
        val ids = (1..3).map { "book:end/$it.mp3" }
        val chapters = ids.mapIndexed { i, id -> Audiobooks.Chapter(id, i + 1, id, 30_000L) }
        Audiobooks.save(ids.last(), 30_000, "Book", "Author", reachedEnd = true)
        car.loadBook = { _, _ -> Audiobooks.BookPage(Audiobooks.Book("end", "Book", "Author"), null, null, chapters) }
        fun tile(id: String) = MediaItem.Builder().setMediaId("book-continue|$id").build()
        val restart = car.resolve(listOf(tile(ids.last())), 0, 0L)
        assertTrue(Audiobooks.progress.value.getValue("end").finished)
        assertEquals(ids.first(), restart.mediaItems[restart.startIndex].mediaId)
        Audiobooks.save(ids.first(), 30_000, "Book", "Author", reachedEnd = true)
        val cold = CarLibrary(context).apply {
            online = { true }
            loadBook = { _, _ -> throw IOException("Timeout") }
        }
        val next = cold.resolve(listOf(tile(ids.first())), 0, 0L)
        assertEquals(ids, next.mediaItems.map { it.mediaId })
        assertEquals(1, next.startIndex)
    }

    @Test
    fun tappingAnAlreadyListedFallbackChapterRetriesTheBook() = runBlocking {
        Audiobooks.init(context)
        val ids = listOf("book:retry/1", "book:retry/2")
        Audiobooks.save(ids.first(), 25_000, "Retry", "Reader")
        val row = car.children(CarLibrary.BOOK_PAGE + "retry", null).single()
        car.loadBook = { _, _ -> Audiobooks.BookPage(Audiobooks.Book("retry", "Retry", "Reader"), null, null,
            ids.mapIndexed { i, id -> Audiobooks.Chapter(id, i + 1, id, 50_000L) }) }
        assertEquals(ids, car.resolve(listOf(row), 0, 0L).mediaItems.map { it.mediaId })
    }

    @Test
    fun episodeRefreshKeepsFailedShowsAndReportsCompleteFailure() = runBlocking {
        val fixed = FakePodcasts()
        val source = object : PodcastSource {
            var failAll = false
            override fun following() = fixed.shows + PodcastShow("bad", "Offline")
            override fun inProgress() = fixed.inProgress()
            override suspend fun toTry() = fixed.toTry()
            override suspend fun episodesOf(browseId: String): List<PodcastEpisode> {
                if (failAll || browseId == "bad") throw IOException("Offline")
                return listOf(fixed.fresh)
            }
        }
        val old = fixed.started.copy(showBrowseId = "bad")
        assertEquals(listOf(fixed.fresh, old), source.latest(listOf(old)))
        source.failAll = true
        assertTrue(runCatching { source.latest(listOf(old)) }.exceptionOrNull() is IOException)
    }

    @Test
    fun mergedHomeOmitsDuplicateShelvesAndOldReleaseIdsRecoverTitles() = runBlocking {
        val shelf = com.opentune.data.model.HomeShelf("Fresh", listOf(ShelfItem("Artist song", "Artist", null, "oldId", null)))
        assertEquals(listOf(shelf), car.mergeHome(listOf(shelf), listOf(shelf)))
        car.loadReleases = { listOf(shelf) }
        val row = MediaItem.Builder().setMediaId("releases:0|oldId").build()
        assertEquals("Artist song", car.resolve(listOf(row), 0, 0L).mediaItems.single().mediaMetadata.title)
        val fake = FakePodcasts()
        Podcasts.starting(fake.started)
        val recent = MediaItem.Builder().setMediaId("recent|epStarted01").build()
        assertEquals("Part one", car.resolve(listOf(recent), 0, 0L).mediaItems.single().mediaMetadata.title)
    }

    @Test
    fun savedShortcutLoadsItsAccountShelfEvenWithALocalQueue() = runBlocking {
        val browser = CarLibrary(context) { QueueStore.Saved(songs.map(SongRef::of), 0, 0L) }
        browser.online = { true }
        browser.loadHome = { listOf(com.opentune.data.model.HomeShelf("Speed dial",
            listOf(ShelfItem("From account", "Artist", null, "savedTrack", null)), personal = true)) }
        val row = MediaItem.Builder().setMediaId("home:shortcuts:0|savedTrack").build()
        val item = browser.resolve(listOf(row), 0, 0L).mediaItems.single()
        assertEquals("From account", item.mediaMetadata.title)
    }

    @Test
    fun savedRecentChapterKeepsItsBookWhenProgressMovedOn() = runBlocking {
        Audiobooks.init(context)
        Audiobooks.save("book:moved/2", 30_000, "Moved", "Reader")
        val old = MediaItem.Builder().setMediaId("recent|book:moved/1").build()
        val item = car.resolve(listOf(old), 0, 0L).mediaItems.single()
        assertEquals("book:moved/1", item.mediaId)
        assertEquals("Moved", item.mediaMetadata.albumTitle)
        assertEquals("Reader", item.mediaMetadata.artist)
    }

    @Test
    fun explicitSongsAreFilteredFromHistoryShortcutsMixesAndLiked() = runBlocking {
        History.init(context)
        val explicit = songs.first().copy(isExplicit = true)
        LibraryStore.setLiked(explicit, false)
        LibraryStore.setLiked(explicit, true)
        History.record(explicit, 90_000)
        val daily = com.opentune.data.history.DailyMixes
        val before = daily.latest
        try {
            daily.publish(listOf(com.opentune.data.history.DailyMixes.Mix("test", "Test", "", listOf(explicit, songs[1]))))
            car.hideExplicit = { true }
            for (parent in listOf(CarLibrary.RECENT, CarLibrary.HOME, "mix:test", CarLibrary.LIKED)) {
                assertTrue(car.children(parent, null).none { it.mediaId.endsWith(explicit.videoId) })
            }
            car.hideExplicit = { false }
            assertTrue(car.children(CarLibrary.RECENT, null).any { it.mediaId.endsWith(explicit.videoId) })
        } finally {
            daily.publish(before)
        }
    }

    @Test
    fun partialBookKeepsUndownloadedChaptersInOrder() = runBlocking {
        Audiobooks.init(context)
        val ids = (1..5).map { "book:sparse/$it.mp3" }
        Audiobooks.rememberChapters("sparse", ids.mapIndexed { i, id -> Audiobooks.Chapter(id, i + 1, id, 60_000L) })
        Audiobooks.save(ids[1], 21_000, "Sparse", "Reader")
        withDownloadedFiles(listOf(ids[1], ids[4])) {
            car.loadBook = { _, _ -> throw IOException("No catalogue") }
            val tile = car.homeResumeItems().single { it.mediaId.endsWith(ids[1]) }
            val queue = car.resolve(listOf(tile), 0, 0)
            assertEquals(ids, queue.mediaItems.map { it.mediaId })
            assertEquals(1, queue.startIndex)
            assertEquals(21_000L, queue.startPositionMs)
            assertEquals(listOf("https", "file", "https", "https", "file"), queue.mediaItems.map { it.localConfiguration?.uri?.scheme })
            Audiobooks.save(ids[1], 60_000, "Sparse", "Reader", reachedEnd = true)
            assertEquals(2, car.resolve(listOf(tile), 0, 0).startIndex)
        }
    }

    @Test
    fun lastChapterCanBeInferredFromQueueButNotDownloads() = runBlocking {
        Audiobooks.init(context)
        val queue = listOf("book:fromQueue/one", "book:fromQueue/two")
        Audiobooks.save(queue.last(), 40_000, "Book", "Author", reachedEnd = true, queueChapters = queue)
        assertTrue(Audiobooks.progress.value.getValue("fromQueue").finished)
        val files = listOf("book:fromFiles/10.mp3", "book:fromFiles/2.mp3")
        withDownloadedFiles(files) {
            Audiobooks.save(files.first(), 40_000, "Book", "Author", reachedEnd = true)
            // What was kept of a book doesn't say where it ends, queued together or not.
            assertFalse(Audiobooks.progress.value.getValue("fromFiles").finished)
            Audiobooks.save(files.last(), 40_000, "Book", "Author", reachedEnd = true, queueChapters = files.reversed())
            assertFalse(Audiobooks.progress.value.getValue("fromFiles").finished)
        }
    }

    @Test
    fun aPartlyDownloadedBookPlaysItsOtherChaptersToo() = runBlocking {
        Audiobooks.init(context)
        val ids = (1..4).map { "book:partly/$it.mp3" }
        val tile = MediaItem.Builder().setMediaId("book-continue|${ids[1]}").build()
        Audiobooks.save(ids[1], 45_000L, "Book", "Reader")
        withDownloadedFiles(listOf(ids[0], ids[1], ids[3])) {
            car.loadBook = { _, _ -> Audiobooks.BookPage(Audiobooks.Book("partly", "Book", "Reader"), null, null,
                ids.mapIndexed { i, id -> Audiobooks.Chapter(id, i + 1, "Part ${i + 1}", 60_000L) }) }
            val row = MediaItem.Builder().setMediaId("${CarLibrary.BOOK_PAGE}partly|${ids[1]}").build()
            for (tapped in listOf(tile, row)) {
                val queue = car.resolve(listOf(tapped), 0, 0L)
                assertEquals(ids, queue.mediaItems.map { it.mediaId })
                assertEquals(1, queue.startIndex)
                assertEquals("file", queue.mediaItems[1].localConfiguration?.uri?.scheme)
            }
            // The book can't be read, but its order is known: each chapter keeps a name of its own.
            Audiobooks.rememberChapters("partly", ids.mapIndexed { i, id -> Audiobooks.Chapter(id, i + 1, "Part ${i + 1}", 60_000L) })
            val cold = CarLibrary(context).apply { online = { true }; loadBook = { _, _ -> throw IOException("Timeout") } }
            val queue = cold.resolve(listOf(tile), 0, 0L)
            assertEquals(ids, queue.mediaItems.map { it.mediaId })
            assertEquals("Chapter 3", queue.mediaItems[2].mediaMetadata.title)
            // The next tap asks for the book again.
            cold.loadBook = { _, _ -> Audiobooks.BookPage(Audiobooks.Book("partly", "Book", "Reader"), null, null,
                ids.mapIndexed { i, id -> Audiobooks.Chapter(id, i + 1, "Part ${i + 1}", 60_000L) }) }
            assertEquals("Part 3", cold.resolve(listOf(row), 0, 0L).mediaItems[2].mediaMetadata.title)
            // Without a connection only what's here can play.
            cold.online = { false }
            assertEquals(listOf(ids[0], ids[1], ids[3]), cold.resolve(listOf(tile), 0, 0L).mediaItems.map { it.mediaId })
        }
    }

    @Test
    fun pagesShownOfflineLoadAgainOnceConnected() = runBlocking {
        val told = mutableListOf<String>()
        val library = CarLibrary(context, onRowsChanged = { parent, _ -> told += parent })
        library.online = { false }
        library.children(CarLibrary.LIBRARY, null)
        runCatching { library.children(CarLibrary.BROWSE, null) }
        library.networkChanged()
        assertEquals(emptyList<String>(), told)
        library.online = { true }
        library.networkChanged()
        assertEquals(setOf(CarLibrary.LIBRARY, CarLibrary.BROWSE), told.toSet())
        library.networkChanged()
        assertEquals(2, told.size)
        // A page that failed for want of a connection is told too.
        library.online = { false }
        runCatching { library.children(CarLibrary.BOOKS, null) }
        library.online = { true }
        library.networkChanged()
        assertEquals(CarLibrary.BOOKS, told.last())
    }

    @Test
    fun missingChapterInFallbackReloadsTheCatalogueWhenTapped() = runBlocking {
        val id = "retried"
        val parent = CarLibrary.BOOK_PAGE + id
        val ids = listOf("book:retried/1.mp3", "book:retried/2.mp3")
        withDownloadedFiles(ids.take(1)) {
            assertEquals(1, car.children(parent, null).size)
            car.loadBook = { _, _ -> Audiobooks.BookPage(Audiobooks.Book(id, "Title", "Author"), null, null,
                ids.mapIndexed { index, chapter -> Audiobooks.Chapter(chapter, index + 1, chapter, 50_000L) }) }
            val tapped = MediaItem.Builder().setMediaId("$parent|${ids.last()}").build()
            val queue = car.resolve(listOf(tapped), 0, 0L)
            assertEquals(ids, queue.mediaItems.map { it.mediaId })
            assertEquals(1, queue.startIndex)
        }
    }

    @Test
    fun emptyFailedBookReturnsAnErrorAndRecommendationsAreCached() = runBlocking {
        try {
            car.children(CarLibrary.BOOK_PAGE + "absent", null)
            throw AssertionError("Expected an I/O error")
        } catch (_: IOException) {
            // PlaybackService translates this into ERROR_IO.
        }
        Audiobooks.init(context)
        var requests = 0
        car.loadPopular = {
            requests++
            listOf(Audiobooks.Book("discover", "New title", "Author"))
        }
        repeat(2) { assertTrue(car.children(CarLibrary.BOOKS, null).any { it.mediaId.endsWith("discover") }) }
        assertEquals(1, requests)
    }

    /** For what only Robolectric's Windows build does differently; phones and CI don't. */
    private fun assumeNotWindows() = org.junit.Assume.assumeFalse(System.getProperty("os.name").orEmpty().startsWith("Windows"))

    private suspend fun withDownloadedFiles(ids: List<String>, check: suspend () -> Unit) {
        val file = File(context.cacheDir, "car-chapter.mp3").apply { writeText("local audio") }
        ids.forEach { id ->
            Downloads.put(id) { DownloadEntry(SongRef(id, id, "Reader"), DownloadState.DONE, path = file.path) }
        }
        try {
            check()
        } finally {
            file.delete()
            ids.forEach { id -> Downloads.put(id) { it!!.copy(state = DownloadState.FAILED) } }
        }
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun invalidArtworkIsNeverPublishedAndCanBeRetried() {
        // Robolectric keeps a decoded file open for a while, and Windows renames no open file.
        assumeNotWindows()
        val file = java.io.File(context.cacheDir, "test-cover")
        fun cache(bytes: ByteArray, type: String) =
            bytes.toResponseBody(type.toMediaType()).use { ArtworkProvider.cacheImage(it, file) }
        val cover = java.io.ByteArrayOutputStream().apply {
            Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        try {
            assertNull(cache("<html>error</html>".toByteArray(), "image/jpeg"))
            assertNull(cache(cover.copyOf(16), "image/png"))
            // Cut short with no length said: the decoder may still make a picture of it.
            assertNull(cover.copyOf(cover.size - 6).inputStream().source().buffer().asResponseBody("image/png".toMediaType(), -1L).use { ArtworkProvider.cacheImage(it, file, sure = false) })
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
    fun aPictureCutOffIsKnownByItsFormat() {
        val file = File(context.cacheDir, "cut")
        fun whole(vararg bytes: Int) = file.apply { writeBytes(ByteArray(bytes.size) { bytes[it].toByte() }) }.let(ArtworkProvider::hasEnd)
        assertTrue(whole(0xFF, 0xD8, 1, 2, 0xFF, 0xD9, 0, 0))
        assertFalse(whole(0xFF, 0xD8, 1, 2, 3))
        assertTrue(whole('G'.code, 'I'.code, 'F'.code, 1, 0x3B, 0))
        assertFalse(whole('G'.code, 'I'.code, 'F'.code, 1))
        assertTrue(whole('R'.code, 'I'.code, 'F'.code, 'F'.code, 2, 0, 0, 0, 1, 2))
        assertFalse(whole('R'.code, 'I'.code, 'F'.code, 'F'.code, 9, 0, 0, 0, 1, 2))
        file.delete()
    }

    // The phone's saved Home and later shelves don't say whose they are.
    @Test
    fun anotherAccountsShelvesAreNotShownAfterSwitching() = runBlocking {
        val more = MusicRepository::class.java.getDeclaredField("_homeMore").apply { isAccessible = true }
            .get(MusicRepository) as kotlinx.coroutines.flow.MutableStateFlow<List<com.opentune.data.model.HomeShelf>>
        fun shelf(title: String) = com.opentune.data.model.HomeShelf(title, listOf(ShelfItem("Song", "Artist", null, "video$title", null)))
        val library = CarLibrary(context) { null }.apply { online = { true }; loadHome = { emptyList() } }
        var signedIn: String? = null
        library.account = { signedIn }
        suspend fun groups() = library.children(CarLibrary.HOME, null).mapNotNull { it.mediaMetadata.extras?.getString(MediaConstants.EXTRAS_KEY_CONTENT_STYLE_GROUP_TITLE) }
        try {
            more.value = listOf(shelf("Theirs"))
            assertTrue("Theirs" in groups())
            // The account store opening isn't a switch.
            signedIn = "a"
            assertTrue("Theirs" in groups())
            signedIn = "b"
            assertFalse("Theirs" in groups())
            more.value = listOf(shelf("Mine"))
            assertTrue("Mine" in groups())
        } finally {
            more.value = emptyList()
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
        assertTrue(ArtworkProvider.isImageHeader("\u0000\u0000\u0000 ftypavif".toByteArray()))
        assertTrue(ArtworkProvider.isImageHeader("\u0000\u0000\u0000 ftypheic".toByteArray()))
        assertTrue(ArtworkProvider.isImageHeader("BM\u0000\u0000".toByteArray()))
        assertTrue(!ArtworkProvider.isImageHeader("\u0000\u0000\u0000 ftypmp42".toByteArray()))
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
        val rows = car.children(library.single { it.mediaId == CarLibrary.LIKED }.mediaId, null)
        assertEquals("Shuffle", rows.first().mediaMetadata.title)
        assertTrue(rows.first().mediaMetadata.isPlayable == true)
        val liked = rows.drop(1)
        assertEquals(songs.map { "${CarLibrary.LIKED}|${it.videoId}" }, liked.map { it.mediaId })
        assertTrue(liked.all { it.mediaMetadata.isPlayable == true })
        // Artwork goes through the app's content provider, which Android Auto can read.
        assertEquals("content", liked.first().mediaMetadata.artworkUri?.scheme)
    }

    @Test
    fun tappingASongQueuesItsListFromThere() = runBlocking {
        val tapped = car.children(CarLibrary.LIKED, null)[2] // after Shuffle and the first song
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
