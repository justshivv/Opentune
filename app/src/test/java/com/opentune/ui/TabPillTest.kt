package com.opentune.ui

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.library.LibraryCache
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.HomeShelf
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.PageTransition
import com.opentune.data.settings.SoundSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.LocalTabPill
import com.opentune.ui.components.TAB_PILL_TAG
import com.opentune.ui.components.TabPillBar
import com.opentune.ui.components.TabPillRegistry
import com.opentune.ui.player.PlayerActions
import com.opentune.ui.player.PlayerLayout
import com.opentune.ui.player.PlayerUiState
import com.opentune.ui.theme.AppIcons
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The tab pages (Home, Radio, Podcasts, Library) in a shell like AppRoot's: a NavHost with the
 * pages' own motion, the rail and docked player on wide windows, and, [pill] on, the shell's
 * tab pill over them (off: each page draws its own pill, as before the shell held it).
 */
@Composable
private fun PillShell(nav: NavHostController, pill: Boolean, hasSong: Boolean, reduce: Boolean = false) {
    val config = LocalConfiguration.current
    val layout = appLayout(config.screenWidthDp, config.screenHeightDp, hasSong)
    val registry = remember { TabPillRegistry() }
    val actions = remember { SongActions(null, false, { _, _, _, _ -> }, {}, {}) }
    val entry by nav.currentBackStackEntryAsState()
    CompositionLocalProvider(LocalAppLayout provides layout) {
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            val start = if (layout.nav == NavChrome.RAIL) RAIL_GUTTER else 0.dp
            val end = when (layout.nowPlaying) {
                NowPlaying.PANE -> PANE_GUTTER
                NowPlaying.STRIP -> STRIP_GUTTER
                else -> 0.dp
            }
            val density = androidx.compose.ui.platform.LocalDensity.current
            val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
            val windowPx = constraints.maxWidth
            val bleed = if (layout.nav == NavChrome.DOCK) null else {
                val (s, e) = with(density) { PageBleed.around(windowPx, start.roundToPx(), end.roundToPx(), layout.contentMaxWidthDp?.dp?.roundToPx(), direction) }
                PageBleed({ s }, { e })
            }
            val padding = PaddingValues(bottom = 24.dp)
            CompositionLocalProvider(LocalPageBleed provides bleed, LocalTabPill provides registry.takeIf { pill }) {
                NavHost(
                    nav, startDestination = "home", modifier = Modifier.fillMaxSize(),
                    enterTransition = { PageMotion.enter(PageTransition.SLIDE, reduce) },
                    exitTransition = { PageMotion.exit(PageTransition.SLIDE, reduce) },
                    popEnterTransition = { PageMotion.popEnter(PageTransition.SLIDE, reduce) },
                    popExitTransition = { PageMotion.popExit(PageTransition.SLIDE, reduce) },
                ) {
                    fun page(route: String, content: @Composable () -> Unit) = composable(route) {
                        Box(Modifier.fillMaxSize().pageBleedPadding(), propagateMinConstraints = true) { content() }
                    }
                    page("home") { com.opentune.ui.home.HomeScreen(padding, actions, {}, {}, {}) }
                    page("mixes") { com.opentune.ui.radio.RadioMixesScreen(padding, {}, {}, {}, {}, {}) }
                    page("podcasts") { com.opentune.ui.podcasts.PodcastsScreen(padding, actions, onOpenShow = {}, onOpenSettings = {}) }
                    page("library") {
                        com.opentune.ui.library.LibraryScreen(padding, actions, com.opentune.ui.library.LibraryNav({}, {}, {}, {}, {}, {}, {}, {}, {}))
                    }
                    page("settings") { com.opentune.ui.settings.SettingsScreen(padding, onBack = {}, onOpenEqualizer = {}, onOpenReplay = {}) }
                }
            }
            if (pill) {
                TabPillBar(
                    registry, page = entry?.id, visible = entry?.destination?.route in TAB_ROOTS,
                    onOpenSettings = {}, reduceMotion = reduce, modifier = Modifier.pageBleedPadding(bleed),
                )
            }
            if (layout.nav == NavChrome.RAIL) {
                val tabs = listOf(
                    ChromeTab("Home", ImageVector.vectorResource(AppIcons.HomeOutline), ImageVector.vectorResource(AppIcons.Home)),
                    ChromeTab("Radio", ImageVector.vectorResource(AppIcons.RadioOutline), ImageVector.vectorResource(AppIcons.Radio)),
                    ChromeTab("Podcasts", ImageVector.vectorResource(AppIcons.Podcasts)),
                    ChromeTab("Library", ImageVector.vectorResource(AppIcons.LibraryMusicOutline), ImageVector.vectorResource(AppIcons.LibraryMusic)),
                )
                NavRail(tabs, 0, {}, searchSelected = false, onSearch = {}, modifier = Modifier.align(Alignment.CenterStart))
            }
            if (layout.nowPlaying == NowPlaying.PANE) {
                PlayerPaneFrame(Modifier.align(Alignment.CenterEnd)) {
                    PlayerLayout(playerState(), position = { 64_000 }, buffered = { 90_000 }, actions = PlayerActions({}, {}, {}, {}, {}, {}, {}, {}, {}), docked = true)
                }
            }
        }
    }
}

