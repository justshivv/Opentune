package com.opentune.ui.library

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.Collection
import com.opentune.data.download.DownloadEntry
import com.opentune.data.download.DownloadState
import com.opentune.data.download.DownloadedLists
import com.opentune.data.download.Downloads
import com.opentune.data.library.LibraryCache
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.PageLayout
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.ChromeTab
import com.opentune.ui.LocalAppLayout
import com.opentune.ui.LocalPageBleed
import com.opentune.ui.NavChrome
import com.opentune.ui.NavRail
import com.opentune.ui.PageBleed
import com.opentune.ui.RAIL_GUTTER
import com.opentune.ui.appLayout
import com.opentune.ui.browse.SongActions
import com.opentune.ui.pageBleedPadding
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
 * The page a downloaded playlist opens to, fully downloaded and part way, in the Classic and
 * Poster layouts, dark and light, beside the online playlist page it should match; to
 * build/screenshots/download-page/<size> (or the folder the opentune.shots property names).
 * Invented songs and drawn covers only. Each size is a subclass below.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class DownloadedListScreenshotTest(private val size: String) {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val context get() = ApplicationProvider.getApplicationContext<android.app.Application>()

    @Before fun setUp() {
        AppSettings.init(context)
        LibraryStore.init(context)
        LibraryCache.init(context)
        Downloads.init(context)
        DownloadedLists.init(context)
        AppSettings.updateUi { it.copy(reduceAnimation = true, reduceBlur = true) }
        val engine = FakeImageLoaderEngine.Builder().apply {
            ART.forEachIndexed { i, colors ->
                intercept({ it is String && "/art$i." in it }, android.graphics.drawable.BitmapDrawable(context.resources, art(colors.first, colors.second, i)).asImage())
            }
        }.default(android.graphics.drawable.BitmapDrawable(context.resources, art(0xFF3B1F5C.toInt(), 0xFFE0508A.toInt(), 0)).asImage()).build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components { add(engine) }.coroutineContext(Dispatchers.Unconfined).build())
    }

    private fun cover(i: Int) = "https://lh3.googleusercontent.com/art$i.jpg=w120-h120-l90-rj"

    private val songs = listOf(
        "Saanjh Ke Deewane (From \"Kaagaz Ki Kashti\")" to "Rehan Qadri, Meera Talwar",
        "Tere Bina Adhoori Si Yeh Raatein - Unplugged Version" to "Rehan Qadri",
        "Monsoon Letters" to "Ishaan Varde, Rehan Qadri",
        "Phir Wahi Gali" to "Rehan Qadri, Saba Noorani, Kabir Lal, The Paper Boat Collective",
        "Kinaare (Lofi Flip)" to "Rehan Qadri",
        "Bas Itna Sa Khwaab Hai, Bas Itni Si Baat Hai" to "Meera Talwar, Rehan Qadri",
        "Neend Na Aaye" to "Rehan Qadri",
        "Last Ferry Home" to "Rehan Qadri, Ishaan Varde",
    ).mapIndexed { i, (title, artist) -> Song("dl$i", title, artist, cover(i % 8), listOf("4:39", "3:41", "5:02", "3:44", "2:58", "4:17", "3:33", "4:05")[i]) }

    private val listId = "VLPLspotlightrehan"
    private val listTitle = "Spotlight: Rehan Qadri"
    private val playlist get() = Collection(listId, listTitle, "Playlist • 2026", cover(2), songs)
    private val actions = SongActions(null, false, { _, _, _, _ -> }, {}, {})

    /** Every song downloaded. */
    private fun full() {
        songs.forEach { s -> Downloads.put(s.videoId) { DownloadEntry(SongRef.of(s), DownloadState.DONE, progress = 1f) } }
        DownloadedLists.save(listId, listTitle, "Playlist • 2026", cover(2), songs.map { it.videoId })
    }

    /** Five downloaded, one failed, one on its way, one taken out of Downloads since. */
    private fun partial() {
        songs.forEachIndexed { i, s ->
            val state = when (i) {
                2 -> DownloadState.FAILED
                5 -> DownloadState.DOWNLOADING
                7 -> null
                else -> DownloadState.DONE
            }
            if (state != null) Downloads.put(s.videoId) { DownloadEntry(SongRef.of(s), state, progress = if (state == DownloadState.DOWNLOADING) 0.42f else if (state == DownloadState.DONE) 1f else 0f) }
        }
        DownloadedLists.save(listId, listTitle, "Playlist • 2026", cover(2), songs.map { it.videoId })
        // The page it came from, as the phone kept it, so the missing song's name is known.
        LibraryCache.save(playlist, LibraryCache.owner())
    }

    /** The rail beside a wide window's page, and the page's bleed under it, as AppRoot gives them. */
    @Composable
    private fun Shell(page: @Composable (PaddingValues) -> Unit) {
        val config = LocalConfiguration.current
        val layout = appLayout(config.screenWidthDp, config.screenHeightDp, false)
        CompositionLocalProvider(LocalAppLayout provides layout) {
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                val start = if (layout.nav == NavChrome.RAIL) RAIL_GUTTER else 0.dp
                val density = androidx.compose.ui.platform.LocalDensity.current
                val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
                val windowPx = constraints.maxWidth
                val bleed = if (layout.nav == NavChrome.DOCK) null else {
                    val (s, e) = with(density) { PageBleed.around(windowPx, start.roundToPx(), 0, layout.contentMaxWidthDp?.dp?.roundToPx(), direction) }
                    PageBleed({ s }, { e })
                }
                CompositionLocalProvider(LocalPageBleed provides bleed) {
                    Box(Modifier.fillMaxSize().pageBleedPadding(), propagateMinConstraints = true) { page(PaddingValues(bottom = 24.dp)) }
                }
                if (layout.nav == NavChrome.RAIL) {
                    val tabs = listOf(
                        ChromeTab("Home", ImageVector.vectorResource(AppIcons.HomeOutline), ImageVector.vectorResource(AppIcons.Home)),
                        ChromeTab("Radio", ImageVector.vectorResource(AppIcons.RadioOutline), ImageVector.vectorResource(AppIcons.Radio)),
                        ChromeTab("Podcasts", ImageVector.vectorResource(AppIcons.Podcasts)),
                        ChromeTab("Library", ImageVector.vectorResource(AppIcons.LibraryMusicOutline), ImageVector.vectorResource(AppIcons.LibraryMusic)),
                    )
                    NavRail(tabs, 3, {}, searchSelected = false, onSearch = {}, modifier = Modifier.align(Alignment.CenterStart))
                }
            }
        }
    }

    private fun shoot(name: String, dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent {
            OpenTuneTheme(ThemeSettings().copy(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) { content() }
            }
        }
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val dir = File(System.getProperty("opentune.shots") ?: "build/screenshots/download-page", size).apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun downloaded(name: String, layout: PageLayout, dark: Boolean, fixture: () -> Unit) {
        fixture()
        AppSettings.updateUi { it.copy(pageLayout = layout) }
        shoot(name, dark) { Shell { padding -> DownloadedListScreen(listId, padding, actions, onBack = {}) } }
    }

    private fun online(name: String, layout: PageLayout, dark: Boolean) {
        LibraryCache.save(playlist, LibraryCache.owner())
        AppSettings.updateUi { it.copy(pageLayout = layout) }
        shoot(name, dark) { Shell { padding -> com.opentune.ui.browse.CollectionScreen(listId, padding, actions, onBack = {}) } }
    }

    @Test fun fullClassicDark() = downloaded("full-classic-dark", PageLayout.CLASSIC, true, ::full)
    @Test fun fullClassicLight() = downloaded("full-classic-light", PageLayout.CLASSIC, false, ::full)
    @Test fun fullPosterDark() = downloaded("full-poster-dark", PageLayout.POSTER, true, ::full)
    @Test fun fullPosterLight() = downloaded("full-poster-light", PageLayout.POSTER, false, ::full)
    @Test fun partialClassicDark() = downloaded("partial-classic-dark", PageLayout.CLASSIC, true, ::partial)
    @Test fun partialClassicLight() = downloaded("partial-classic-light", PageLayout.CLASSIC, false, ::partial)
    @Test fun partialPosterDark() = downloaded("partial-poster-dark", PageLayout.POSTER, true, ::partial)
    @Test fun partialPosterLight() = downloaded("partial-poster-light", PageLayout.POSTER, false, ::partial)

    /** The page's menu, part way downloaded: the download's own actions last. */
    @Test fun menu() {
        partial()
        AppSettings.updateUi { it.copy(pageLayout = PageLayout.POSTER) }
        compose.setContent {
            OpenTuneTheme(ThemeSettings().copy(mode = ThemeMode.DARK, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background) { Shell { padding -> DownloadedListScreen(listId, padding, actions, onBack = {}) } }
            }
        }
        compose.mainClock.advanceTimeBy(3_000)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("More").performClick()
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithText("Remove download").assertExists()
        compose.onNodeWithText("Download missing").assertExists()
        compose.onNodeWithText("Open online version").assertExists()
        compose.onNodeWithText("Cancel downloads").assertExists()
        val back = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(back.width, back.height, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(bitmap)
        back.draw(canvas)
        val sheet = org.robolectric.shadows.ShadowDialog.getLatestDialog().window!!.decorView
        canvas.save()
        canvas.translate(0f, (back.height - sheet.height).toFloat())
        sheet.draw(canvas)
        canvas.restore()
        val dir = File(System.getProperty("opentune.shots") ?: "build/screenshots/download-page", size).apply { mkdirs() }
        File(dir, "menu-poster-dark.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /**
     * No connection and no copy of the list's own cover kept: the downloaded songs' covers,
     * read from their files, stand in for it.
     */
    @Test fun offlineCover() {
        val dir = File(context.filesDir, "art").apply { mkdirs() }
        songs.forEachIndexed { i, s ->
            val file = File(dir, "${s.videoId}.png")
            file.outputStream().use { art(ART[i % 8].first, ART[i % 8].second, i).compress(Bitmap.CompressFormat.PNG, 100, it) }
            Downloads.put(s.videoId) { DownloadEntry(SongRef.of(s), DownloadState.DONE, progress = 1f, artPath = file.path) }
        }
        // A list kept with no cover of its own.
        DownloadedLists.save(listId, listTitle, "Playlist • 2026", null, songs.map { it.videoId })
        AppSettings.updateUi { it.copy(pageLayout = PageLayout.CLASSIC) }
        shoot("offline-classic-dark", true) { Shell { padding -> DownloadedListScreen(listId, padding, actions, onBack = {}) } }
    }

    /** On a part-way list Play plays only what is on the phone, and no row carries a tick. */
    @Test fun playsOnlyDownloaded() {
        partial()
        var played: List<Song>? = null
        val playing = SongActions(null, false, { list, _, _, _ -> played = list }, {}, {})
        compose.setContent {
            OpenTuneTheme(ThemeSettings().copy(mode = ThemeMode.DARK, dynamicColor = false)) {
                Surface { Shell { padding -> DownloadedListScreen(listId, padding, playing, onBack = {}) } }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        compose.onNodeWithText("Play").performClick()
        org.junit.Assert.assertEquals(listOf("dl0", "dl1", "dl3", "dl4", "dl6"), played?.map { it.videoId })
        // Every song is downloaded unless its row says otherwise: no tick on each row.
        compose.onAllNodesWithContentDescription("Downloaded").assertCountEquals(0)
        compose.onNodeWithContentDescription("Retry download").assertExists()
    }

    /** The online playlist page with the same songs, for comparison. */
    @Test fun onlineClassicDark() = online("online-classic-dark", PageLayout.CLASSIC, true)
    @Test fun onlinePosterDark() = online("online-poster-dark", PageLayout.POSTER, true)
    @Test fun onlinePosterLight() = online("online-poster-light", PageLayout.POSTER, false)

    private companion object {
        val ART = listOf(
            0xFF5C1F1F.toInt() to 0xFFE2553C.toInt(), 0xFF3A0B0B.toInt() to 0xFFD3271F.toInt(), 0xFF1F3A5C.toInt() to 0xFF5CB8E2.toInt(),
            0xFF1F5C3A.toInt() to 0xFF9BE25C.toInt(), 0xFF4A3B12.toInt() to 0xFFE2C25C.toInt(), 0xFF2C1F5C.toInt() to 0xFFA57CF0.toInt(),
            0xFF0F3D3D.toInt() to 0xFF4FD1C5.toInt(), 0xFF3D0F2E.toInt() to 0xFFF07CB4.toInt(),
        )

        /** A drawn cover: a glow over a dark ground, and a disc, placed by [seed]. */
        fun art(dark: Int, light: Int, seed: Int): Bitmap {
            val b = Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(b)
            c.drawColor(dark)
            val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            p.shader = android.graphics.RadialGradient(200f + seed * 40f, 220f, 360f, light, dark and 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP)
            c.drawRect(0f, 0f, 600f, 600f, p)
            p.shader = null
            p.color = 0x55000000
            c.drawCircle(420f - seed * 20f, 430f, 150f, p)
            return b
        }
    }
}

@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class DownloadedListPhoneShots : DownloadedListScreenshotTest("phone")

@Config(sdk = [35], qualifiers = "w1280dp-h880dp-land-xxhdpi", application = android.app.Application::class)
class DownloadedListTabletShots : DownloadedListScreenshotTest("tablet-land")
