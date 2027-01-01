package com.opentune.ui.library

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.history.ArtistFaces
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.browse.SongActions
import com.opentune.ui.components.Haptics
import org.junit.Assert.assertTrue
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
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

/**
 * Replay's page in every period, dark and light, with covers and artist photos, a thin
 * history and none; and every page of its story. Pictures under build/screenshots/replay.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class ReplayScreenshotTest {
    companion object {
        /** A tall phone, close to a Galaxy S25 Ultra's screen. */
        const val TALL = "w412dp-h915dp-xxxhdpi"
    }

    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    /** Made-up songs: title, artist, album. Every name here is invented. */
    private val songs = listOf(
        Triple("Paper Comets", "Oskar Vellund", "Weatherglass"),
        Triple("Nine Small Rivers", "Ada Quillon", "Low Tide Atlas"),
        Triple("Neon Monsoon", "Kavi Ardent", "City of Umbrellas"),
        Triple("Glasshouse", "Lio Marrow", "Glasshouse"),
        Triple("Ember", "Noa Fenn", "Kindling"),
        Triple("Salt and Saffron", "Juniper Hale", "Orchard Radio"),
        Triple("Tide", "Rue Calder", "Shoreline"),
        Triple("Lanterns", "Oskar Vellund", "Weatherglass"),
        Triple("Small Hours", "Mira Kestrel", "Lighthouse"),
        Triple("Copper Sky", "Ada Quillon", "Low Tide Atlas"),
    )
    private val artists = songs.map { it.second }.distinct()

    @Before fun setUp() {
        val context = compose.activity
        AppSettings.init(context)
        AppSettings.updateUi { it.copy(reduceAnimation = false) }
        History.init(context)
        val engine = FakeImageLoaderEngine.Builder().apply {
            for (i in 0 until 10) {
                val url = "https://img.test/c$i"
                intercept({ it is String && it.startsWith(url) }, android.graphics.drawable.BitmapDrawable(context.resources, ReplayFixtures.cover(url)).asImage())
            }
            artists.indices.forEach { i ->
                intercept({ it is String && it.startsWith("https://img.test/face$i") }, android.graphics.drawable.BitmapDrawable(context.resources, face(i)).asImage())
            }
        }.build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components { add(engine) }.coroutineContext(Dispatchers.Unconfined).build())
        artists.forEachIndexed { i, a -> ArtistFaces.keep(a, "https://img.test/face$i") }
    }

    /** A stand-in artist photo: a warm wash with a head and shoulders, so a photo reads as one. */
    private fun face(i: Int): Bitmap {
        val side = 300
        val b = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        val hue = (i * 61f + 20f) % 360f
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        p.shader = android.graphics.LinearGradient(0f, 0f, 0f, side.toFloat(),
            android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.45f, 0.8f)), android.graphics.Color.HSVToColor(floatArrayOf((hue + 30) % 360, 0.6f, 0.3f)),
            android.graphics.Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, side.toFloat(), side.toFloat(), p)
        p.shader = null
        p.color = android.graphics.Color.HSVToColor(floatArrayOf((hue + 180) % 360, 0.25f, 0.95f))
        c.drawCircle(side * 0.5f, side * 0.42f, side * 0.17f, p)
        c.drawCircle(side * 0.5f, side * 1.04f, side * 0.4f, p)
        return b
    }

    private fun load(records: List<PlayRecord>) = History.importJson(Json.encodeToJsonElement(ListSerializer(PlayRecord.serializer()), records))

    /**
     * A year and more of listening, most of it recent: this week's few songs, the month's,
     * the year's spread across it, and some from last year for all time. Each period ranks differently.
     */
    private fun listens() {
        val now = System.currentTimeMillis()
        val hour = 3_600_000L
        val records = buildList {
            // This week: forty plays over the last two days, mostly late in the evening.
            for (i in 0 until 40) {
                val pick = listOf(0, 0, 1, 2, 0, 3, 1, 4, 2, 0)[i % 10]
                add(record(pick, now - (i * 70L * 60_000L) - (i % 4) * hour))
            }
            // The rest of the year: every day or so, other favourites.
            for (i in 0 until 220) {
                val pick = listOf(1, 1, 5, 2, 6, 1, 7, 3, 8, 9, 5, 1)[i % 12]
                add(record(pick, now - 3 * 24 * hour - i * 34L * hour))
            }
            // Last year.
            for (i in 0 until 60) add(record(listOf(6, 6, 8, 4)[i % 4], now - 400 * 24 * hour - i * 20L * hour))
        }
        load(records)
    }

    /** Where the story's year starts. Not 1 January: early in January it would hold next to nothing. */
    private fun aYearAgo() = System.currentTimeMillis() - 365L * 24 * 3_600_000L

    private fun record(pick: Int, at: Long): PlayRecord {
        val (title, artist, album) = songs[pick]
        return PlayRecord("v$pick", title, artist, "https://img.test/c$pick", "3:30", album, at, 150_000L + (pick % 3) * 40_000L)
    }

    private fun page(mode: ThemeMode) {
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = mode, dynamicColor = false)) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    ReplayScreen(PaddingValues(), SongActions(null, false, { _, _, _, _ -> }, {}, {}), onBack = {})
                }
            }
        }
        compose.waitForIdle()
    }

    private fun periods(mode: ThemeMode, folder: String) {
        page(mode)
        for (r in listOf(ReplayRange.YEAR, ReplayRange.WEEK, ReplayRange.MONTH, ReplayRange.ALL)) {
            compose.onNodeWithText(r.label).performClick()
            compose.waitForIdle()
            compose.mainClock.advanceTimeBy(2_000)
            compose.waitForIdle()
            save("$folder/${r.name.lowercase()}-${mode.name.lowercase()}", compose.activity.window.decorView)
        }
    }

    /** The first screenful of the page, as you open it. */
    @Test fun pageDark() { listens(); periods(ThemeMode.DARK, "replay/screen") }
    @Test fun pageLight() { listens(); periods(ThemeMode.LIGHT, "replay/screen") }

    /** The whole page, top to bottom, on a very tall window. */
    @Test @Config(qualifiers = "w411dp-h2900dp-xhdpi") fun wholePageDark() { listens(); periods(ThemeMode.DARK, "replay/whole") }
    @Test @Config(qualifiers = "w411dp-h2900dp-xhdpi") fun wholePageLight() { listens(); periods(ThemeMode.LIGHT, "replay/whole") }

    /** One song, three times: only what it can fill. */
    @Test @Config(qualifiers = "w411dp-h1600dp-xhdpi") fun thinHistory() {
        val now = System.currentTimeMillis()
        load(List(3) { record(0, now - it * 600_000L) })
        page(ThemeMode.DARK)
        save("replay/thin/page-dark", compose.activity.window.decorView)
    }

    @Test @Config(qualifiers = "w411dp-h1600dp-xhdpi") fun thinHistoryLight() {
        val now = System.currentTimeMillis()
        load(List(3) { record(0, now - it * 600_000L) })
        page(ThemeMode.LIGHT)
        save("replay/thin/page-light", compose.activity.window.decorView)
    }

    /** Nothing this year, but something before: the friendly note and the way to all time. */
    @Test fun emptyPeriod() {
        val now = System.currentTimeMillis()
        load(List(5) { record(it, now - 400L * 24 * 3_600_000L - it * 3_600_000L) })
        page(ThemeMode.DARK)
        save("replay/thin/empty-dark", compose.activity.window.decorView)
    }

    /** Nothing at all yet. */
    @Test fun emptyHistoryLight() {
        load(emptyList())
        page(ThemeMode.LIGHT)
        save("replay/thin/empty-light", compose.activity.window.decorView)
    }

    /** Every page of the story, settled, and one caught as it comes in. */
    @Test fun story() = story("replay/story")

    /** On a tall phone, the shape of a Galaxy S25 Ultra's screen. */
    @Test @Config(qualifiers = TALL) fun storyOnATallPhone() = story("replay/story-tall")

    /** What the pages played, and when (the test clock's milliseconds); none reaches the phone's vibrator. */
    private val felt = mutableListOf<Pair<Long, Haptics.Cue>>()

    private fun story(folder: String) {
        listens()
        compose.mainClock.autoAdvance = false
        val summary = History.replay(History.records.value, aYearAgo())
        val count = replayPageCount(summary, ReplayRange.YEAR)
        assertEquals(listOf("intro", "minutes", "top-artist", "top-song", "top-album", "explored", "summary"), replayPageIds(summary, ReplayRange.YEAR))
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
                ReplayStory(summary, ReplayRange.YEAR, onDismiss = {}, onCue = { felt += compose.mainClock.currentTime to it })
            }
        }
        for (page in 0 until count) {
            if (page == 1) {
                compose.mainClock.advanceTimeBy(700)
                save("$folder/%02d-arriving".format(page), topWindow() ?: compose.activity.window.decorView)
                compose.mainClock.advanceTimeBy(2_600)
            } else {
                compose.mainClock.advanceTimeBy(3_300)
            }
            save("$folder/%02d".format(page), topWindow() ?: compose.activity.window.decorView)
            compose.mainClock.advanceTimeBy(2_750)
        }
        // Each page runs six seconds; its feels are those in its six, against the first (its arrival).
        val first = felt.first().first
        val pages = List(count) { i ->
            val inPage = felt.filter { it.first - first in (i * 6_000L - 30)..((i + 1) * 6_000L - 31) }
            val start = inPage.firstOrNull()?.first ?: 0L
            inPage.map { (at, c) -> at - start to c }
        }
        File("build/screenshots/$folder/feels.txt").writeText(
            replayPageIds(summary, ReplayRange.YEAR).zip(pages).joinToString("\n") { (id, cues) -> "$id: " + cues.joinToString(", ") { (at, c) -> "$c@$at" } },
        )
        // Every page is felt as it comes in, and each at the moments it shows something.
        pages.forEachIndexed { i, cues -> assertTrue("page $i felt nothing", cues.isNotEmpty()) }
        assertEquals(Haptics.Cue.RUMBLE, pages[0].first().second)
        assertTrue(pages[0].any { it.second == Haptics.Cue.THUD && it.first in 860L..940L })
        assertTrue(pages[1].count { it.second == Haptics.Cue.TICK } >= 8)
        assertTrue(pages[1].any { it.second == Haptics.Cue.CLICK && it.first in 2_060L..2_140L })
        assertTrue(pages[2].any { it.second == Haptics.Cue.THUD && it.first in 110L..200L })
        // A tick for each runner-up as it comes in.
        assertEquals(4, pages[2].count { it.second == Haptics.Cue.TICK && it.first in 780L..1_300L })
    }

    /** With less motion nothing is felt, and pages are finished at once. */
    @Test fun noFeelsWithLessMotion() {
        listens()
        AppSettings.updateUi { it.copy(reduceAnimation = true) }
        compose.mainClock.autoAdvance = false
        val summary = History.replay(History.records.value, aYearAgo())
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
                ReplayStory(summary, ReplayRange.YEAR, onDismiss = {}, onCue = { felt += compose.mainClock.currentTime to it })
            }
        }
        compose.mainClock.advanceTimeBy(20_000)
        assertEquals(emptyList<Pair<Long, Haptics.Cue>>(), felt)
    }

    /** The story of one song played three times: the pages it can fill. */
    @Test fun thinStory() {
        val now = System.currentTimeMillis()
        load(List(3) { record(0, now - it * 600_000L) })
        compose.mainClock.autoAdvance = false
        val summary = History.replay(History.records.value, ReplayRange.WEEK.since())
        val count = replayPageCount(summary, ReplayRange.WEEK)
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
                ReplayStory(summary, ReplayRange.WEEK, onDismiss = {})
            }
        }
        for (page in 0 until count) {
            compose.mainClock.advanceTimeBy(3_300)
            save("replay/story-thin/%02d".format(page), topWindow() ?: compose.activity.window.decorView)
            compose.mainClock.advanceTimeBy(2_750)
        }
    }

    /** With less motion, a page is finished the moment it's shown. */
    @Test fun storyWithLessMotion() {
        listens()
        AppSettings.updateUi { it.copy(reduceAnimation = true) }
        compose.mainClock.autoAdvance = false
        val summary = History.replay(History.records.value, aYearAgo())
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
                ReplayStory(summary, ReplayRange.YEAR, onDismiss = {}, startPage = 1)
            }
        }
        compose.mainClock.advanceTimeBy(100)
        save("replay/story-still/01", topWindow() ?: compose.activity.window.decorView)
    }

    private fun topWindow(): View? = runCatching {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as List<*>
        views.filterIsInstance<View>().lastOrNull { it.isAttachedToWindow }
    }.getOrNull()

    private fun save(name: String, view: View) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(android.graphics.Canvas(bitmap)) }
        File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
