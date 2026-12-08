package com.opentune.ui.player

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.library.LibraryStore
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.PlayerStyle
import com.opentune.data.settings.SoundSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.LyricsState
import com.opentune.ui.components.PlayerMorph
import com.opentune.ui.components.PlayerSheet
import com.opentune.ui.theme.OpenTuneTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.cos
import kotlin.math.sin

/**
 * A swipe down on the open player docks it, wherever on the player it starts and as a phone
 * delivers it: moves batched once a frame at 120 Hz with the panel's 240 Hz samples as their
 * history, short quick flicks, and flicks a little off straight down, as a thumb makes them.
 * Sideways swipes on the cover still skip, sideways drags on the seek bar still scrub, and
 * taps still tap.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = Application::class)
class PlayerSwipeDownTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val song = Song("swipe-down", "Harbour Signal", "Wren Calloway", null, "3:52")
    private val lyrics = LyricsState.Found(
        Lyrics.Synced(
            (0 until 30).map { i -> LyricLine(1_000L + i * 4_000L, 4_500L + i * 4_000L, "Harbour line $i under the lamps", emptyList(), false) },
            "test",
        ),
    )
    private var open by mutableStateOf(false)
    private var closes = 0
    private var nexts = 0
    private var previouses = 0
    private var toggles = 0
    private val seeks = mutableListOf<Long>()
    private lateinit var touch: RealTouch
    private var density = 3f

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        AppSettings.init(context)
        LibraryStore.init(context)
        PlayerMorph.playerCover = null
        PlayerMorph.lastPlayerCover = null
        PlayerMorph.flying = false
        PlayerMorph.sheetDrag = 0f
        PlayerMorph.miniBar = Rect(36f, 2300f, 1197f, 2492f)
    }

    @After fun tearDown() {
        PlayerMorph.miniBar = null
        PlayerMorph.sheetDrag = 0f
        PlayerMorph.sheetMorph = false
    }

    private fun state(ui: InterfaceSettings, video: Boolean, videoMode: Boolean, canvas: String?) = PlayerUiState(
        song = song, isPlaying = true, isSounding = true, isBuffering = false, hasNext = true,
        shuffle = false, repeatMode = Player.REPEAT_MODE_OFF, durationMs = 232_000,
        lyrics = lyrics, queue = List(20) { song.copy(videoId = "q$it", title = "Queued harbour $it") }, currentIndex = 0, upNext = emptyList(),
        sound = SoundSettings(), theme = ThemeSettings(), source = null, ui = ui,
        videoAvailable = video || videoMode, videoMode = videoMode, canvasVideo = canvas,
    )

    private var settleMs = 2_500L
    /** Where the song is: line 22 being sung, the lyrics followed well down from their top. */
    private var playAt = 92_000L

    private fun show(ui: InterfaceSettings = InterfaceSettings(), video: Boolean = false, videoMode: Boolean = false, canvas: String? = null, morph: Boolean = true) {
        PlayerMorph.sheetMorph = morph
        compose.mainClock.autoAdvance = false
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                val actions = PlayerActions(
                    togglePlay = { toggles++ }, next = { nexts++ }, previous = { previouses++ }, toggleShuffle = {}, cycleRepeat = {},
                    seekTo = { seeks += it }, playIndex = {}, removeIndex = {}, collapse = { closes++; open = false },
                )
                val player: @androidx.compose.runtime.Composable () -> Unit = {
                    PlayerLayout(
                        state(ui, video, videoMode, canvas), { playAt }, { 0L }, actions,
                        videoSurface = { androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.matchParentSize()) },
                    )
                }
                // Motion reduced, the player has no card: it is just there, or not.
                if (morph) PlayerSheet(open = open, onSettled = {}) { player() }
                else if (open) androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) { player() }
            }
        }
        compose.mainClock.advanceTimeBy(500)
        touch = RealTouch(RealTouch.composeView(compose.activity.window.decorView), compose.mainClock)
        density = compose.activity.resources.displayMetrics.density
        reopen()
    }

    private fun reopen() {
        if (open) return
        compose.mainClock.advanceTimeBy(1_500)
        open = true
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(settleMs)
    }

    private val screen get() = compose.activity.window.decorView.let { Offset(it.width.toFloat(), it.height.toFloat()) }

    private fun SemanticsNodeInteraction.centre(): Offset = fetchSemanticsNode().boundsInRoot.center

    /** The middle of the [text] in sight (the lists' header keeps its copy parked off to the side). */
    private fun onScreen(text: String): Offset = compose.onAllNodesWithText(text).fetchSemanticsNodes()
        .map { it.boundsInRoot }.first { it.left >= 0f && it.right <= screen.x && it.top >= 0f && it.bottom <= screen.y }.center

    /** [dp] down at [degrees] off straight down (to the right for positive), over [ms]. */
    private fun down(dp: Float, degrees: Float = 0f): Offset {
        val r = Math.toRadians(degrees.toDouble())
        return Offset((sin(r) * dp * density).toFloat(), (cos(r) * dp * density).toFloat())
    }

    private class Flick(
        val label: String, val at: () -> Offset, val dp: Float, val degrees: Float, val ms: Long,
        val firstMoveAfterMs: Long = 0L,
        /** Easing off toward the end, still moving as it lifts: a swipe more than a flick. */
        val easingOff: Boolean = false,
    )

    /** Each flick from a freshly opened player, [opened] done after it opens; the ones that left it open. */
    private fun missed(flicks: List<Flick>, opened: () -> Unit = {}): List<String> {
        val misses = mutableListOf<String>()
        for (f in flicks) {
            reopen()
            opened()
            val before = closes
            val start = f.at()
            touch.swipe(
                start, start + down(f.dp, f.degrees), f.ms, firstMoveAfterMs = f.firstMoveAfterMs,
                easing = if (f.easingOff) { k -> 0.4f * (1f - (1f - k) * (1f - k)) + 0.6f * k } else { k -> k },
            )
            compose.mainClock.advanceTimeBy(1_200)
            if (closes == before) misses += "${f.label}: ${f.dp.toInt()} dp at ${f.degrees.toInt()}° in ${f.ms} ms" +
                (if (f.firstMoveAfterMs > 0) ", first move after ${f.firstMoveAfterMs} ms" else "") +
                (if (f.easingOff) ", easing off" else "")
        }
        return misses
    }

    /** Short and quick, the way a swipe down to put the player away usually is. */
    private fun shortFlicks(label: String, at: () -> Offset) = listOf(
        Flick(label, at, 60f, 0f, 110),
        Flick(label, at, 80f, 0f, 100),
        Flick(label, at, 100f, 0f, 120),
        Flick(label, at, 70f, 8f, 90),
        Flick(label, at, 25f, 0f, 62),
    )

    /** Short swipes that ease off before lifting, still moving: about 350 dp a second as they let go. */
    private fun easingSwipes(label: String, at: () -> Offset) = listOf(
        Flick(label, at, 70f, 0f, 120, easingOff = true),
        Flick(label, at, 90f, 10f, 150, easingOff = true),
        Flick(label, at, 110f, -6f, 180, easingOff = true),
    )

    /**
     * A thumb's flick: off straight down, by up to 35°, as it arrives on a phone: a frame's
     * worth of samples at a time, the first move often two frames' worth (the first frame
     * after a touch is a long one).
     */
    private fun thumbFlicks(label: String, at: () -> Offset) = listOf(15f, -20f, 25f, -30f, 35f).flatMap { deg ->
        listOf(
            Flick(label, at, 160f, deg, 120),
            Flick(label, at, 140f, -deg, 100, firstMoveAfterMs = 17),
            Flick(label, at, 120f, deg, 90, firstMoveAfterMs = 25),
        )
    }

    private val cover: () -> Offset = { Offset(screen.x * 0.5f, screen.y * 0.3f) }
    private val coverSide: () -> Offset = { Offset(screen.x * 0.2f, screen.y * 0.36f) }
    private val seekBar: () -> Offset = { compose.onNodeWithContentDescription(SEEK).centre() }
    private val play: () -> Offset = { compose.onNodeWithContentDescription("Pause").centre() }
    private val title: () -> Offset = { onScreen(song.title) }
    private val queueButton: () -> Offset = { compose.onNodeWithContentDescription("Queue").centre() }

    @Test fun aShortQuickFlickDownClosesTheOpenPlayer() {
        show()
        val misses = missed(shortFlicks("cover", cover) + shortFlicks("title", title) + shortFlicks("background", coverSide))
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
    }

    @Test fun aShortSwipeThatEasesOffBeforeLiftingClosesIt() {
        show()
        val misses = missed(easingSwipes("cover", cover) + easingSwipes("title", title))
        assertEquals("swipes that left the player open: $misses", emptyList<String>(), misses)
    }

    @Test fun withMotionReducedShortFlicksAndSwipesCloseIt() {
        show(morph = false)
        val misses = missed(shortFlicks("cover", cover) + easingSwipes("cover", cover) + thumbFlicks("cover", cover).take(6))
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
    }

    /** A slow pull let go short of the line, still moving gently, settles back as it did; so does one held still. */
    @Test fun aSlowPullLetGoShortOfTheLineStillSettlesBack() {
        show()
        val at = cover()
        // 90 dp at 200 dp a second, moving to the end.
        touch.swipe(at, at + down(90f), 450)
        compose.mainClock.advanceTimeBy(1_200)
        // 120 dp quickly, then held still before letting go.
        touch.swipe(at, at + down(120f), 150, holdMs = 80)
        compose.mainClock.advanceTimeBy(1_200)
        assertEquals(0, closes)
    }

    @Test fun eachSwipeDownIsLoggedWithWhereItStartedAndWhatCameOfIt() {
        show()
        val before = com.opentune.data.AppLog.snapshot().size
        val at = seekBar()
        touch.swipe(at, at + down(140f, 30f), 100, firstMoveAfterMs = 17)
        compose.mainClock.advanceTimeBy(1_200)
        reopen()
        val from = cover()
        touch.swipe(from, from + down(40f), 400, holdMs = 120)
        compose.mainClock.advanceTimeBy(1_200)
        // Sideways on the seek bar and then on down: the bar's scrub, logged as taken by it.
        val bar = seekBar()
        touch.path(listOf(bar, bar + Offset(-40f * density, 2f * density), bar + Offset(-50f * density, 150f * density)), 500)
        compose.mainClock.advanceTimeBy(800)
        val lines = com.opentune.data.AppLog.snapshot().drop(before).filter { "PlayerSwipe" in it }
        assertEquals(lines.joinToString("\n"), 3, lines.size)
        val line = Regex("""swipe down from (.+) on (\w+), taken (first|after the parts): (\d+) dp in (\d+) ms, card (-?\d+) px/s, finger (-?\d+) px/s \((-?\d+) dp/s\) -> (closed|stayed)(?: \((\w+)\))?""")
        val closed = line.find(lines[0])
        org.junit.Assert.assertNotNull(lines[0], closed)
        assertEquals("seek bar", closed!!.groupValues[1])
        assertEquals("cover", closed.groupValues[2])
        assertEquals("first", closed.groupValues[3])
        assertEquals("closed", closed.groupValues[9])
        val stayed = line.find(lines[1])
        org.junit.Assert.assertNotNull(lines[1], stayed)
        assertEquals("cover", stayed!!.groupValues[1])
        assertEquals("stayed", stayed.groupValues[9])
        assertEquals("0", stayed.groupValues[7])
        org.junit.Assert.assertTrue(lines[2], lines[2].contains("swipe down from seek bar on cover taken by the seek bar"))
        // Nothing of the song in it.
        lines.forEach { org.junit.Assert.assertFalse(it, song.title in it || song.artist in it) }
    }

    @Test fun aThumbFlickOffStraightDownOnTheCoverClosesIt() {
        show()
        val misses = missed(thumbFlicks("cover", cover) + thumbFlicks("cover edge", coverSide))
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
    }

    @Test fun aFlickDownFromTheControlsClosesIt() {
        show()
        val misses = missed(
            (thumbFlicks("seek bar", seekBar) + shortFlicks("seek bar", seekBar)) +
                thumbFlicks("play button", play) + shortFlicks("play button", play) +
                thumbFlicks("title", title) +
                thumbFlicks("queue button", queueButton) + shortFlicks("queue button", queueButton)
        )
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
        assertEquals("a swipe down taken as a tap", 0, toggles)
        assertEquals("a swipe down taken as a scrub", emptyList<Long>(), seeks)
    }

    @Test fun aFlickDownFromTheSongAndVideoToggleClosesIt() {
        show(video = true)
        val toggle: () -> Offset = { onScreen("Video") }
        val misses = missed(thumbFlicks("toggle", toggle) + shortFlicks("toggle", toggle))
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
    }

    @Test fun aFlickDownOnTheEdgeToEdgeCoverClosesIt() {
        show(InterfaceSettings(playerStyle = PlayerStyle.CLASSIC, fullScreenCover = true))
        val misses = missed(thumbFlicks("full cover", cover) + shortFlicks("full cover", cover))
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
    }

    @Test fun aFlickDownOverAPlayingCanvasWithTheControlsAwayClosesIt() {
        val url = "https://canvas.invalid/harbour.mp4"
        val loop = SharedLoops.acquire(ApplicationProvider.getApplicationContext(), url, null, maxPx = 1920, maxBitrate = 8_000_000)
        loop.drawn.value = true
        try {
            settleMs = 7_000
            show(InterfaceSettings(playerStyle = PlayerStyle.CLASSIC, fullScreenCover = true, canvasFocus = true), canvas = url)
            compose.onNodeWithContentDescription("Queue").assertDoesNotExist()
            val misses = missed(thumbFlicks("canvas", cover) + shortFlicks("canvas", cover) + thumbFlicks("title over canvas", title) + shortFlicks("title over canvas", title))
            assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
        } finally {
            loop.drawn.value = false
            SharedLoops.release(loop)
        }
    }

    @Test fun aFlickDownOnTheMusicVideoClosesIt() {
        show(videoMode = true)
        val box: () -> Offset = { compose.onNodeWithTag("video-cover-box").centre() }
        val misses = missed(thumbFlicks("video", box) + shortFlicks("video", box))
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
    }

    @Test fun sidewaysSwipesOnTheCoverStillSkipAndTapsStillTap() {
        show()
        reopen()
        val at = cover()
        touch.swipe(at, at + Offset(-150f * density, 18f * density), 180)
        compose.mainClock.advanceTimeBy(800)
        assertEquals(1, nexts)
        touch.swipe(at, at + Offset(150f * density, -24f * density), 180)
        compose.mainClock.advanceTimeBy(800)
        assertEquals(1, previouses)
        assertEquals(0, closes)
        touch.tap(play())
        compose.mainClock.advanceTimeBy(500)
        assertEquals(1, toggles)
        assertEquals(0, closes)
    }

    @Test fun aSidewaysDragOnTheSeekBarStillScrubsAndFineScrubbingStillWorks() {
        show()
        val at = seekBar()
        touch.swipe(at, at + Offset(-120f * density, 6f * density), 300)
        compose.mainClock.advanceTimeBy(500)
        assertEquals(1, seeks.size)
        // Sideways first, then down off the bar for fine scrubbing: still a scrub, not a close.
        val from = seekBar()
        touch.path(listOf(from, from + Offset(-40f * density, 4f * density), from + Offset(-60f * density, 90f * density), from + Offset(-90f * density, 100f * density)), 600)
        compose.mainClock.advanceTimeBy(500)
        assertEquals(2, seeks.size)
        assertEquals(0, closes)
    }

    private fun line(i: Int) = "Harbour line $i under the lamps"

    /** Where lyric line [i] is in sight, or null (scrolled away, or parked with the lists off to the side). */
    private fun lineBounds(i: Int): Rect? = compose.onAllNodesWithText(line(i)).fetchSemanticsNodes().map { it.boundsInRoot }
        .firstOrNull { it.left >= 0f && it.right <= screen.x && it.top >= 0f && it.bottom <= screen.y }

    /** The lyrics up, from the Lyrics button, unless they already are (more than the cover's one line in sight). */
    private fun toLyrics() {
        if (lyrics.lyrics.let { it as Lyrics.Synced }.lines.indices.count { lineBounds(it) != null } > 1) return
        compose.onNodeWithContentDescription("Lyrics").performClick()
        compose.mainClock.advanceTimeBy(1_500)
    }

    private fun swipeLines(before: Int) = com.opentune.data.AppLog.snapshot().drop(before).filter { "PlayerSwipe" in it }

    private val lyricLine: () -> Offset = { requireNotNull(lineBounds(24)) { "line 24 not in sight" }.center }
    private val lyricsMiddle: () -> Offset = { Offset(screen.x * 0.5f, screen.y * 0.5f) }

    @Test fun aSwipeDownOnTheLyricsWhileTheyFollowTheSongClosesIt() {
        show()
        val misses = missed(
            shortFlicks("lyric line", lyricLine) + thumbFlicks("lyric line", lyricLine) +
                shortFlicks("lyrics", lyricsMiddle) + easingSwipes("lyrics", lyricsMiddle),
            opened = ::toLyrics,
        )
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
        assertEquals("a swipe down taken as a tap on a line", emptyList<Long>(), seeks)
    }

    @Test fun inTheLyricsFirstLayoutASwipeDownOnTheLyricsClosesIt() {
        show(InterfaceSettings(playerStyle = PlayerStyle.LYRICS_FIRST))
        val misses = missed(shortFlicks("lyric line", lyricLine) + thumbFlicks("lyric line", lyricLine).take(6) + shortFlicks("lyrics", lyricsMiddle))
        assertEquals("flicks that left the player open: $misses", emptyList<String>(), misses)
        assertEquals(emptyList<Long>(), seeks)
    }

    /** The log names what was under the finger: the lyrics, not the cover kept built under them. */
    @Test fun aSwipeDownOnTheLyricsIsLoggedAsFromTheLyrics() {
        show(InterfaceSettings(playerStyle = PlayerStyle.CLASSIC, fullScreenCover = true))
        toLyrics()
        val before = com.opentune.data.AppLog.snapshot().size
        val at = lyricLine()
        touch.swipe(at, at + down(140f, 20f), 110)
        compose.mainClock.advanceTimeBy(1_200)
        val lines = swipeLines(before)
        assertEquals(lines.joinToString("\n"), 1, lines.size)
        org.junit.Assert.assertTrue(lines[0], lines[0].contains("swipe down from lyrics on lyrics, taken first"))
        org.junit.Assert.assertTrue(lines[0], lines[0].contains("-> closed"))
        assertEquals(1, closes)
    }

    @Test fun aDragUpScrollsTheLyricsAndAfterItADragDownScrollsThemBackFirst() {
        show(InterfaceSettings(lyricsFocus = false))
        toLyrics()
        val top = requireNotNull(lineBounds(25)).top
        // Up through the lyrics: they scroll, and the controls go out of the way.
        val from = requireNotNull(lineBounds(25)).center
        touch.swipe(from, from - down(150f), 300, holdMs = 100)
        compose.mainClock.advanceTimeBy(800)
        val browsed = requireNotNull(lineBounds(25)) { "line 25 scrolled out of sight" }.top
        org.junit.Assert.assertTrue("scrolled up by ${(top - browsed) / density} dp", top - browsed > 80f * density)
        compose.onNodeWithContentDescription(SEEK).assertDoesNotExist()
        assertEquals(0, closes)
        // Looking through them, a drag down takes them back (and brings the controls up) rather than closing.
        val before = com.opentune.data.AppLog.snapshot().size
        val back = requireNotNull(lineBounds(25)).center
        touch.swipe(back, back + down(80f), 300, holdMs = 100)
        compose.mainClock.advanceTimeBy(800)
        assertEquals(0, closes)
        val returned = requireNotNull(lineBounds(25)).top
        // Less than the drag: the controls coming back make the lyrics shorter, and their sung line's place with them.
        org.junit.Assert.assertTrue("scrolled back by ${(returned - browsed) / density} dp", returned - browsed > 20f * density)
        compose.onNodeWithContentDescription(SEEK).assertExists()
        val lines = swipeLines(before)
        org.junit.Assert.assertTrue(lines.joinToString("\n"), lines.any { "swipe down from lyrics on lyrics taken by the lyrics" in it })
        // Once they follow the song again, a swipe down closes the player.
        compose.mainClock.advanceTimeBy(3_500)
        val at = lyricLine()
        touch.swipe(at, at + down(80f), 100)
        compose.mainClock.advanceTimeBy(1_200)
        assertEquals(1, closes)
    }

    @Test fun draggedBackToTheirTopTheLyricsHandTheRestOfTheDragToThePlayer() {
        playAt = 0L
        show(InterfaceSettings(lyricsFocus = false))
        toLyrics()
        val from = requireNotNull(lineBounds(2)).center
        touch.swipe(from, from - down(120f), 300, holdMs = 100)
        compose.mainClock.advanceTimeBy(500)
        assertEquals(0, closes)
        // Back down past where they started: they go back to their top, and the rest of the drag closes the player.
        val at = Offset(screen.x * 0.5f, screen.y * 0.3f)
        touch.swipe(at, at + down(420f), 600)
        compose.mainClock.advanceTimeBy(1_200)
        assertEquals(1, closes)
    }

    @Test fun aTapOnALyricLineStillSeeksAndALongPressStillPicksIt() {
        show()
        toLyrics()
        touch.tap(requireNotNull(lineBounds(24)).center)
        compose.mainClock.advanceTimeBy(600)
        assertEquals(listOf(1_000L + 24 * 4_000L), seeks)
        touch.longPress(requireNotNull(lineBounds(25)).center)
        compose.mainClock.advanceTimeBy(600)
        org.junit.Assert.assertTrue(compose.onAllNodesWithText("1 line selected").fetchSemanticsNodes().isNotEmpty())
        assertEquals(1, seeks.size)
        assertEquals(0, closes)
    }

    @Test fun theControlsASwipeUpPutAwayComeBackWithATap() {
        show(InterfaceSettings(lyricsFocus = false))
        toLyrics()
        compose.onNodeWithContentDescription(SEEK).assertExists()
        val from = requireNotNull(lineBounds(25)).center
        touch.swipe(from, from - down(120f), 300, holdMs = 100)
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithContentDescription(SEEK).assertDoesNotExist()
        // Following the song again, where a swipe down would close the player: a tap brings them back.
        compose.mainClock.advanceTimeBy(3_500)
        touch.tap(requireNotNull(lineBounds(25)).center)
        compose.mainClock.advanceTimeBy(800)
        compose.onNodeWithContentDescription(SEEK).assertExists()
        assertEquals(0, closes)
    }

    private companion object {
        const val SEEK ="Playback position. Drag away from the bar for fine scrubbing."
    }
}
