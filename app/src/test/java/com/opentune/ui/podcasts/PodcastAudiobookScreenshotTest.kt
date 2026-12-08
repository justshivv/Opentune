package com.opentune.ui.podcasts

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.audiobooks.Audiobooks
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.PageLayout
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.ChromeTab
import com.opentune.ui.LocalAppLayout
import com.opentune.ui.NavChrome
import com.opentune.ui.NavRail
import com.opentune.ui.RAIL_GUTTER
import com.opentune.ui.ScreenCache
import com.opentune.ui.appLayout
import com.opentune.ui.browse.SongActions
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * An audiobook's page and the Podcasts tab, drawn with invented books, shows and episodes
 * (noisy descriptions, a Devanagari title, long chapter names), at phone and tablet sizes in
 * dark and light. To build/screenshots/podcast-audiobook/<size>, or under OPENTUNE_SHOTS_DIR.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class PodcastAudiobookScreenshotTest(private val size: String, private val look: Look) {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    enum class Look(val suffix: String, val dark: Boolean, val poster: Boolean = false) {
        DARK("dark", true), LIGHT("light", false), POSTER_DARK("poster-dark", true, poster = true),
    }

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        AppSettings.init(context)
        AppSettings.updateUi { it.copy(reduceAnimation = true, reduceBlur = true) }
        val engine = FakeImageLoaderEngine.Builder().apply {
            ART.forEachIndexed { i, colors ->
                intercept({ it is String && "/art$i." in it }, android.graphics.drawable.BitmapDrawable(context.resources, art(colors.first, colors.second, i)).asImage())
            }
            // An Archive cover: a pale, papery page with a dark figure, like a LibriVox one.
            intercept({ it is String && "archive.org/services/img/" in it }, android.graphics.drawable.BitmapDrawable(context.resources, art(0xFFE8E2CF.toInt(), 0xFFB89A6A.toInt(), 3)).asImage())
        }.default(android.graphics.drawable.BitmapDrawable(context.resources, art(0xFF3B1F5C.toInt(), 0xFFE0508A.toInt(), 0)).asImage()).build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components { add(engine) }.coroutineContext(Dispatchers.Unconfined).build())
    }

    private fun cover(i: Int) = "https://lh3.googleusercontent.com/art$i.jpg=w120-h120-l90-rj"
    private fun thumb(i: Int) = "https://i9.ytimg.com/vi/art$i.jpg"
    private val actions = SongActions(null, false, { _, _, _, _ -> }, {}, {})

    // ---- An audiobook --------------------------------------------------------------------------

    private val book = Audiobooks.Book("lantern_almanac_2601_librivox", "The Lantern Keeper's Almanac", "Edda Marrow", "1:12:14")
    private val description = "LibriVox recording of The Lantern Keeper's Almanac by Edda Marrow, translated by Oren Hale.\n" +
        "Read by Tamsin Vey.\n\nA keeper's notes on forty winters at the northern light: storms, ships, the birds that came " +
        "to the lamp, and the long quiet between them. Thirteen short chapters, read here as seven."

    private fun numbered() = listOf(
        "1 Laying the Lamp - 2 Counting the Oil" to 507_000L,
        "3 The Ship That Came In Sideways in the Great Autumn Storm - 4 What the Gulls Know About Tides" to 465_000L,
        "5 Salt - 6 Weak Glass and Strong" to 636_000L,
        "7 The Long Watch - 8 Variations in Fog" to 531_000L,
        "9 The Keeper on the March Along the Cliffs - 10 Terrain" to 882_000L,
        "11 The Nine Situations of a Lighthouse in Winter" to 776_000L,
        "12 The Attack By Fire - 13 The Use of Spare Wicks" to 539_000L,
    ).mapIndexed { i, (t, d) -> Audiobooks.Chapter("book:${book.id}/ch$i.mp3", i + 1, t, d) }

    private fun plain() = listOf(
        "Preface" to 95_000L, "The Harbour at Dawn" to 1_240_000L, "Oil" to 610_000L,
        "A Letter From the Mainland, Which Arrived Three Weeks Late and Changed Everything for the Keeper" to 1_502_000L,
        "Fog" to 302_000L, "Afterword" to 188_000L,
    ).mapIndexed { i, (t, d) -> Audiobooks.Chapter("book:${book.id}/p$i.mp3", i + 1, t, d) }

    private fun progress(chapter: Audiobooks.Chapter, at: Long) =
        Audiobooks.Progress(book.id, chapter.id, at, System.currentTimeMillis(), book.title, book.author)

    @Test fun audiobook() {
        val chapters = numbered()
        shoot("audiobook") { padding ->
            AudiobookPage(book.id, Audiobooks.BookPage(book, description, null, chapters), null, progress(chapters[2], 252_000), padding, actions, onBack = {}, onRetry = {})
        }
    }

    @Test fun audiobookFresh() {
        shoot("audiobook-fresh") { padding ->
            AudiobookPage(book.id, Audiobooks.BookPage(book, description, null, numbered()), null, null, padding, actions, onBack = {}, onRetry = {})
        }
    }

    @Test fun audiobookPlainTitles() {
        val chapters = plain()
        shoot("audiobook-plain") { padding ->
            AudiobookPage(book.id, Audiobooks.BookPage(book, "A keeper's notes.", null, chapters), null, progress(chapters[3], 1_100_000), padding, actions, onBack = {}, onRetry = {})
        }
    }

    // ---- The Podcasts tab ----------------------------------------------------------------------

    private val shows = listOf(
        PodcastShow("MPSPa", "Figuring Out the Harbour With Ilan Varo", "Ilan Varo", cover(2)),
        PodcastShow("MPSPb", "एकांतिक वार्तालाप (Ekantik Varta)", "Bhajan Path", cover(4)),
        PodcastShow("MPSPc", "Sunday Suspense Hour | Radio Lantern", "Radio Lantern", cover(7)),
        PodcastShow("MPSPd", "The Slow Kitchen", "Mara Quill", cover(5)),
    )

    private val episodes = listOf(
        PodcastEpisode(
            "e0", "कसाई बोला बकरियों को सुरक्षा दी जाएगी #EP3577 #riverstate #morningdesk #up", "Political Lantern", "MPSPe", thumb(1),
            description = "@lanternnews #RiverState #ElectionDesk #ChiefCommissioner #Assembly #Citizens #IndianDemocrac…",
            published = "23h ago", durationText = "17 min",
        ),
        PodcastEpisode(
            "e1", "Did the Harbour Board Sink the Ferry Plan - Or Are the Islanders to Blame? | Oren Vale", "Island Social Tracker", "MPSPf", thumb(2),
            description = "🔴 Subscribe To The Channel & Support Our Work! - https://www.patreon.com/islandtracker or YT Join Button …",
            published = "1d ago", durationText = "15 min",
        ),
        PodcastEpisode(
            "e2", "राहुल ने सुबह मीटिंग में बुलाया! मछुआरों के लिए 23 नावें जुटेंगी!", "Harsh Vardan Notes", "MPSPg", thumb(3),
            description = "#thelanternlauncher #ashokriver #harbourboard #islanders #ferryplan #morningdesk #mkboats …",
            published = "1d ago", durationText = "31 min",
        ),
        PodcastEpisode(
            "e3", "परिसीमन पर बड़ा दांव, बंदरगाह में कैसे बंटेंगी सीटें?: Reporters Off Deck", "Reporters Off Deck | रिपोर्टर्स ऑफ डेक", "MPSPh", thumb(4),
            description = "परिसीमन को लेकर सरकार के पास क्या योजना है? आखिर नंबर कहां से आएंगे और इस बार विपक्ष की रणनीति क्या होगी? क्या द्वीप दल साथ आएंगे?",
            published = "1d ago", durationText = "1 hr 4 min",
        ),
        PodcastEpisode(
            "e4", "The Lantern and the Lighthouse Podcast | Harbour Talks | Ilan Varo | Tide Insurance", "Harbour Talks Podcast", "MPSPi", thumb(5),
            description = "Two old keepers talk about the winter the light went out, the ferry that never came, and what they would do differently. Follow us on Instagram: instagram.com/harbourtalks",
            published = "1d ago", durationText = "49 min",
        ),
        PodcastEpisode(
            "e5", "#1458 Ekantik Varta & Darshan / Shri Hit Lantern Ji", "Bhajan Path", "MPSPb", thumb(6),
            description = null, published = "2d ago", durationText = "38 min",
        ),
    )

    private fun podcastsHome() {
        // One episode started, so Continue listening and a row's progress show.
        Podcasts.starting(episodes[4])
        Podcasts.savePosition(episodes[4].videoId, 1_320_000, 2_940_000)
        val seeds = Podcasts.seeds(Podcasts.progress.value).map { it.videoId }.sorted().joinToString(",")
        ScreenCache.put(
            "podcasts:home:${com.opentune.data.innertube.Innertube.currentRegion}:$seeds",
            Podcasts.Home(
                popular = episodes,
                shows = shows,
                more = listOf("Society & culture" to shows.reversed()),
                suggested = emptyList(),
            ),
        )
    }

    @Test fun podcasts() {
        podcastsHome()
        shoot("podcasts") { padding -> PodcastsScreen(padding, actions, onOpenShow = {}, onOpenSettings = {}, onOpenAudiobooks = {}, onOpenLibrary = {}) }
    }

    // ---- Episode rows, one of each kind ---------------------------------------------------------

    /** New, started, played, a title full of "|" credits, Devanagari, no description, no picture. */
    private val rowEpisodes = listOf(
        PodcastEpisode(
            "r0", "Why Lighthouses Stopped Needing Keepers", "Harbour Talks Podcast", "MPSPi", thumb(2),
            description = "Automation came to the coast in a single decade. Two former keepers on what was lost, what was gained, and the night the last lamp was switched to a timer.",
            published = "2d ago", durationText = "49 min",
        ),
        PodcastEpisode(
            "r1", "The Ferry That Never Came", "Harbour Talks Podcast", "MPSPi", thumb(5),
            description = "Two old keepers talk about the winter the light went out, the ferry that never came, and what they would do differently.",
            published = "1d ago", durationText = "49 min",
        ),
        PodcastEpisode(
            "r2", "Salt, Fog and the Long Watch", "The Slow Kitchen", "MPSPd", thumb(3),
            description = "Mara Quill cooks the keeper's winter stew and reads from the almanac between courses.",
            published = "Mar 4, 2026", durationText = "1 hr 12 min",
        ),
        PodcastEpisode(
            "r3", "The Lantern and the Lighthouse Podcast | Harbour Talks | Ilan Varo | Tide Insurance", "Harbour Talks Podcast", "MPSPi", thumb(5),
            description = "Two old keepers talk about the winter the light went out, the ferry that never came, and what they would do differently. Follow us on Instagram: instagram.com/harbourtalks",
            published = "1d ago", durationText = "49 min",
        ),
        PodcastEpisode(
            "r4", "परिसीमन पर बड़ा दांव, बंदरगाह में कैसे बंटेंगी सीटें? क्या द्वीप दल साथ आएंगे?", "Reporters Off Deck | रिपोर्टर्स ऑफ डेक", "MPSPh", thumb(4),
            description = "परिसीमन को लेकर सरकार के पास क्या योजना है? आखिर नंबर कहां से आएंगे और इस बार विपक्ष की रणनीति क्या होगी?",
            published = "1d ago", durationText = "1 hr 4 min",
        ),
        PodcastEpisode(
            "r5", "#1458 Ekantik Varta & Darshan / Shri Hit Lantern Ji", "Bhajan Path", "MPSPb", thumb(6),
            description = null, published = "2d ago", durationText = "38 min",
        ),
        PodcastEpisode(
            "r6", "Supercalifragilisticexpialidociouslighthousekeepingchronicles, Part Two", "Figuring Out the Harbour With Ilan Varo", "MPSPa", null,
            description = "No picture came with this one, so the row stands without it.",
            published = "3d ago", durationText = "2 hr 3 min",
        ),
    )

    @Test fun episodeRows() {
        // One started (22 of 49 minutes in) and one played to the end.
        Podcasts.starting(rowEpisodes[1])
        Podcasts.savePosition(rowEpisodes[1].videoId, 1_320_000, 2_940_000)
        Podcasts.starting(rowEpisodes[2])
        Podcasts.savePosition(rowEpisodes[2].videoId, 4_320_000, 4_320_000)
        shoot("episode-rows", crop = true) { padding ->
            androidx.compose.foundation.layout.Column(Modifier.padding(top = 24.dp).padding(padding)) {
                rowEpisodes.forEach { ep -> EpisodeRow(ep, actions, showShow = true, onOpenShow = {}) {} }
            }
        }
    }

    // ---- Drawing -------------------------------------------------------------------------------

    /** The rail AppRoot puts beside a page on a wide window, and the page's share of the width. */
    @Composable
    private fun Shell(page: @Composable (PaddingValues) -> Unit) {
        val config = LocalConfiguration.current
        val layout = appLayout(config.screenWidthDp, config.screenHeightDp, false)
        CompositionLocalProvider(LocalAppLayout provides layout) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                val start = if (layout.nav == NavChrome.RAIL) RAIL_GUTTER else 0.dp
                Box(
                    Modifier.align(Alignment.TopCenter).padding(start = start)
                        .then(layout.contentMaxWidthDp?.let { Modifier.widthIn(max = it.dp) } ?: Modifier).fillMaxSize(),
                ) { page(PaddingValues(bottom = 24.dp)) }
                if (layout.nav == NavChrome.RAIL) {
                    val tabs = listOf(
                        ChromeTab("Home", ImageVector.vectorResource(AppIcons.HomeOutline), ImageVector.vectorResource(AppIcons.Home)),
                        ChromeTab("Podcasts", ImageVector.vectorResource(AppIcons.Podcasts)),
                        ChromeTab("Library", ImageVector.vectorResource(AppIcons.LibraryMusicOutline), ImageVector.vectorResource(AppIcons.LibraryMusic)),
                    )
                    NavRail(tabs, 1, {}, searchSelected = false, onSearch = {}, modifier = Modifier.align(Alignment.CenterStart))
                }
            }
        }
    }

    /** [crop]: the picture cut off below the content, for a close-up of rows rather than a page. */
    private fun shoot(name: String, crop: Boolean = false, page: @Composable (PaddingValues) -> Unit) {
        AppSettings.updateUi { it.copy(pageLayout = if (look.poster) PageLayout.POSTER else PageLayout.CLASSIC) }
        var contentBottom = 0
        compose.setContent {
            OpenTuneTheme(ThemeSettings().copy(mode = if (look.dark) ThemeMode.DARK else ThemeMode.LIGHT, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
                    Shell { padding ->
                        Box(Modifier.onGloballyPositioned { contentBottom = it.size.height }) { page(padding) }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val full = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(full))
        val bitmap = if (crop && contentBottom in 1 until full.height) Bitmap.createBitmap(full, 0, 0, full.width, contentBottom) else full
        val root = System.getenv("OPENTUNE_SHOTS_DIR") ?: "build/screenshots/podcast-audiobook"
        val dir = File(root, size).apply { mkdirs() }
        File(dir, "$name-${look.suffix}.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        val ART = listOf(
            0xFF5C1F1F.toInt() to 0xFFE2553C.toInt(), 0xFF3A0B0B.toInt() to 0xFFD3271F.toInt(), 0xFF1F3A5C.toInt() to 0xFF5CB8E2.toInt(),
            0xFF1F5C3A.toInt() to 0xFF9BE25C.toInt(), 0xFF4A3B12.toInt() to 0xFFE2C25C.toInt(), 0xFF2C1F5C.toInt() to 0xFFA57CF0.toInt(),
            0xFF0F3D3D.toInt() to 0xFF4FD1C5.toInt(), 0xFF3D0F2E.toInt() to 0xFFF07CB4.toInt(),
        )

        /** A drawn cover: a glow over a ground, and a disc, placed by [seed]. */
        fun art(ground: Int, light: Int, seed: Int): Bitmap {
            val b = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(b)
            c.drawColor(ground)
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            p.shader = android.graphics.RadialGradient(200f + seed * 40f, 220f, 360f, light, ground and 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, 600f, 600f, p)
            p.shader = null
            p.color = 0x55000000
            c.drawCircle(420f - seed * 20f, 430f, 150f, p)
            return b
        }
    }
}

private const val P411 = "w411dp-h891dp-xxhdpi"
private const val P360 = "w360dp-h780dp-xxhdpi"
private const val TALL = "w411dp-h2000dp-xxhdpi"
private const val TABLET = "w1280dp-h880dp-land-xxhdpi"
private const val LAND = "w891dp-h411dp-land-xxhdpi"

@Config(sdk = [35], qualifiers = P411, application = android.app.Application::class)
class PodcastAudiobookPhoneDarkShots : PodcastAudiobookScreenshotTest("phone-411", PodcastAudiobookScreenshotTest.Look.DARK)

@Config(sdk = [35], qualifiers = P411, application = android.app.Application::class)
class PodcastAudiobookPhoneLightShots : PodcastAudiobookScreenshotTest("phone-411", PodcastAudiobookScreenshotTest.Look.LIGHT)

@Config(sdk = [35], qualifiers = P411, application = android.app.Application::class)
class PodcastAudiobookPhonePosterShots : PodcastAudiobookScreenshotTest("phone-411", PodcastAudiobookScreenshotTest.Look.POSTER_DARK)

@Config(sdk = [35], qualifiers = P360, application = android.app.Application::class)
class PodcastAudiobookSmallPhoneShots : PodcastAudiobookScreenshotTest("phone-360", PodcastAudiobookScreenshotTest.Look.DARK)

/** A phone so tall the whole page shows, to read every row at once. */
@Config(sdk = [35], qualifiers = TALL, application = android.app.Application::class)
class PodcastAudiobookTallDarkShots : PodcastAudiobookScreenshotTest("phone-411-tall", PodcastAudiobookScreenshotTest.Look.DARK)

@Config(sdk = [35], qualifiers = TALL, application = android.app.Application::class)
class PodcastAudiobookTallLightShots : PodcastAudiobookScreenshotTest("phone-411-tall", PodcastAudiobookScreenshotTest.Look.LIGHT)

@Config(sdk = [35], qualifiers = TALL, application = android.app.Application::class)
class PodcastAudiobookTallPosterShots : PodcastAudiobookScreenshotTest("phone-411-tall", PodcastAudiobookScreenshotTest.Look.POSTER_DARK)

@Config(sdk = [35], qualifiers = "w360dp-h2000dp-xxhdpi", application = android.app.Application::class)
class PodcastAudiobookSmallTallShots : PodcastAudiobookScreenshotTest("phone-360-tall", PodcastAudiobookScreenshotTest.Look.DARK)

@Config(sdk = [35], qualifiers = TABLET, application = android.app.Application::class)
class PodcastAudiobookTabletShots : PodcastAudiobookScreenshotTest("tablet-land", PodcastAudiobookScreenshotTest.Look.DARK)

/** A tablet on its side, drawn tall enough to show the whole page. */
@Config(sdk = [35], qualifiers = "w1280dp-h2200dp-xhdpi", application = android.app.Application::class)
class PodcastAudiobookTallTabletShots : PodcastAudiobookScreenshotTest("tablet-tall", PodcastAudiobookScreenshotTest.Look.DARK)

@Config(sdk = [35], qualifiers = LAND, application = android.app.Application::class)
class PodcastAudiobookLandscapeShots : PodcastAudiobookScreenshotTest("phone-land", PodcastAudiobookScreenshotTest.Look.DARK)
