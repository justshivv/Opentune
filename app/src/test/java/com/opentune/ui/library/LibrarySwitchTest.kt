package com.opentune.ui.library

import android.graphics.Bitmap
import androidx.compose.foundation.LocalOverscrollFactory
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.SecretSealer
import com.opentune.data.account.AccountStore
import com.opentune.data.library.LibraryCache
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.LocalTabPill
import com.opentune.ui.components.RubberBandOverscrollFactory
import com.opentune.ui.components.TabPillBar
import com.opentune.ui.components.TabPillRegistry
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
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
 * Library's faces on a phone, signed in (so the page pulls to refresh), with the app's rubber
 * band and the shell's tab pill, six playlists with covers, and the covers' colours read by a
 * stand-in that waits for [seedGate]. Nothing reaches the network: requests go to a closed port.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class LibraryFacesStage {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    protected val registry = TabPillRegistry()
    protected val seedGate = CompletableDeferred<Unit>()
    protected var background = Color.Unspecified
    protected val faces = listOf("Library", "Playlists", "Artists", "Smart playlists", "Spotify")
    private val proxyKeys = listOf("https.proxyHost", "https.proxyPort", "http.proxyHost", "http.proxyPort")
    private val savedProxy = proxyKeys.associateWith { System.getProperty(it) }
    private val savedReader = com.opentune.ui.theme.seedReader

    /**
     * Held for the test, so the page can't start checking YouTube Music. The check reports from its
     * own thread, and here (not on a phone) that thread then told the page of the change while the
     * page was reading: now and then Compose itself threw.
     */
    private val syncLock = com.opentune.data.library.YtmSync::class.java.getDeclaredField("running")
        .apply { isAccessible = true }.get(com.opentune.data.library.YtmSync) as Mutex

    /** The warm brown the stand-in reads from every cover. */
    protected val coverSeed = Color(0xFF9A5B34)

    @Before fun stage() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        System.setProperty("https.proxyHost", "127.0.0.1"); System.setProperty("https.proxyPort", "9")
        System.setProperty("http.proxyHost", "127.0.0.1"); System.setProperty("http.proxyPort", "9")
        runBlocking { withTimeout(30_000) { syncLock.lock(this@LibraryFacesStage) } }
        AppSettings.init(context)
        LibraryStore.init(context)
        LibraryCache.init(context)
        AppSettings.updateUi { it.copy(reduceAnimation = false, reduceBlur = true) }
        AccountStore.init(context, object : SecretSealer {
            override fun seal(plain: String) = plain
            override fun open(sealed: String) = sealed
            override fun forget() {}
        })
        if (!AccountStore.signedIn.value) AccountStore.signIn("SAPISID=stage/1; SID=stage")
        com.opentune.ui.theme.seedReader = { _, _ -> seedGate.await(); coverSeed.toArgb() }
        // Covers of their own each run, so no colour is already known from another test.
        val run = System.nanoTime()
        val dir = File(context.cacheDir, "covers").apply { mkdirs() }
        listOf("Kite Weather", "Copper Rooms", "Low Orbit", "Paper Moths", "Harbour Lights", "Velvet Static").forEachIndexed { i, name ->
            val file = File(dir, "cover-$run-$i.png")
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(listOf(0xFF9A5B34, 0xFF3C6E8F, 0xFF6B8F3C, 0xFF8F3C6B, 0xFF8F7A3C, 0xFF3C8F7A)[i].toInt())
            file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            LibraryStore.createPlaylist(name, Song("s$run$i", "Tune $i", "Ode Lark", "file://${file.absolutePath}"))
        }
    }

    @After fun unstage() {
        com.opentune.ui.theme.seedReader = savedReader
        savedProxy.forEach { (k, v) -> if (v == null) System.clearProperty(k) else System.setProperty(k, v) }
        while (AccountStore.signedIn.value) AccountStore.signOut()
        LibraryWashMemory.forget()
        if (syncLock.holdsLock(this)) syncLock.unlock(this)
    }

    protected fun showLibrary() {
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
                background = MaterialTheme.colorScheme.background
                Surface(color = MaterialTheme.colorScheme.background) {
                    CompositionLocalProvider(LocalOverscrollFactory provides RubberBandOverscrollFactory, LocalTabPill provides registry) {
                        Box(Modifier.fillMaxSize()) {
                            LibraryScreen(PaddingValues(bottom = 24.dp), SongActions(null, false, { _, _, _, _ -> }, {}, {}), LibraryNav({}, {}, {}, {}, {}, {}, {}, {}, {}))
                            TabPillBar(registry, page = registry.specs.keys.firstOrNull(), visible = true, onOpenSettings = {}, reduceMotion = AppSettings.ui.collectAsState().value.reduceAnimation)
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
    }

    protected fun root() = compose.onAllNodes(androidx.compose.ui.test.isRoot()).onFirst()

    protected val width get() = root().fetchSemanticsNode().size.width.toFloat()
    protected val height get() = root().fetchSemanticsNode().size.height.toFloat()

    /** Where the faces are: 1.0 is the Playlists face exactly, 0.25 a quarter of the way there from Library. */
    protected fun position(): Float {
        val node = compose.onNode(hasTestTag(LIBRARY_FACES_TAG)).fetchSemanticsNode()
        return node.config[SemanticsProperties.HorizontalScrollAxisRange].value() / node.size.width
    }

    protected fun selectedFace(): String =
        compose.onAllNodes(isSelectable() and isSelected()).fetchSemanticsNodes().single().config[SemanticsProperties.Text].joinToString()

    protected fun pill(label: String): Offset =
        compose.onAllNodes(hasText(label) and isSelectable()).fetchSemanticsNodes().first().boundsInRoot.center

    /** The buttons the tab pill holds now, by the set's key. */
    protected fun pillKey(): Any? = registry.specs.values.firstOrNull()?.key


    protected fun frames(n: Int, each: () -> Unit = {}) = repeat(n) { compose.mainClock.advanceTimeBy(16); each() }

    protected fun drag(from: Offset, by: Offset, steps: Int, release: Boolean = true, each: () -> Unit = {}) {
        root().performTouchInput { down(from) }
        var at = from
        repeat(steps) {
            at += by / steps.toFloat()
            frames(1, each)
            root().performTouchInput { moveTo(at) }
        }
        frames(1, each)
        if (release) root().performTouchInput { up() }
    }

    protected fun tap(at: Offset, each: () -> Unit = {}) {
        root().performTouchInput { down(at) }
        frames(2, each)
        root().performTouchInput { up() }
    }

    /** The horizontal lists on the Library face below its top: its shelves. */
    protected fun shelves(): List<SemanticsNode> =
        compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange)).fetchSemanticsNodes()
            .filter { !it.config.contains(SemanticsProperties.TestTag) && it.boundsInRoot.width > 0f && it.boundsInRoot.top > 300f }

    /** A spot on the Library face with nothing that scrolls sideways under it. */
    protected fun plainY(): Float = compose.onAllNodes(hasText("Show all")).fetchSemanticsNodes().first().boundsInRoot.center.y

    protected fun assertOnAFace(what: String) {
        val p = position()
        val face = p.roundToInt()
        assertEquals("$what: the faces stopped between two ($p)", face.toFloat(), p, 0.001f)
        assertEquals("$what: the switch doesn't match the face", faces[face], selectedFace())
    }

    protected fun snapshot(): Bitmap {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        return bitmap
    }

    protected fun save(bitmap: Bitmap, name: String) {
        val file = File("build/screenshots/library-switch/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** The page's plain background colour at [x], [y], give or take a shade. */
    protected fun Bitmap.isBackgroundAt(x: Int, y: Int): Boolean {
        val c = getPixel(x, y)
        val b = background.toArgb()
        val diff = abs(android.graphics.Color.red(c) - android.graphics.Color.red(b)) +
            abs(android.graphics.Color.green(c) - android.graphics.Color.green(b)) +
            abs(android.graphics.Color.blue(c) - android.graphics.Color.blue(b))
        return diff <= 12
    }

    protected fun dp(v: Float) = v * compose.density.density
}

@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class LibrarySwitchTest : LibraryFacesStage() {

    /**
     * The phone's stuck page: a shelf flung sideways hands the faces a settle when it stops
     * coasting, and that lands while another finger is pulling the faces along a row that
     * can't scroll (Smart playlists' row). The settle walks its own distance while the pull
     * adds to it, so it ends off a face; and the pull's own settle is dropped because a settle
     * was still running. Nothing settled the faces after that.
     */
    @Test fun aShelfFlingEndingUnderAnotherPullStillLandsOnAFace() {
        seedGate.complete(Unit)
        showLibrary()
        val rows = shelves()
        val shelfY = rows.first { it.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() > 0f }.boundsInRoot.center.y
        val stillY = rows.first { it.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() == 0f }.boundsInRoot.center.y
        fun shelf() = shelves().first { shelfY in it.boundsInRoot.top..it.boundsInRoot.bottom }.config[SemanticsProperties.HorizontalScrollAxisRange]
        compose.mainClock.autoAdvance = false
        // How far the shelf really goes (a lazy row only knows once it has been there).
        var end = -1f
        while (shelf().value() != end) { end = shelf().value(); drag(Offset(width * 0.9f, shelfY), Offset(-width * 0.5f, 0f), steps = 30); frames(60) }
        for (gap in 0..3) {
            // The shelf gently back to its start, then to a few hundred pixels short of its end.
            repeat(5) { drag(Offset(width * 0.1f, shelfY), Offset(width * 0.6f, 0f), steps = 40); frames(60) }
            var left = end - 560f
            while (left > 0f) { val step = minOf(left, width * 0.6f); drag(Offset(width * 0.9f, shelfY), Offset(-(step + 30f), 0f), steps = 40); frames(60); left -= step }
            assertOnAFace("shelf placed")
            // Flicked toward its end: it coasts the last bit after the finger has gone.
            drag(Offset(width * 0.9f, shelfY), Offset(-485f, 0f), steps = 3)
            frames(gap)
            // Meanwhile a pull along the smart playlists' row, which has nothing to scroll.
            drag(Offset(width * 0.4f, stillY), Offset(-width * 0.22f, 0f), steps = 7)
            frames(240)
            assertOnAFace("shelf flicked, then a pull $gap frames later")
            if (position() != 0f) { tap(pill("Library")); frames(120) }
        }
    }

    /** A tap on the switch while a finger is still dragging the faces. */
    @Test fun aSwitchTapMidSwipeLandsOnAFace() {
        seedGate.complete(Unit)
        showLibrary()
        compose.mainClock.autoAdvance = false
        val playlists = pill("Playlists")
        drag(Offset(width * 0.8f, plainY()), Offset(-width * 0.3f, 0f), steps = 6, release = false)
        root().performTouchInput { down(1, playlists) }
        frames(2)
        root().performTouchInput { up(1) }
        frames(2)
        root().performTouchInput { up(0) }
        frames(200)
        assertOnAFace("switch tapped mid-swipe")
    }

    /** A swipe that catches the switch's ride part way, and a tap that catches a swipe's settle. */
    @Test fun ridesCaughtPartWayLandOnAFace() {
        seedGate.complete(Unit)
        showLibrary()
        compose.mainClock.autoAdvance = false
        tap(pill("Playlists"))
        frames(8)
        drag(Offset(width * 0.5f, height * 0.6f), Offset(width * 0.12f, 0f), steps = 3)
        frames(200)
        assertOnAFace("swipe during the switch's ride")
        drag(Offset(width * 0.8f, height * 0.6f), Offset(-width * 0.3f, 0f), steps = 5)
        frames(3)
        tap(Offset(width * 0.5f, height * 0.6f))
        frames(200)
        assertOnAFace("tap during a swipe's settle")
    }

    /** A touch on the switch while it scrolls to the face's pill stops it; it still ends with that pill in sight. */
    @Test fun aTouchOnTheMovingSwitchLeavesTheSelectedPillInSight() {
        seedGate.complete(Unit)
        showLibrary()
        compose.mainClock.autoAdvance = false
        for (gap in 0..14) {
            // From the last face back to the first, the switch's row following from its end.
            repeat(4) { drag(Offset(width * 0.8f, height * 0.6f), Offset(-width * 0.6f, 0f), steps = 5); frames(60) }
            repeat(3) { drag(Offset(width * 0.2f, height * 0.6f), Offset(width * 0.6f, 0f), steps = 5); frames(if (it < 2) 60 else gap) }
            root().performTouchInput { down(Offset(dp(60f), dp(32f))) }
            frames(3)
            root().performTouchInput { up() }
            frames(200)
            assertOnAFace("the switch touched $gap frames after a swipe")
            repeat(2) { drag(Offset(width * 0.2f, height * 0.6f), Offset(width * 0.6f, 0f), steps = 5); frames(60) }
        }
    }

    /** Swipes, drags, taps and switch taps at awkward moments: the faces always come to rest on one. */
    @Test fun anyRunOfGesturesEndsOnAFace() {
        seedGate.complete(Unit)
        showLibrary()
        val w = width
        val h = height
        compose.mainClock.autoAdvance = false
        val rnd = java.util.Random(7)
        val log = mutableListOf<String>()
        repeat(400) { i ->
            val y = h * (0.25f + rnd.nextFloat() * 0.65f)
            val x = w * (0.2f + rnd.nextFloat() * 0.6f)
            when (rnd.nextInt(6)) {
                0, 1 -> { val dx = (rnd.nextFloat() - 0.5f) * w * 0.9f; drag(Offset(x, y), Offset(dx, 0f), steps = 2 + rnd.nextInt(10)); log += "swipe $x,$y by $dx" }
                2 -> { val dy = (rnd.nextFloat() - 0.5f) * h * 0.6f; drag(Offset(x, y), Offset(0f, dy), steps = 2 + rnd.nextInt(8)); log += "scroll $x,$y by $dy" }
                3 -> {
                    root().performTouchInput { down(Offset(x, y)) }
                    frames(1 + rnd.nextInt(3))
                    root().performTouchInput { up() }
                    log += "tap $x,$y"
                }
                4 -> {
                    val pills = compose.onAllNodes(isSelectable()).fetchSemanticsNodes().map { it.boundsInRoot }.filter { it.width > 0 && it.left >= 0 && it.right <= w }
                    if (pills.isNotEmpty()) {
                        val p = pills[rnd.nextInt(pills.size)].center
                        root().performTouchInput { down(p) }
                        frames(1)
                        root().performTouchInput { up() }
                        log += "switch $p"
                    }
                }
                else -> { val dx = (rnd.nextFloat() - 0.5f) * w * 0.9f; val dy = (rnd.nextFloat() - 0.5f) * w * 0.5f; drag(Offset(x, y), Offset(dx, dy), steps = 2 + rnd.nextInt(10)); log += "slant $x,$y by $dx,$dy" }
            }
            frames(rnd.nextInt(12))
            if (rnd.nextInt(5) == 0) {
                frames(150)
                assertOnAFace("after gesture $i: ${log.takeLast(4)}")
            }
        }
    }

    /**
     * The pill's button (history on Library and Artists, sort on the playlist faces) changes
     * once per switch, however the finger rocks across the middle on the way.
     */
    @Test fun thePillChangesOnceForASwitch() {
        seedGate.complete(Unit)
        showLibrary()
        compose.mainClock.autoAdvance = false
        val keys = mutableListOf<Any?>(pillKey())
        val sample = { keys += pillKey() }
        val y = plainY()
        root().performTouchInput { down(Offset(width * 0.9f, y)) }
        var x = width * 0.9f
        // Across the middle and back, four times, then let go past it.
        for (to in listOf(0.38f, 0.62f, 0.4f, 0.66f, 0.42f, 0.7f, 0.45f, 0.75f)) {
            val target = width * 0.9f - width * to
            repeat(6) { x += (target - x) / (6 - it); frames(1, sample); root().performTouchInput { moveTo(Offset(x, y)) } }
        }
        frames(1, sample)
        root().performTouchInput { up() }
        frames(150, sample)
        assertOnAFace("after the rocking swipe")
        assertEquals("on Playlists", 1f, position(), 0.001f)
        val changes = keys.zipWithNext().count { (a, b) -> a != b }
        assertEquals("the pill's buttons changed $changes times: $keys", 1, changes)

        // A tap from Playlists to Artists: sort to history, once.
        keys.clear(); keys += pillKey()
        tap(pill("Artists"), sample)
        frames(150, sample)
        assertEquals(2f, position(), 0.001f)
        assertEquals("tap to Artists", 1, keys.zipWithNext().count { (a, b) -> a != b })

        // A flick back toward Playlists that falls short: nothing changes.
        keys.clear(); keys += pillKey()
        drag(Offset(width * 0.3f, height * 0.5f), Offset(width * 0.3f, 0f), steps = 30, each = sample)
        frames(150, sample)
        assertEquals(2f, position(), 0.001f)
        assertEquals("a short pull back", 0, keys.zipWithNext().count { (a, b) -> a != b })
    }

    /** Points over the Playlists face's backdrop (above the header and in the gap under it) that show in this frame. */
    private fun washSpots(pos: Float): List<Pair<Int, Int>> {
        val w = width
        val left = ((1f - pos) * w).coerceAtLeast(0f)
        if (w - left < dp(24f)) return emptyList()
        val xs = listOf(left + dp(8f), (left + w) / 2f, w - dp(8f)).map { it.toInt().coerceIn(0, w.toInt() - 1) }
        return xs.flatMap { x -> listOf(x to dp(3f).toInt(), x to dp(64f).toInt()) }
    }

    private fun assertWashed(bitmap: Bitmap, pos: Float, what: String) {
        for ((x, y) in washSpots(pos)) {
            assertTrue("$what: plain background at $x,$y where the Playlists face's wash belongs (faces at $pos)", !bitmap.isBackgroundAt(x, y))
        }
    }

    /**
     * The covers' colours are read while Library opens (here they take a while), so switching
     * to Playlists slides its wash in with the face: no frame shows the plain background
     * where the wash belongs, and nothing pops in after.
     */
    @Test fun theWashIsThereAsThePlaylistsFaceSlidesIn() {
        showLibrary()
        compose.mainClock.autoAdvance = false
        frames(20)
        seedGate.complete(Unit)
        frames(40)
        val target = pill("Playlists")
        root().performTouchInput { down(target) }
        frames(2)
        root().performTouchInput { up() }
        repeat(70) { i ->
            frames(1)
            val pos = position()
            val shot = snapshot()
            assertWashed(shot, pos, "frame $i of the switch")
        }
    }

    /** A cover still being read when the face arrives: the face never shows bare black meanwhile. */
    @Test fun aSlowCoverNeverLeavesTheFaceBlack() {
        showLibrary()
        compose.mainClock.autoAdvance = false
        val target = pill("Playlists")
        root().performTouchInput { down(target) }
        frames(2)
        root().performTouchInput { up() }
        repeat(90) { i ->
            frames(1)
            if (i == 40) seedGate.complete(Unit)
            assertWashed(snapshot(), position(), "frame $i, cover ${if (i > 40) "read" else "still reading"}")
        }
    }

    /** With motion reduced, a tap on the switch jumps: the face, its wash and the pill's button arrive together, once. */
    @Test fun reducedMotionJumpsStraightThere() {
        AppSettings.updateUi { it.copy(reduceAnimation = true) }
        try {
            seedGate.complete(Unit)
            showLibrary()
            compose.mainClock.autoAdvance = false
            frames(10)
            val keys = mutableListOf<Any?>(pillKey())
            tap(pill("Playlists")) { keys += pillKey() }
            frames(3) { keys += pillKey() }
            assertEquals(1f, position(), 0.001f)
            assertWashed(snapshot(), 1f, "just after the jump")
            frames(60) { keys += pillKey() }
            assertOnAFace("after the jump")
            assertEquals("pill changes: $keys", 1, keys.zipWithNext().count { (a, b) -> a != b })
        } finally {
            AppSettings.updateUi { it.copy(reduceAnimation = false) }
        }
    }

    /** Pulled to refresh on the Playlists face, the wash stays behind the page: no plain band opens above it. */
    @Test fun pullingTheWashedFaceKeepsItsWashAbove() {
        seedGate.complete(Unit)
        showLibrary()
        compose.mainClock.autoAdvance = false
        tap(pill("Playlists"))
        frames(120)
        assertEquals(1f, position(), 0.001f)
        root().performTouchInput { down(Offset(width * 0.5f, height * 0.45f)) }
        var y = height * 0.45f
        repeat(14) { y += dp(40f); frames(1); root().performTouchInput { moveTo(Offset(width * 0.5f, y)) } }
        frames(8)
        val pulled = snapshot()
        save(pulled, "test-mid-pull")
        // The band the page has come down by, at the left (clear of the mark in the middle and the pill at the right).
        for (spotY in listOf(dp(4f), dp(30f), dp(60f))) {
            assertTrue("plain background at y=$spotY above the pulled page", !pulled.isBackgroundAt(dp(30f).toInt(), spotY.toInt()))
        }
        root().performTouchInput { up() }
    }
}
