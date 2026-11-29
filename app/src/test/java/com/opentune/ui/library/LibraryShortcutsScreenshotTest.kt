package com.opentune.ui.library

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.download.DownloadEntry
import com.opentune.data.download.DownloadState
import com.opentune.data.download.Downloads
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.LocalAppLayout
import com.opentune.ui.NavChrome
import com.opentune.ui.RAIL_GUTTER
import com.opentune.ui.appLayout
import com.opentune.ui.browse.SongActions
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import kotlinx.coroutines.Dispatchers
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The shortcuts at the top of Library (Liked Music, Downloads, On this phone and the rest), at
 * phone, landscape and tablet sizes, dark and light, with Radio's tile shown and hidden, drawn
 * to build/screenshots/library-shortcuts/<size>. Invented songs and drawn covers only.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class LibraryShortcutsScreenshotTest(private val size: String) {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val nav = LibraryNav({}, {}, {}, {}, {}, {}, {}, {}, {})
    private val actions = SongActions(null, false, { _, _, _, _ -> }, {}, {})

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        AppSettings.init(context)
        LibraryStore.init(context)
        AppSettings.updateUi { it.copy(reduceAnimation = true, reduceBlur = true) }
        val engine = FakeImageLoaderEngine.Builder().apply {
            ART.forEachIndexed { i, colors ->
                intercept({ it is String && "/art$i." in it }, android.graphics.drawable.BitmapDrawable(context.resources, art(colors.first, colors.second, i)).asImage())
            }
        }.default(android.graphics.drawable.BitmapDrawable(context.resources, art(0xFF3B1F5C.toInt(), 0xFFE0508A.toInt(), 0)).asImage()).build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components { add(engine) }.coroutineContext(Dispatchers.Unconfined).build())
        // Liked songs, newest last liked first, each with a drawn cover.
        listOf("Saltwater Letters", "Low Tide Choir", "Northbound", "Lamplighter", "Moth & Moon").forEachIndexed { i, t ->
            LibraryStore.setLiked(Song("lk$i", t, "Mira Solen", cover(i + 2), "3:2$i"), true)
        }
        // One finished download, for the singular.
        downloads(listOf(DownloadEntry(SongRef.of(Song("dl0", "Harbour Lights", "Mira Solen", cover(6), "4:01")), state = DownloadState.DONE, path = "/d/dl0.m4a")))
    }

    @After fun tearDown() {
        downloads(emptyList())
        AppSettings.updateUi { it.copy(radioTab = true) }
    }

    /** Puts [list] in Downloads as if they had finished (test fixture only). */
    private fun downloads(list: List<DownloadEntry>) {
        val field = Downloads::class.java.getDeclaredField("_entries").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val flow = (field.get(null) ?: field.get(Downloads)) as kotlinx.coroutines.flow.MutableStateFlow<Map<String, DownloadEntry>>
        flow.value = list.associateBy { it.song.videoId }
    }

    private fun cover(i: Int) = "https://lh3.googleusercontent.com/art$i.jpg=w120-h120-l90-rj"

    private fun shoot(name: String, dark: Boolean = true) {
        compose.setContent {
            OpenTuneTheme(ThemeSettings().copy(mode = if (dark) ThemeMode.DARK else ThemeMode.LIGHT, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
                    // The page's share of the window, as AppRoot gives it: past the rail, no wider than the page's most.
                    val config = LocalConfiguration.current
                    val layout = appLayout(config.screenWidthDp, config.screenHeightDp, hasSong = false)
                    CompositionLocalProvider(LocalAppLayout provides layout) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                            Box(
                                Modifier.align(Alignment.TopCenter).padding(start = if (layout.nav == NavChrome.RAIL) RAIL_GUTTER else 0.dp)
                                    .then(layout.contentMaxWidthDp?.let { Modifier.widthIn(max = it.dp) } ?: Modifier).fillMaxSize(),
                            ) { LibraryScreen(PaddingValues(bottom = 24.dp), actions, nav) }
                        }
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val dir = File(System.getProperty("opentune.shots") ?: "build/screenshots/library-shortcuts", size).apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test fun dark() = shoot("dark")

    @Test fun light() = shoot("light", dark = false)

    /**
     * With the Radio tab off, Radio's tile joins the others; every shortcut's name and line
     * shows whole at this size, and one download reads "1 song".
     */
    @Test fun withRadioNothingCutShort() {
        AppSettings.updateUi { it.copy(radioTab = false) }
        shoot("with-radio")
        val texts = compose.onAllNodes(hasAnyAncestor(hasTestTag(LIBRARY_SHORTCUTS_TAG)), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
        assertTrue("shortcut texts: $texts", texts.containsAll(listOf("Liked Music", "Downloads", "1 song", "5 songs", "Listen together", "Radio")))
        val cut = texts.filter { '…' in it }
        assertTrue("cut short: $cut", cut.isEmpty())
    }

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
class LibraryShortcutsPhoneShots : LibraryShortcutsScreenshotTest("phone-411")

@Config(sdk = [35], qualifiers = "w360dp-h780dp-xxhdpi", application = android.app.Application::class)
class LibraryShortcutsSmallPhoneShots : LibraryShortcutsScreenshotTest("phone-360")

@Config(sdk = [35], qualifiers = "w891dp-h411dp-land-xxhdpi", application = android.app.Application::class)
class LibraryShortcutsLandscapeShots : LibraryShortcutsScreenshotTest("phone-land")

@Config(sdk = [35], qualifiers = "w1280dp-h880dp-land-xxhdpi", application = android.app.Application::class)
class LibraryShortcutsTabletShots : LibraryShortcutsScreenshotTest("tablet-land")
