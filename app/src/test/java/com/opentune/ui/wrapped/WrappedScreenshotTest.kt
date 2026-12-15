package com.opentune.ui.wrapped

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.click
import androidx.compose.ui.test.down
import androidx.compose.ui.test.up
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.runtime.mutableIntStateOf
import com.opentune.ui.components.Haptics.Cue
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.history.Wrapped
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ControlStyle
import com.opentune.ui.browse.SongActions
import com.opentune.ui.player.PlayerControls
import java.io.File
import java.util.Calendar
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Every Wrapped page (and a few moments within them), and the Morph buttons part-way through their change, to build/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class WrappedScreenshotTest {
    companion object {
        /** A tall phone, close to a Galaxy S25 Ultra's screen. */
        const val TALL = "w412dp-h915dp-xxxhdpi"
    }

    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val now = Calendar.getInstance().apply { set(2026, Calendar.OCTOBER, 8, 21, 0, 0) }.timeInMillis
    private val yearStart = Calendar.getInstance().apply { set(2026, Calendar.JANUARY, 1, 0, 0, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
    private val colors = listOf(0xFFE0457B, 0xFF3A7BD5, 0xFF2BB673, 0xFFF2A93B, 0xFF8E44AD, 0xFF16A085)
    private val artists = listOf("Anuv Jain", "Arijit Singh", "The Weeknd", "Prateek Kuhad", "Dua Lipa", "AP Dhillon")
    private val genres = mapOf("Anuv Jain" to "Indie Pop", "Arijit Singh" to "Bollywood", "The Weeknd" to "R&B", "Prateek Kuhad" to "Singer-songwriter", "Dua Lipa" to "Pop")
    private val lookups = WrappedLookups(
        face = { name, _ -> "https://img.invalid/face${artists.indexOf(name)}=w120-h120" },
        learnGenres = {},
        genreOf = genres::get,
        work = EmptyCoroutineContext,
    )

    /** A stand-in cover: a diagonal wash of [color] with a lighter disc, so covers read as pictures. */
    private fun cover(color: Long, face: Boolean): Bitmap {
        val side = 240
        val b = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        val base = color.toInt()
        val dark = android.graphics.Color.rgb(android.graphics.Color.red(base) / 3, android.graphics.Color.green(base) / 3, android.graphics.Color.blue(base) / 3)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, side.toFloat(), side.toFloat(), base, dark, android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, side.toFloat(), side.toFloat(), p)
        p.shader = null
        p.color = 0x55FFFFFF
        if (face) {
            c.drawCircle(side * 0.5f, side * 0.4f, side * 0.18f, p)
            c.drawCircle(side * 0.5f, side * 1.02f, side * 0.4f, p)
        } else {
            c.drawCircle(side * 0.68f, side * 0.34f, side * 0.22f, p)
        }
        return b
    }

    @Before fun setUp() {
        val context = compose.activity
        AppSettings.init(context)
        AppSettings.updateUi { it.copy(reduceAnimation = false) }
        val engine = FakeImageLoaderEngine.Builder().apply {
            colors.forEachIndexed { i, c ->
                intercept({ it is String && it.contains("/face$i") }, android.graphics.drawable.BitmapDrawable(context.resources, cover(colors[(i + 2) % colors.size], true)).asImage())
                intercept({ it is String && it.contains("/c$i") }, android.graphics.drawable.BitmapDrawable(context.resources, cover(c, false)).asImage())
            }
        }.build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components { add(engine) }.coroutineContext(Dispatchers.Unconfined).build())
        val songs = listOf("Husn", "Kesariya", "Blinding Lights", "cold/mess", "Levitating", "Excuses", "Baarishein", "Tum Se Hi")
        val records = buildList {
            var t = now
            for (i in 0 until 420) {
                val weight = listOf(0, 0, 0, 1, 1, 2, 3, 4, 5, 6, 7)[i % 11]
                val pick = if (i % 3 == 0) 0 else weight % songs.size
                val a = pick % artists.size
                add(PlayRecord("v$pick", songs[pick], artists[a], "https://img.invalid/c${pick % colors.size}=w60-h60", "3:30", "Album ${a + 1}", t, 210_000))
                // Mostly late at night, a few each day, spread across most of the year.
                t -= if (i % 4 == 3) (20 + (i % 7) * 12) * 60 * 60 * 1000L else 15 * 60 * 1000L
            }
        }
        load(records)
    }

    private fun load(records: List<PlayRecord>) = History.importJson(Json.encodeToJsonElement(ListSerializer(PlayRecord.serializer()), records))

    /** What the pages played, and when (the test clock's milliseconds); none reaches the phone's vibrator. */
    private val felt = mutableListOf<Pair<Long, Cue>>()

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(darkColorScheme()) {
                WrappedScreen(
                    SongActions(null, false, { _, _, _, _ -> }, {}, {}), onBack = {}, nowMs = now, lookups = lookups,
                    onCue = { felt += compose.mainClock.currentTime to it },
                )
            }
        }
    }

    private fun next() = compose.onRoot().performTouchInput { click(Offset(width * 0.85f, height * 0.45f)) }

    /** How long after a page comes in it has settled. */
    private fun settled(slide: Slide) = when (slide) {
        Slide.TOP_ARTIST -> 500L + 2 * TEASE_MS + 2_400
        Slide.TOP_SONG -> 5_000L
        Slide.INTRO, Slide.MINUTES, Slide.GENRES -> 3_400L
        else -> 3_000L
    }

    @Test fun slides() = slides("wrapped")

    /** On a tall phone, the shape of a Galaxy S25 Ultra's screen. */
    @Test @Config(qualifiers = TALL) fun slidesOnATallPhone() = slides("wrapped-tall")

    private fun slides(folder: String) {
        val expected = slidesFor(Wrapped.summarize(History.records.value, yearStart, now, genreOf = genres::get))
        assertEquals(Slide.entries.toList(), expected)
        show()
        compose.mainClock.advanceTimeBy(500)
        save("$folder/gathering")
        compose.mainClock.advanceTimeBy(1_200)
        expected.forEachIndexed { i, slide ->
            var at = 0L
            fun until(ms: Long) { compose.mainClock.advanceTimeBy(ms - at); at = ms }
            when (slide) {
                Slide.TOP_ARTIST -> { until(900); save("$folder/${"%02d".format(i)}-teaser"); until(500L + 2 * TEASE_MS + 900); save("$folder/${"%02d".format(i)}-burst") }
                Slide.TOP_SONG -> { until(1_300); save("$folder/${"%02d".format(i)}-card"); until(2_650); save("$folder/${"%02d".format(i)}-flip") }
                Slide.INTRO -> { until(1_400); save("$folder/${"%02d".format(i)}-landing") }
                else -> Unit
            }
            until(settled(slide))
            save("$folder/${"%02d".format(i)}")
            if (i < expected.lastIndex) {
                next()
                // Caught mid-turn once, to see one page give way to the next.
                if (i == 1) {
                    compose.mainClock.advanceTimeBy(300)
                    save("$folder/turning")
                }
            }
        }
    }

    @Test fun lessMotionShowsEachPageFinished() {
        AppSettings.updateUi { it.copy(reduceAnimation = true) }
        show()
        compose.mainClock.advanceTimeBy(200)
        listOf(Slide.INTRO, Slide.MINUTES, Slide.DAY, Slide.CLOCK, Slide.GENRES, Slide.TOP_ARTIST).forEachIndexed { i, _ ->
            compose.mainClock.advanceTimeBy(50)
            save("wrapped-still/${"%02d".format(i)}")
            next()
        }
        // Finished at once, and nothing felt.
        assertEquals(emptyList<Pair<Long, Cue>>(), felt)
    }

    /**
     * Each page's feels, against the moment it came in: the soft tap as it arrives (or
     * something heavier at that moment), and what its motion shows, at the times it shows it.
     * Written out to build/screenshots/wrapped/feels.txt to read as the page-by-page map.
     */
    @Test fun eachPageIsFeltInTimeWithWhatItShows() {
        val slides = slidesFor(Wrapped.summarize(History.records.value, yearStart, now, genreOf = genres::get))
        show()
        compose.mainClock.advanceTimeBy(1_700)
        val pages = mutableListOf<Pair<Slide, List<Pair<Long, Cue>>>>()
        slides.forEachIndexed { i, slide ->
            // The opening came in during the gathering's last moments; each later page after the tap.
            if (i > 0) felt.clear()
            compose.mainClock.advanceTimeBy(5_000)
            // Relative to the page's first feel, which comes with its first frame.
            val start = felt.firstOrNull()?.first ?: 0L
            pages += slide to felt.map { (at, c) -> at - start to c }
            next()
        }
        File("build/screenshots/wrapped/feels.txt").apply { parentFile!!.mkdirs() }
            .writeText(pages.joinToString("\n") { (slide, cues) -> "$slide: " + cues.joinToString(", ") { (at, c) -> "$c@$at" } })
        val by = pages.toMap()
        // Every page is felt as it comes in.
        by.forEach { (slide, cues) -> assertTrue("$slide felt nothing", cues.isNotEmpty()) }
        // The wall rumbles in, and the year lands with a thud about 900ms later.
        assertEquals(Cue.RUMBLE, by.getValue(Slide.INTRO).first().second)
        assertNear(900, by.getValue(Slide.INTRO).first { it.second == Cue.THUD }.first)
        // The minutes tick as they count up, no closer than 50ms apart, and click as they land at 2.5s.
        val minutes = by.getValue(Slide.MINUTES)
        val ticks = minutes.filter { it.second == Cue.TICK && it.first < 1_600 }.map { it.first }
        assertTrue("${ticks.size} ticks", ticks.size >= 8)
        ticks.zipWithNext().forEach { (a, b) -> assertTrue("$a, $b", b - a >= 48) }
        assertNear(2_500, minutes.first { it.second == Cue.CLICK }.first)
        // The biggest day lights up with a click, the dial's hour with a click.
        assertNear(1_700, by.getValue(Slide.DAY).first { it.second == Cue.CLICK }.first)
        assertNear(1_600, by.getValue(Slide.CLOCK).first { it.second == Cue.CLICK }.first)
        // A feel for each genre as it comes in, the first a click.
        assertEquals(5, by.getValue(Slide.GENRES).count { it.first >= 300 })
        // The artist lands with a thud and a scatter of specks 250ms after it.
        val artist = by.getValue(Slide.TOP_ARTIST)
        val thud = artist.first { it.second == Cue.THUD }.first
        assertNear(500 + 2 * TEASE_MS, thud)
        assertNear(thud.toInt() + 250, artist.first { it.second == Cue.SPARKLE }.first)
        // The song's card turns over with a rise into a click.
        assertNear(2_300, by.getValue(Slide.TOP_SONG).first { it.second == Cue.RISE }.first)
        // A feel for each row of the lists.
        assertEquals(5, by.getValue(Slide.ARTISTS).count { it.first in 200..1_000 })
    }

    /** Held, a page's clock stands still: nothing more is felt until it's let go. */
    @Test fun holdingAPagePausesItsFeels() {
        show()
        compose.mainClock.advanceTimeBy(1_700)
        next()
        felt.clear()
        compose.mainClock.advanceTimeBy(400)
        val before = felt.size
        assertTrue(before > 0)
        compose.onRoot().performTouchInput { down(Offset(width * 0.6f, height * 0.5f)) }
        compose.mainClock.advanceTimeBy(3_000)
        assertEquals(before, felt.size)
        compose.onRoot().performTouchInput { up() }
        compose.mainClock.advanceTimeBy(2_500)
        // Let go, the count goes on and lands.
        assertTrue(felt.size > before)
        assertTrue(felt.drop(before).any { it.second == Cue.CLICK })
    }

    private fun assertNear(expected: Int, actual: Long) = assertTrue("expected about $expected, was $actual", kotlin.math.abs(actual - expected) <= 40)

    @Test fun aThinHistorySkipsThePagesItCantFill() {
        // One song by one artist, three times on one day, no album.
        load(List(3) { PlayRecord("v0", "Husn", "Anuv Jain", "https://img.invalid/c0=w60-h60", "3:30", null, now - it * 600_000L, 210_000) })
        val slides = slidesFor(Wrapped.summarize(History.records.value, yearStart, now, genreOf = genres::get))
        assertEquals(listOf(Slide.INTRO, Slide.MINUTES, Slide.CLOCK, Slide.TOP_ARTIST, Slide.TOP_SONG, Slide.SUMMARY), slides)
        show()
        compose.mainClock.advanceTimeBy(1_700)
        slides.forEachIndexed { i, slide ->
            compose.mainClock.advanceTimeBy(settled(slide))
            save("wrapped-thin/${"%02d".format(i)}")
            next()
        }
    }

    @Test fun anEmptyHistoryIsJustTheOpening() {
        load(emptyList())
        assertEquals(listOf(Slide.INTRO), slidesFor(Wrapped.summarize(emptyList(), yearStart, now)))
        show()
        compose.mainClock.advanceTimeBy(1_700 + 3_000)
        save("wrapped-thin/empty")
        next()
        compose.mainClock.advanceTimeBy(1_000)
    }

    /**
     * Every page as it's shared: laid out off screen as a 9:16 story picture, finished, with
     * the name row and mark and none of the buttons, then drawn here to look at. The summary's
     * is the one its Share button sends.
     */
    @Test @Config(qualifiers = TALL) fun sharedPictures() {
        val base = Wrapped.summarize(History.records.value, yearStart, now, genreOf = genres::get)
        val summary = base.copy(topArtists = base.topArtists.map { a -> a.copy(thumbnailUrl = "https://img.invalid/face${artists.indexOf(a.title)}=w120-h120") })
        val slides = slidesFor(summary)
        var index by mutableIntStateOf(0)
        compose.setContent {
            MaterialTheme(darkColorScheme()) {
                val layer = rememberGraphicsLayer()
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    val slide = slides[index]
                    WrappedSharePicture(slide, summary, WrappedPeriod.YEAR, 2026, now, "2026", "Wrapped 26", paletteFor(null, slide.hue, bright = slide == Slide.ARTISTS || slide == Slide.ALBUMS), layer)
                    Box(Modifier.fillMaxSize().drawBehind { drawLayer(layer) })
                }
            }
        }
        slides.forEachIndexed { i, slide ->
            compose.runOnIdle { index = i }
            compose.waitForIdle()
            val view = compose.activity.window.decorView
            val full = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            compose.runOnUiThread { view.draw(android.graphics.Canvas(full)) }
            val at = IntArray(2).also { compose.activity.findViewById<android.view.View>(android.R.id.content).getLocationInWindow(it) }
            val card = Bitmap.createBitmap(full, at[0], at[1], SHARE_WIDTH, SHARE_HEIGHT)
            // Full bleed: the wash reaches every corner and edge, no black band anywhere.
            listOf(2 to 2, SHARE_WIDTH - 3 to 2, 2 to SHARE_HEIGHT - 3, SHARE_WIDTH - 3 to SHARE_HEIGHT - 3, SHARE_WIDTH / 2 to SHARE_HEIGHT - 3, SHARE_WIDTH / 2 to 2).forEach { (x, y) ->
                val c = card.getPixel(x, y)
                assertTrue("$slide is black at $x,$y", android.graphics.Color.red(c) + android.graphics.Color.green(c) + android.graphics.Color.blue(c) > 12)
            }
            File("build/screenshots/wrapped-share/${"%02d".format(i)}-${slide.name.lowercase()}.png").apply { parentFile!!.mkdirs() }
                .outputStream().use { card.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test fun morphButtons() {
        var playing by mutableStateOf(false)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(darkColorScheme()) {
                Box(Modifier.fillMaxSize().background(Color(0xFF15131A)).padding(24.dp), contentAlignment = Alignment.Center) {
                    PlayerControls(playing, false, true, {}, {}, {}, style = ControlStyle.MORPH)
                }
            }
        }
        compose.mainClock.advanceTimeBy(1_000)
        save("morph/paused")
        compose.runOnUiThread { playing = true }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        var at = 0L
        listOf(0L, 60, 120, 200, 300, 450, 700, 1_200).forEach { t ->
            compose.mainClock.advanceTimeBy(t - at)
            at = t
            save("morph/play-${"%04d".format(t)}")
        }
        compose.runOnUiThread { playing = false }
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(150)
        save("morph/pause-0150")
        compose.mainClock.advanceTimeBy(1_200)
        save("morph/pause-1350")
    }

    private fun save(name: String) {
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val file = File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