private val TAB_ROOTS = setOf("home", "mixes", "podcasts", "library")

private val nowPlaying = Song("np1", "Lantern Ferry", "Ode Lark", null, "4:12", albumName = "Harbour Rooms")

private fun playerState() = PlayerUiState(
    song = nowPlaying, isPlaying = true, isSounding = true, isBuffering = false, hasNext = true, shuffle = false, repeatMode = Player.REPEAT_MODE_OFF,
    durationMs = 252_000, lyrics = LyricsState.NotFound, queue = listOf(nowPlaying), currentIndex = 0, upNext = emptyList(),
    sound = SoundSettings(), theme = ThemeSettings(), ui = InterfaceSettings(reduceAnimation = true), source = "Harbour Rooms",
)

private fun seedHome() {
    val quick = HomeShelf("Quick picks", (0 until 16).map { ShelfItem(listOf("Kite Weather", "Copper Rooms", "Low Orbit", "Paper Moths")[it % 4], "Ode Lark", null, "q$it", null) })
    val albums = HomeShelf("New releases", (0 until 10).map { ShelfItem(listOf("Harbour Rooms", "Velvet Static", "Northern Kites")[it % 3], "Album • Tavi Rune", null, null, "MPREb_$it") })
    // Enough below for Home to scroll well past its greeting.
    val more = listOf("Mixed for you", "Artists you follow", "Throwbacks", "Late-night lights").map { title ->
        HomeShelf(title, (0 until 8).map { ShelfItem(listOf("Copper Sky", "Kites", "Northern Rooms")[it % 3], "Ode Lark, Tavi Rune", null, null, "VL${title.hashCode()}$it") })
    }
    ScreenCache.put(com.opentune.ui.home.homeCacheKey(), listOf(quick, albums) + more)
}

private fun initStores() {
    val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    AppSettings.init(context)
    LibraryStore.init(context)
    LibraryCache.init(context)
}

/** Switching tabs leaves the pill where it is; only the page's own buttons change. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class TabPillTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Before fun setUp() {
        initStores()
        AppSettings.updateUi { it.copy(reduceAnimation = false, reduceBlur = true) }
        seedHome()
    }

    private val inPill = hasAnyAncestor(hasTestTag(TAB_PILL_TAG))
    private fun bounds(m: SemanticsMatcher): Rect = compose.onNode(m).fetchSemanticsNode().boundsInRoot
    private fun pill() = bounds(hasTestTag(TAB_PILL_TAG))
    private fun account() = bounds(hasContentDescription("Settings") and inPill)
    private fun inPillCount(label: String) = compose.onAllNodes(hasContentDescription(label) and inPill).fetchSemanticsNodes().size

    @Test fun switchingTabsLeavesThePillInPlace() {
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            OpenTuneTheme(ThemeSettings().copy(mode = ThemeMode.DARK, dynamicColor = false)) {
                Surface { PillShell(nav, pill = true, hasSong = false) }
            }
        }
        compose.waitForIdle()
        val home = pill()
        val homeAccount = account()
        assertEquals(1, inPillCount("Name a song playing nearby"))
        assertEquals(0, inPillCount("Listening history"))
        // Only one account button: the page keeps the pill's room, it doesn't draw a second.
        assertEquals(1, compose.onAllNodes(hasContentDescription("Settings")).fetchSemanticsNodes().size)

        // Home to Library, frame by frame through the pages' slide: the pill never moves.
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { nav.navigate("library") { popUpTo("home"); launchSingleTop = true } }
        repeat(30) {
            compose.mainClock.advanceTimeByFrame()
            assertEquals("pill moved at frame $it", home, pill())
            assertEquals("account moved at frame $it", homeAccount, account())
        }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals(home, pill())
        assertEquals(0, inPillCount("Name a song playing nearby"))
        assertEquals(1, inPillCount("Listening history"))

        // To Radio, which has no buttons of its own: the pill narrows toward the account, which stays.
        compose.runOnUiThread { nav.navigate("mixes") { popUpTo("home"); launchSingleTop = true } }
        compose.waitForIdle()
        val radio = pill()
        assertEquals(0, inPillCount("Listening history"))
        assertEquals(home.right, radio.right, 0.5f)
        assertEquals(home.top, radio.top, 0.5f)
        assertEquals(home.height, radio.height, 0.5f)
        assertTrue("narrower without the page's button", radio.width < home.width - 40f)
        assertEquals(homeAccount, account())

        // Podcasts, then back Home: the recogniser returns, and the pill is where it was.
        compose.runOnUiThread { nav.navigate("podcasts") { popUpTo("home"); launchSingleTop = true } }
        compose.waitForIdle()
        assertEquals(radio, pill())
        compose.runOnUiThread { nav.popBackStack("home", inclusive = false) }
        compose.waitForIdle()
        assertEquals(home, pill())
        assertEquals(1, inPillCount("Name a song playing nearby"))

        // A page of its own (Settings here) has its own top bar: the pill goes, and comes back on return.
        compose.runOnUiThread { nav.navigate("settings") }
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasTestTag(TAB_PILL_TAG)).fetchSemanticsNodes().size)
        compose.runOnUiThread { nav.popBackStack() }
        compose.waitForIdle()
        assertEquals(home, pill())
    }

    /** With motion reduced the buttons change at once, no crossfade or easing. */
    @Test fun reducedMotionSnaps() {
        AppSettings.updateUi { it.copy(reduceAnimation = true) }
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            OpenTuneTheme(ThemeSettings().copy(mode = ThemeMode.DARK, dynamicColor = false)) {
                Surface { PillShell(nav, pill = true, hasSong = false, reduce = true) }
            }
        }
        compose.waitForIdle()
        val home = pill()
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { nav.navigate("mixes") { popUpTo("home"); launchSingleTop = true } }
        // The new page registers its (empty) set in its first frame; the pill follows in the next.
        repeat(3) { compose.mainClock.advanceTimeByFrame() }
        assertEquals(0, inPillCount("Name a song playing nearby"))
        assertEquals(home.right, pill().right, 0.5f)
        assertTrue(pill().width < home.width - 40f)
        compose.mainClock.autoAdvance = true
    }
}

