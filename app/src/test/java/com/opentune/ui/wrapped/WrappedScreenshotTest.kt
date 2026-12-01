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

    private fun show() {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(darkColorScheme()) {
                WrappedScreen(SongActions(null, false, { _, _, _, _ -> }, {}, {}), onBack = {}, nowMs = now, lookups = lookups)
            }
        }
    }

    private fun next() = compose.onRoot().performTouchInput { click(Offset(width * 0.85f, height * 0.45f)) }

    /** How long after a page comes in it has settled. */
    private fun settled(slide: Slide) = when (slide) {
        Slide.TOP_ARTIST -> 4_600L
        Slide.TOP_SONG -> 5_000L
        Slide.INTRO, Slide.MINUTES, Slide.GENRES -> 3_400L
        else -> 3_000L
    }

    @Test fun slides() {
        val expected = slidesFor(Wrapped.summarize(History.records.value, yearStart, now, genreOf = genres::get))
        assertEquals(Slide.entries.toList(), expected)
        show()
        compose.mainClock.advanceTimeBy(500)
        save("wrapped/gathering")
        compose.mainClock.advanceTimeBy(1_200)
        expected.forEachIndexed { i, slide ->
            var at = 0L
            fun until(ms: Long) { compose.mainClock.advanceTimeBy(ms - at); at = ms }
            when (slide) {
                Slide.TOP_ARTIST -> { until(900); save("wrapped/${"%02d".format(i)}-teaser"); until(3_100); save("wrapped/${"%02d".format(i)}-burst") }
                Slide.TOP_SONG -> { until(1_300); save("wrapped/${"%02d".format(i)}-card"); until(2_650); save("wrapped/${"%02d".format(i)}-flip") }
                Slide.INTRO -> { until(1_400); save("wrapped/${"%02d".format(i)}-landing") }
                else -> Unit
            }
            until(settled(slide))
            save("wrapped/${"%02d".format(i)}")
            if (i < expected.lastIndex) {
                next()
                // Caught mid-turn once, to see one page give way to the next.
                if (i == 1) {
                    compose.mainClock.advanceTimeBy(300)
                    save("wrapped/turning")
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
    }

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

    @Test fun poster() {
        val summary = Wrapped.summarize(History.records.value, 0, now)
        val cover = cover(colors[1], false)
        val poster = WrappedPoster.draw(summary, "2026", cover(colors[3], true), listOf(cover, null, cover, cover, null))
        val file = File("build/screenshots/wrapped/poster.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { poster.compress(Bitmap.CompressFormat.PNG, 100, it) }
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
