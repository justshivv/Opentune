package com.opentune.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.ExploreFeed
import com.opentune.data.library.LibraryStore
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.LyricWord
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.model.MoodGenre
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.radio.Radio
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.SoundSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.data.together.Member
import com.opentune.data.together.RoomCode
import com.opentune.data.together.Together
import com.opentune.data.together.Track
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.SectionHeader
import com.opentune.ui.explore.ExploreBoard
import com.opentune.ui.player.PlayerActions
import com.opentune.ui.player.PlayerLayout
import com.opentune.ui.player.PlayerUiState
import com.opentune.ui.podcasts.EpisodeRow
import com.opentune.ui.podcasts.ShowRow
import com.opentune.ui.radio.StationRow
import com.opentune.ui.theme.OpenTuneTheme
import com.opentune.ui.together.RoomView
import java.io.File
import kotlinx.coroutines.Dispatchers
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The website's screenshots: the app's own screens, with made-up songs, shows and stations and
 * covers drawn for them, so nobody's artwork is used. The covers aren't kept here at full size, so
 * this runs only when OPENTUNE_SHOT_ART points at a folder of them (name.jpg), and writes to
 * build/screenshots/readme.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class ReadmeScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val art = System.getenv("OPENTUNE_SHOT_ART")?.let(::File)

    /** Cover "name" is served from art/name.jpg for any URL ending in /name.jpg. */
    private fun cover(name: String) = "https://covers.invalid/$name.jpg"

    @Before fun setUp() {
        assumeTrue(art?.isDirectory == true)
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        AppSettings.init(context)
        LibraryStore.init(context)
        val engine = FakeImageLoaderEngine.Builder().apply {
            art!!.listFiles { f -> f.extension == "jpg" }!!.forEach { f ->
                val bmp = BitmapFactory.decodeFile(f.path)
                intercept({ it is String && it.substringBefore('?').endsWith("/${f.name}") }, android.graphics.drawable.BitmapDrawable(context.resources, bmp).asImage())
            }
        }.build()
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context).components { add(engine) }.coroutineContext(Dispatchers.Unconfined).build(),
        )
    }

    private fun shoot(name: String, dark: Boolean = true, content: @Composable () -> Unit) {
        compose.setContent {
            OpenTuneTheme(ThemeSettings().copy(mode = if (dark) com.opentune.data.settings.ThemeMode.DARK else com.opentune.data.settings.ThemeMode.LIGHT, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(top = 28.dp)) { content() }
                }
            }
        }
        capture(name)
    }

    private fun capture(name: String) {
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val dir = File("build/screenshots/readme").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun song(art: String, title: String, artist: String, length: String, album: String = title) =
        Song("made-up-$art", title, artist, cover(art), length, albumName = album)

    private val lowSun = song("dunes", "Low Sun", "Ona Verrel", "3:34")
    private val ferry = song("ferry", "Last Ferry Out", "Halcyon Wick", "4:08", "Night Crossing")
    private val glass = song("glass", "Glasshouse", "Juno Ashgrove", "3:12")
    private val moons = song("moons", "Paper Moons", "Low Orbit Choir", "3:51")
    private val signal = song("signal", "Slow Signal", "Theo Marchetti Trio", "5:02")
    private val marigold = song("marigold", "Marigold Road", "Tara Ninth", "2:58")
    private val kites = song("kites", "Let It Climb", "The Kite Hours", "3:40")
    private val bloom = song("bloom", "Static Bloom", "Mirelle Oster", "3:27")
    private val postcards = song("harbour", "Postcards", "Saffron Lane", "3:05")
    private val queue = listOf(lowSun, ferry, glass, moons)
    private val noActions = PlayerActions({}, {}, {}, {}, {}, {}, {}, {}, {})

    private fun player(
        song: Song,
        lyrics: com.opentune.ui.LyricsState,
        initialLyrics: Boolean,
        position: Long,
        style: com.opentune.data.settings.PlayerStyle = com.opentune.data.settings.PlayerStyle.CLASSIC,
        fullCover: Boolean = false,
        controls: com.opentune.data.settings.ControlStyle = com.opentune.data.settings.ControlStyle.BLOOM,
        playing: Boolean = true,
        theme: ThemeSettings = ThemeSettings(),
    ): @Composable () -> Unit {
        // Which stream this is, so the quality plate reads as it does while a song plays.
        com.opentune.data.NerdStats.onPlaybackSource(com.opentune.data.NerdStats.Source("YouTube Music", kbps = 141, mediaId = song.videoId))
        val state = PlayerUiState(
            song = song, isPlaying = playing, isSounding = playing, isBuffering = false, hasNext = true, shuffle = false, repeatMode = Player.REPEAT_MODE_OFF,
            durationMs = 200_000, lyrics = lyrics, queue = queue, currentIndex = 0, upNext = listOf(1, 2, 3),
            sound = SoundSettings(), theme = theme, source = song.albumName,
            // What YouTube Music streams to everyone, which is what these songs would be playing.
            audioFormat = com.opentune.playback.AudioFormatInfo("opus", 141, 48_000, 2, mime = "audio/opus"),
            // Liquid Glass needs the GPU's shaders, which this software drawing can't run; the frosted look stands in.
            // The new designs move every frame while playing; a still needs that held, or the test never goes idle.
            ui = com.opentune.data.settings.InterfaceSettings(playerStyle = style, reduceAnimation = true, fullScreenCover = fullCover, controlStyle = controls),
        )
        return { PlayerLayout(state, position = { position }, buffered = { position + 30_000 }, actions = noActions, initialLyrics = initialLyrics) }
    }

    private val noWords = com.opentune.ui.LyricsState.NotFound

    @Test fun nowPlaying() = shoot("player", content = player(ferry, noWords, false, 64_000))

    @Test fun fullCover() = shoot("player-full-cover", content = player(lowSun, noWords, false, 64_000, fullCover = true))

    /** Each button design, playing and paused, swapped into one composition (a test can set content only once). */
    @Test fun buttons() {
        // Orbit's comet circles for as long as music plays, so this one runs on a hand-moved clock.
        compose.mainClock.autoAdvance = false
        var shown by androidx.compose.runtime.mutableStateOf<@Composable () -> Unit>({})
        var first = true
        com.opentune.data.settings.ControlStyle.entries.forEach { c ->
            listOf(true, false).forEach { playing ->
                shown = player(lowSun, noWords, false, 64_000, controls = c, playing = playing)
                val name = "buttons-${c.name.lowercase()}-${if (playing) "playing" else "paused"}"
                if (first) shoot(name) { shown() } else capture(name)
                first = false
            }
        }
    }

    @Test fun appleInspired() = shoot("style-apple-inspired", content = player(lowSun, noWords, false, 64_000, com.opentune.data.settings.PlayerStyle.APPLE_MUSIC, fullCover = true))
    @Test fun amoledPlayer() = shoot("player-amoled", content = player(signal, noWords, false, 64_000, com.opentune.data.settings.PlayerStyle.APPLE_MUSIC, theme = ThemeSettings(playerBackground = com.opentune.data.settings.PlayerBackground.AMOLED)))

    // The record turns on every frame, and is stopped only by a hand-moved clock.
    @Test fun vinyl() {
        compose.mainClock.autoAdvance = false
        shoot("style-vinyl", content = player(signal, noWords, false, 64_000, com.opentune.data.settings.PlayerStyle.VINYL))
    }
    @Test fun minimal() = shoot("style-minimal", content = player(kites, noWords, false, 64_000, com.opentune.data.settings.PlayerStyle.MINIMAL))
    @Test fun cassette() = shoot("style-cassette", content = player(marigold, noWords, false, 64_000, com.opentune.data.settings.PlayerStyle.CASSETTE))
    @Test fun halo() = shoot("style-halo", content = player(glass, noWords, false, 64_000, com.opentune.data.settings.PlayerStyle.HALO))
    @Test fun polaroid() = shoot("style-polaroid", content = player(postcards, noWords, false, 64_000, com.opentune.data.settings.PlayerStyle.POLAROID))

    /** The layout that is all words, on words written for this picture. */
    @Test fun lyrics() {
        val text = listOf(
            "We cut the moon from paper", "And we hung it on a wire", "You said it wouldn't last the night",
            "I said it's all we require", "So turn the lamp down, darling", "Let the room go blue",
            "Paper moons are good enough", "When I'm looking up with you",
        )
        val lines = text.mapIndexed { i, t ->
            val start = 40_000L + i * 5_000L
            val words = t.split(' ')
            LyricLine(start, start + 5_000, t, words.mapIndexed { j, w -> LyricWord("$w ", start + j * 5_000L / words.size, start + (j + 1) * 5_000L / words.size) }, wordSynced = true)
        }
        shoot("lyrics", content = player(moons, com.opentune.ui.LyricsState.Found(Lyrics.Synced(lines, "LRCLIB")), true, 53_000, com.opentune.data.settings.PlayerStyle.LYRICS_FIRST))
    }

    @Test fun explore() {
        val artists = listOf(lowSun, ferry, glass, moons, signal).mapIndexed { i, s -> ExploreFeed.Artist("UC$i", s.artist, s.thumbnailUrl) }
        fun albums(vararg songs: Song, from: String, kind: ExploreFeed.Kind) =
            songs.map { ExploreFeed.Tile.Item(ShelfItem(it.albumName!!, "Album", it.thumbnailUrl, null, "MPRE${it.videoId}"), from, kind) }
        val canvas = ExploreFeed.Canvas(
            artists = artists,
            tiles = ExploreFeed.weave(
                listOf(
                    listOf("Chill", "Workout", "Focus", "Party", "Sleep", "Romance").map { ExploreFeed.Tile.Mood(MoodGenre(it, "FEmusic_moods_and_genres_category", it), ExploreFeed.Kind.MOOD) },
                    albums(kites, marigold, bloom, moons, from = "New albums", kind = ExploreFeed.Kind.NEW),
                    albums(lowSun, signal, from = "Charts", kind = ExploreFeed.Kind.CHART),
                ),
            ),
        )
        shoot("explore") { ExploreBoard(canvas, PaddingValues(), null, {}, {}, {}) }
    }

    @Test fun radio() {
        val found = listOf(
            Triple("Lantern FM 92.3", "glass", 1.8), Triple("Harbour Jazz 101.5", "signal", 3.2), Triple("Radio Marigold", "marigold", 4.6),
            Triple("Night Bus 98.1", "avenue", 7.4), Triple("The Long Wave", "tidal", 9.0), Triple("Kite Radio 105.3", "kites", 12.5),
            Triple("Static Garden", "bloom", 15.1), Triple("Prism 88.7", "prism", 21.0), Triple("Slow Coast Radio", "harbour", 28.3),
            Triple("Paper Moon Classics", "moons", 36.2),
        ).mapIndexed { i, (name, art, km) ->
            Radio.Nearby(Radio.Station("s$i", name, "https://covers.invalid/$art", cover(art), codec = if (i % 3 == 1) "MP3" else "AAC", bitrate = listOf(128, 192, 96, 320)[i % 4], state = "Delhi"), km)
        }
        shoot("radio") {
            Column {
                com.opentune.ui.components.PageHeader("Radio", onBack = {})
                SectionHeader("Live near you", subtitle = "${found.size} stations within 36 km")
                found.forEach { StationRow(it.station, false, {}, details = it.station.nearbyDetails(it.distanceKm)) }
            }
        }
    }

    @Test fun together() {
        // The frosted buttons need a GPU's blur; the plain ones draw here.
        AppSettings.updateUi { it.copy(reduceBlur = true) }
        val room = Together.Room(
            code = RoomCode.parse("K7QX-M2PA-9DTE")!!, hosting = true, myName = "Asha", phase = Together.Phase.Live, relays = 6,
            members = listOf(Member("a", "Asha", host = true), Member("b", "Ravi"), Member("c", "Meera")),
            hostName = "Asha", track = Track(bloom.videoId, bloom.title, bloom.artist, bloom.thumbnailUrl),
            chat = listOf(
                Together.ChatLine("", "Ravi joined", system = true),
                Together.ChatLine("Ravi", "who found this one"),
                Together.ChatLine("Asha", "turn it up", mine = true),
            ),
        )
        shoot("together") { RoomView(room, onBack = {}) }
    }

    @Test fun podcasts() {
        val actions = SongActions(null, false, { _, _, _, _ -> }, {}, {})
        val shows = listOf(
            PodcastShow("MPSPink", "Liner Notes", "Ines Calloway", cover("podink")), PodcastShow("MPSPlab", "Small Wonders", "Dev Aranha", cover("podlab")),
            PodcastShow("MPSPsea", "The Long Way Home", "Marit Solberg", cover("podsea")),
        )
        val episodes = listOf(
            Triple(0, "The song that took nine years", "42 min"), Triple(2, "Three days on a slow train", "1 hr 4 min"),
            Triple(1, "Why bread rises", "26 min"), Triple(0, "A chorus written in a lift", "38 min"),
        ).mapIndexed { i, (s, t, d) ->
            val show = shows[s]
            PodcastEpisode("ep$i", t, show.title, show.browseId, show.thumbnailUrl, published = listOf("Dec 31", "Dec 30", "Dec 28", "Dec 24")[i], durationText = d)
        }
        shoot("podcasts") {
            Column {
                com.opentune.ui.components.PageHeader("Podcasts", onBack = {})
                SectionHeader("Your shows")
                shows.forEach { ShowRow(it) {} }
                SectionHeader("Latest episodes")
                episodes.forEach { EpisodeRow(it, actions, showShow = true, onOpenShow = {}) {} }
            }
        }
    }

    @Test fun library() {
        val actions = SongActions(null, false, { _, _, _, _ -> }, {}, {})
        val nav = com.opentune.ui.library.LibraryNav({}, {}, {}, {}, {}, {}, {}, {}, {})
        shoot("library") { com.opentune.ui.library.LibraryScreen(androidx.compose.foundation.layout.PaddingValues(), actions, nav) }
    }
}