/**
 * Each tab page, before (the page's own pill) and after (the shell's), and a frame in the middle
 * of Home to Library, to build/screenshots/fixed-pill/<size>/<before|after>.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class TabPillScreenshotTest(private val size: String, private val hasSong: Boolean = false) {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Before fun setUp() {
        initStores()
        AppSettings.updateUi { it.copy(reduceAnimation = false, reduceBlur = true) }
        seedHome()
    }

    private fun shoot(name: String, pill: Boolean, start: String = "home", then: (NavHostController) -> Unit = {}) {
        lateinit var nav: NavHostController
        compose.setContent {
            nav = rememberNavController()
            OpenTuneTheme(ThemeSettings().copy(mode = ThemeMode.DARK, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground) {
                    PillShell(nav, pill, hasSong)
                }
            }
        }
        compose.mainClock.advanceTimeBy(2_000)
        compose.waitForIdle()
        if (start != "home") {
            compose.runOnUiThread { nav.navigate(start) { popUpTo("home"); launchSingleTop = true } }
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
        }
        then(nav)
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val dir = File("build/screenshots/fixed-pill/$size/${if (pill) "after" else "before"}").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** Partway through Home to Library: the pages slide, the shell's pill holds still. */
    private fun midway(nav: NavHostController) {
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { nav.navigate("library") { popUpTo("home"); launchSingleTop = true } }
        compose.mainClock.advanceTimeBy(96)
    }

    private fun scrolled(@Suppress("UNUSED_PARAMETER") nav: NavHostController) {
        // A drag up the page: Home's greeting goes under the pill, which stays.
        compose.onRoot().performTouchInput { swipeUp(startY = bottom * 0.8f, endY = bottom * 0.2f, durationMillis = 300) }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
    }

    @Test fun homeBefore() = shoot("home", pill = false)
    @Test fun homeAfter() = shoot("home", pill = true)
    @Test fun radioBefore() = shoot("radio", pill = false, start = "mixes")
    @Test fun radioAfter() = shoot("radio", pill = true, start = "mixes")
    @Test fun podcastsBefore() = shoot("podcasts", pill = false, start = "podcasts")
    @Test fun podcastsAfter() = shoot("podcasts", pill = true, start = "podcasts")
    @Test fun libraryBefore() = shoot("library", pill = false, start = "library")
    @Test fun libraryAfter() = shoot("library", pill = true, start = "library")
    @Test fun midwayBefore() = shoot("home-to-library-midway", pill = false, then = ::midway)
    @Test fun midwayAfter() = shoot("home-to-library-midway", pill = true, then = ::midway)
    @Test fun homeScrolledAfter() = shoot("home-scrolled", pill = true, then = ::scrolled)
}

@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class PhoneTabPillShots : TabPillScreenshotTest("phone-411")

@Config(sdk = [35], qualifiers = "w891dp-h411dp-land-xxhdpi", application = android.app.Application::class)
class PhoneLandscapeTabPillShots : TabPillScreenshotTest("phone-land")

@Config(sdk = [35], qualifiers = "w1280dp-h880dp-land-xxhdpi", application = android.app.Application::class)
class TabletLandscapeTabPillShots : TabPillScreenshotTest("tablet-land", hasSong = true)
