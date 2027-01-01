package com.opentune.ui.player

import android.app.Application
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.InterfaceSettings
import com.opentune.data.settings.PlayerStyle
import com.opentune.data.settings.SoundSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.LyricsState
import com.opentune.ui.components.PlayerMorph
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The music video's box: how big it is in each layout, when the picture is cut to fit and
 * when it shows whole, and the change between the song and its video as a clean crossfade
 * from the cover, exactly where and as the layout draws it, to the box at the picture's own
 * shape, and back: no frame that jumps or goes black on the way.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = Application::class)
class VideoBoxMorphTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @org.junit.After fun glassBack() = AppSettings.updateUi { it.copy(reduceBlur = false) }

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        AppSettings.init(context)
        // The pictures here are drawn in software, which can't run the Song | Video switch's glass shaders.
        AppSettings.updateUi { it.copy(reduceBlur = true) }
        LibraryStore.init(context)
        PlayerMorph.playerCover = null
        PlayerMorph.lastPlayerCover = null
        PlayerMorph.flying = false
        VideoMorphProbe.last = null
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components {
            add(FakeImageLoaderEngine.Builder().default(BitmapDrawable(context.resources, cover()).asImage()).build())
        }.coroutineContext(Dispatchers.Unconfined).build())
    }

    // The box's size and the crop-or-whole choice.

    @Test fun edgeToEdgeTheBoxTakesThePicturesOwnShape() {
        // The S25 Ultra's region, in dp: 383 wide (14dp short of each side), 325 tall.
        // The box is as wide as the region and as tall as the picture's shape asks.
        assertEquals(VideoBoxSpec(383f, 383f * 9f / 16f, crop = false), videoBoxSpec(383f, 325f, 16f / 9f, fill = true))
        assertEquals(VideoBoxSpec(383f, 383f * 3f / 4f, crop = false), videoBoxSpec(383f, 325f, 4f / 3f, fill = true))
        // Not known yet: as 16:9.
        assertEquals(VideoBoxSpec(383f, 383f * 9f / 16f, crop = false), videoBoxSpec(383f, 325f, 0f, fill = true))
        // Even in a square region a 16:9 picture shows whole, at its own shape.
        assertFalse(videoBoxSpec(330f, 330f, 16f / 9f, fill = true).crop)
    }

    @Test fun aTallPictureShowsWholeAtTheRegionsHeightInsteadOfLosingMostOfIt() {
        val tall = videoBoxSpec(383f, 325f, 9f / 16f, fill = true)
        assertFalse(tall.crop)
        assertEquals(325f, tall.height, 0.01f)
        assertEquals(325f * 9f / 16f, tall.width, 0.01f)
        // A very wide one too: cut to the region it would lose more than 45% of its width.
        val scope = videoBoxSpec(383f, 325f, 2.39f, fill = true)
        assertFalse(scope.crop)
        assertEquals(383f, scope.width, 0.01f)
        assertEquals(383f / 2.39f, scope.height, 0.01f)
    }

    @Test fun inASquareLayoutTheBoxIsAsWideAsTheCoverAndAsTallAsThePictureNeeds() {
        assertEquals(VideoBoxSpec(363f, 363f * 9f / 16f, crop = false), videoBoxSpec(363f, 420f, 16f / 9f, fill = false))
        assertEquals(VideoBoxSpec(363f, 363f * 3f / 4f, crop = false), videoBoxSpec(363f, 420f, 4f / 3f, fill = false))
        // Tall: up to the square's height; a 9:16 shows whole, a 4:5 fills the square cut a little.
        assertEquals(VideoBoxSpec(363f * 9f / 16f, 363f, crop = false), videoBoxSpec(363f, 420f, 9f / 16f, fill = false))
        assertEquals(VideoBoxSpec(363f, 363f, crop = true), videoBoxSpec(363f, 420f, 4f / 5f, fill = false))
        // The square is the smaller side of the region.
        assertEquals(300f, videoBoxSpec(400f, 300f, 16f / 9f, fill = false).width, 0.01f)
    }

    @Test fun theCornersAreACardsNotAPills() {
        assertEquals(12.dp, videoBoxCorner(edgeToEdge = true, coverCorner = 0.dp))
        assertEquals(12.dp, videoBoxCorner(edgeToEdge = false, coverCorner = 28.dp))
        // A cover set square keeps its video square.
        assertEquals(0.dp, videoBoxCorner(edgeToEdge = false, coverCorner = 0.dp))
        assertEquals(8.dp, videoBoxCorner(edgeToEdge = false, coverCorner = 8.dp))
    }

    // The morph, as geometry.

    @Test fun theMorphStartsOnTheCoverEndsOnTheBoxAndNeverJumps() {
        val at = EdgeCoverAt(Offset(84f, 180f), playerWidth = 1233f, coverHeight = 1400f, solid = 0.55f)
        val box = Rect(-30f, 0f, 1095f, 975f)
        // The cover's own shape in the box, as the pane asks for it once the cover has loaded.
        val filled = Rect(60f, 0f, 1005f, 975f)
        for (cover in listOf(edgeCoverPlace(at), squareCoverPlace(1065f, 975f, 84f))) for (end in listOf(null, filled)) {
            val first = morphFrame(cover, box, 36f, 0f, end)
            assertEquals(cover.clip, first.clip)
            assertEquals(cover.image, first.image)
            assertEquals(cover.corner, first.corner, 0.001f)
            val last = morphFrame(cover, box, 36f, 1f, end)
            assertEquals(box, last.clip)
            assertEquals(36f, last.corner, 0.001f)
            if (end != null) {
                // The image lands in the box at the cover's own shape, so nothing swaps at the end.
                assertEquals(end, last.image)
            } else {
                // Its shape not known yet: the image fills the box, centred, as a square.
                assertEquals(box.center.x, last.image.center.x, 0.01f)
                assertEquals(maxOf(box.width, box.height), last.image.width, 0.01f)
            }
            // The corner leads the way: it is the box's own for the morph's last stretch,
            // so the box never shows with its rounding still catching up.
            assertEquals(36f, morphFrame(cover, box, 36f, 0.6f, end).corner, 0.001f)
            // Sampled finely, every edge and the corner move by a sliver at a time, one way
            // only: one shape on its way, no step.
            val edges = edgeGap(first, last)
            val corner = last.corner - first.corner
            var prev = first
            for (i in 1..200) {
                val f = morphFrame(cover, box, 36f, i / 200f, end)
                assertTrue("an edge stepped at $i", edgeGap(prev, f) <= edges / 200f * 1.01f + 0.01f)
                val dc = f.corner - prev.corner
                assertTrue("the corner stepped $dc at $i", abs(dc) <= abs(corner) / 120f * 1.01f + 0.01f)
                assertTrue("the corner turned back at $i", dc * corner >= 0f)
                prev = f
            }
        }
    }

    @Test fun theEdgeToEdgeCoverMatchesTheBackdropsArt() {
        // A 1233px-wide player whose cover is 1400px tall: a 1400px square, centred, cut by the sides.
        val at = EdgeCoverAt(Offset(84f, 180f), playerWidth = 1233f, coverHeight = 1400f, solid = 0.55f)
        val place = edgeCoverPlace(at)
        assertEquals(Rect(-83.5f - 84f, -180f, 1316.5f - 84f, 1220f), place.image)
        assertEquals(Rect(-84f, -180f, 1233f - 84f, 1400f * 0.55f - 180f), place.clip)
        assertEquals(1f, edgeCoverAlpha(0f), 0f)
        assertEquals(0f, edgeCoverAlpha(0.7f), 0f)
    }

    // The morph, in the player.

    @Test fun edgeToEdgeTheSwitchIsACleanCrossfadeFromTheFullCoverAndBack() = switchBothWays("edge", fullCover = true)

    @Test fun inTheSquareLayoutTheSwitchIsACleanCrossfadeFromTheCoverAndBack() = switchBothWays("square", fullCover = false)

    @Test fun aTallVideoInTheEdgeToEdgeLayoutShowsWhole() {
        val bitmap = frame(720, 1280)
        rig(fullCover = true, bitmap = bitmap, videoMode = true, ready = true)
        settle()
        val box = compose.onNodeWithTag("video-cover-box").getBoundsInRoot()
        assertEquals(9f / 16f, (box.right - box.left) / (box.bottom - box.top), 0.02f)
        shoot(capture(), "edge-9x16-video")
    }

    private class Rig(val mode: androidx.compose.runtime.MutableState<Boolean>, val ready: androidx.compose.runtime.MutableState<Boolean>)

    private fun rig(fullCover: Boolean, bitmap: Bitmap = frame(), videoMode: Boolean = false, ready: Boolean = false): Rig {
        compose.mainClock.autoAdvance = false
        val mode = mutableStateOf(videoMode)
        val drawn = mutableStateOf(ready)
        compose.setContent {
            OpenTuneTheme(ThemeSettings()) {
                PlayerLayout(
                    state(mode.value, fullCover), position = { 92_000 }, buffered = { 140_000 },
                    actions = PlayerActions({}, {}, {}, {}, {}, {}, {}, {}, {}),
                    videoSurface = {},
                    videoPage = VideoPage(picture(bitmap), aspect = bitmap.width.toFloat() / bitmap.height),
                    videoReady = { drawn.value },
                )
            }
        }
        return Rig(mode, drawn)
    }

    private fun settle() {
        compose.mainClock.advanceTimeBy(1_500)
        compose.waitForIdle()
    }

    private fun switchBothWays(name: String, fullCover: Boolean) {
        val p = rig(fullCover)
        settle()
        val song = capture()
        shoot(song, "$name-0-song")

        // Song to video. The frame the switch lands in draws the box exactly over the cover.
        p.mode.value = true
        compose.mainClock.advanceTimeByFrame()
        val switched = capture()
        shoot(switched, "$name-1-switch-frame")
        val region = coverRegion()
        val start = difference(song, switched, region)
        assertTrue("the switch's first frame changed the cover by $start", start < 0.02f)
        val cover = VideoMorphProbe.last ?: error("the box drew no frame")

        // Then frame by frame, the video slow to load (no frame drawn yet): the box's place
        // moves as one shape, and on screen the cover crossfades to the box, the cover still in it.
        val frames = mutableListOf(cover)
        val shots = mutableListOf(Look.of(switched, region))
        var prevShot = switched
        val steps = mutableListOf<Float>()
        var elapsed = 0L
        while (elapsed < VIDEO_BOX_MS + 120L) {
            compose.mainClock.advanceTimeByFrame()
            elapsed += 16
            frames += VideoMorphProbe.last!!
            val shot = capture()
            shots += Look.of(shot, region)
            steps += difference(prevShot, shot, region)
            prevShot = shot
            if (elapsed in setOf(64L, 128L, 208L, 320L)) shoot(shot, "$name-2-to-video-${elapsed}ms")
        }
        assertContinuous(frames)
        val box = frames.last()
        // Settled on the box, the cover still in it: nothing of the picture before its first frame.
        val waiting = capture()
        shoot(waiting, "$name-3-box-waiting-for-first-frame")
        assertCleanCrossfade("to the video", shots, steps, difference(song, waiting, region))
        compose.mainClock.advanceTimeBy(500)
        assertTrue("the picture showed before its first frame", difference(waiting, capture(), region) < 0.01f)

        // The first frame is drawn: the picture fades in over the cover.
        p.ready.value = true
        compose.mainClock.advanceTimeBy(VIDEO_PICTURE_IN_MS / 2L)
        shoot(capture(), "$name-4-picture-fading-in")
        compose.mainClock.advanceTimeBy(VIDEO_PICTURE_IN_MS + 200L)
        val video = capture()
        shoot(video, "$name-5-video")
        assertTrue("the picture never came in", difference(waiting, video, region) > 0.03f)
        assertEquals(box.clip, VideoMorphProbe.last!!.clip)

        // And back: the picture fades to the cover and the box crossfades back to the layout's cover.
        p.mode.value = false
        p.ready.value = false
        val back = mutableListOf(VideoMorphProbe.last!!)
        val backShots = mutableListOf(Look.of(video, region))
        val backSteps = mutableListOf<Float>()
        prevShot = video
        elapsed = 0L
        while (elapsed < VIDEO_BOX_MS + 120L) {
            compose.mainClock.advanceTimeByFrame()
            elapsed += 16
            back += VideoMorphProbe.last!!
            val shot = capture()
            backShots += Look.of(shot, region)
            backSteps += difference(prevShot, shot, region)
            prevShot = shot
            if (elapsed in setOf(64L, 128L, 208L, 320L)) shoot(shot, "$name-6-to-song-${elapsed}ms")
        }
        assertContinuous(back)
        // The box's place ends where the cover is drawn, so it is there for the next switch.
        assertEquals(cover.clip.left, back.last().clip.left, 1f)
        assertEquals(cover.clip.top, back.last().clip.top, 1f)
        assertEquals(cover.clip.right, back.last().clip.right, 1f)
        assertEquals(cover.clip.bottom, back.last().clip.bottom, 1f)
        settle()
        val after = capture()
        shoot(after, "$name-7-song-again")
        assertCleanCrossfade("back to the song", backShots, backSteps, difference(video, after, region))
        // The video's pane stays built under the cover, warm for the next switch, but none of
        // the video shows: no picture, no buttons, and the screen is the song's as it was.
        compose.onNodeWithTag("video-picture").assertDoesNotExist()
        compose.onNodeWithTag("video-pip-button").assertDoesNotExist()
        val end = difference(song, after, region)
        assertTrue("back on the song, the cover differs by $end", end < 0.02f)
    }

    /** The cover region's brightness and how much of it is near black, in one shot. */
    private data class Look(val light: Float, val dark: Float) {
        companion object {
            fun of(b: Bitmap, r: android.graphics.Rect): Look {
                var sum = 0.0
                var dark = 0L
                var n = 0L
                for (y in r.top until r.bottom step 3) for (x in r.left until r.right step 3) {
                    val p = b.getPixel(x, y)
                    val l = (0.2126f * (p shr 16 and 0xFF) + 0.7152f * (p shr 8 and 0xFF) + 0.0722f * (p and 0xFF)) / 255f
                    sum += l
                    if (l < 0.06f) dark++
                    n++
                }
                return Look((sum / n).toFloat(), dark.toFloat() / n)
            }
        }
    }

    /**
     * A switch shown frame by frame ([looks], and the change from each frame to the next in
     * [steps]) is a clean crossfade between where it began and where it settled: no frame
     * goes black or dark on its way, and no frame jumps a large part of the whole change at once.
     */
    private fun assertCleanCrossfade(what: String, looks: List<Look>, steps: List<Float>, whole: Float) {
        val from = looks.first()
        val to = looks.last()
        val floor = minOf(from.light, to.light)
        val darkest = maxOf(from.dark, to.dark)
        looks.forEachIndexed { i, l ->
            assertTrue("$what: frame $i went dark, ${l.light} against $floor", l.light >= floor - CROSSFADE_DIP)
            assertTrue("$what: frame $i went black, ${l.dark} of it against $darkest", l.dark <= darkest + CROSSFADE_BLACK)
        }
        steps.forEachIndexed { i, s ->
            assertTrue("$what: frame ${i + 1} jumped $s of $whole", s <= whole * CROSSFADE_STEP + 0.004f)
        }
    }

    /** No edge of the box moves more than a fifth of its whole way in one frame, nor turns back. */
    private fun assertContinuous(frames: List<MorphFrame>) {
        val total = gap(frames.first(), frames.last())
        assertTrue("the box never moved", total > 10f)
        for (i in 1 until frames.size) {
            val step = gap(frames[i - 1], frames[i])
            assertTrue("frame $i jumped $step of $total", step <= total * 0.2f)
        }
        // Monotonic: each edge goes one way only.
        fun edge(f: MorphFrame, k: Int) = when (k) { 0 -> f.clip.left; 1 -> f.clip.top; 2 -> f.clip.right; else -> f.clip.bottom }
        for (k in 0..3) {
            val sign = Math.signum(edge(frames.last(), k) - edge(frames.first(), k))
            for (i in 1 until frames.size) {
                val d = edge(frames[i], k) - edge(frames[i - 1], k)
                assertTrue("edge $k turned back at frame $i by $d", d * sign >= -0.5f)
            }
        }
    }

    /** How far the box's cut and the image in it moved between two frames, its corner left out. */
    private fun edgeGap(a: MorphFrame, b: MorphFrame): Float = maxOf(
        maxOf(abs(a.clip.left - b.clip.left), abs(a.clip.top - b.clip.top), abs(a.clip.right - b.clip.right), abs(a.clip.bottom - b.clip.bottom)),
        maxOf(abs(a.image.left - b.image.left), abs(a.image.top - b.image.top), abs(a.image.right - b.image.right), abs(a.image.bottom - b.image.bottom)),
    )

    private fun gap(a: MorphFrame, b: MorphFrame): Float = maxOf(
        abs(a.clip.left - b.clip.left), abs(a.clip.top - b.clip.top), abs(a.clip.right - b.clip.right), abs(a.clip.bottom - b.clip.bottom),
        abs(a.image.left - b.image.left), abs(a.image.top - b.image.top), abs(a.image.right - b.image.right), abs(a.corner - b.corner),
    )

    /** The screen's cover region, between the status line and the Song | Video switch, in px. */
    private fun coverRegion(): android.graphics.Rect {
        val d = compose.density.density
        return android.graphics.Rect(0, (120 * d).toInt(), (411 * d).toInt(), (420 * d).toInt())
    }

    /** The mean difference of two shots inside [r], 0 (the same) to 1. */
    private fun difference(a: Bitmap, b: Bitmap, r: android.graphics.Rect): Float {
        var sum = 0L
        var n = 0L
        for (y in r.top until r.bottom step 3) for (x in r.left until r.right step 3) {
            val p = a.getPixel(x, y)
            val q = b.getPixel(x, y)
            sum += abs((p shr 16 and 0xFF) - (q shr 16 and 0xFF)) + abs((p shr 8 and 0xFF) - (q shr 8 and 0xFF)) + abs((p and 0xFF) - (q and 0xFF))
            n += 3
        }
        return sum / (n * 255f)
    }

    private fun capture(): Bitmap {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        return bitmap
    }

    private fun shoot(bitmap: Bitmap, name: String) {
        File(SHOTS, "$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private val song = Song("x", "Salt on the Window", "Ferris Morrow", "https://covers.invalid/salt.jpg", "4:11")

    private fun state(videoMode: Boolean, fullCover: Boolean) = PlayerUiState(
        song = song, isPlaying = true, isSounding = true, isBuffering = false, hasNext = true, shuffle = false,
        repeatMode = Player.REPEAT_MODE_OFF, durationMs = 251_000, lyrics = LyricsState.NotFound, queue = listOf(song),
        currentIndex = 0, upNext = emptyList(), sound = SoundSettings(), theme = ThemeSettings(),
        ui = InterfaceSettings(playerStyle = PlayerStyle.APPLE_MUSIC, reduceAnimation = false, fullScreenCover = fullCover, movingCover = false),
        videoMode = videoMode, videoAvailable = true,
    )

    /** A cover with detail in every corner, so a cover moved or scaled shows in a shot. */
    private fun cover(): Bitmap {
        val s = 300
        val b = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, s.toFloat(), s.toFloat(), 0xFF3A6C71.toInt(), 0xFF6D77D7.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, s.toFloat(), s.toFloat(), p)
        p.shader = null
        p.color = 0xFFF2E6C9.toInt()
        for (i in 0 until 6) c.drawCircle(40f + i * 44f, 60f + (i % 3) * 70f, 16f, p)
        p.color = 0xFF20304A.toInt()
        c.drawRect(30f, 230f, 270f, 260f, p)
        return b
    }

    /** A frame standing in for the picture, [w] by [h], with black bars of its own at the sides as many music videos have. */
    private fun frame(w: Int = 1280, h: Int = 720): Bitmap {
        val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), 0xFF5A3A2C.toInt(), 0xFFE0B080.toInt(), android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = null
        p.color = 0xFF2B1A12.toInt()
        c.drawCircle(w * 0.45f, h * 0.45f, minOf(w, h) * 0.22f, p)
        p.color = 0xFFF5E8D0.toInt()
        c.drawRect(w * 0.78f, h * 0.1f, w * 0.84f, h * 0.9f, p)
        return b
    }

    private fun picture(bitmap: Bitmap): @Composable BoxScope.(Boolean) -> Unit = { crop ->
        Box(Modifier.matchParentSize().testTag("video-picture"), contentAlignment = Alignment.Center) {
            Image(bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = if (crop) ContentScale.Crop else ContentScale.Fit)
        }
    }

    private companion object {
        val SHOTS = File("build/screenshots/player/video-box-morph")

        /** How much darker than both its ends a frame of the crossfade may be, in brightness 0 to 1. */
        const val CROSSFADE_DIP = 0.06f

        /** How much more of the region than at either end may be near black in a frame of it. */
        const val CROSSFADE_BLACK = 0.05f

        /**
         * The most of the whole change one frame of it may make: a cut makes all of it at
         * once; a crossfade spreads it over frames. (Going back to the song it runs on the
         * clock's quick first stretch, a few frames; going to the video, a third of a second.)
         */
        const val CROSSFADE_STEP = 0.5f
    }
}
