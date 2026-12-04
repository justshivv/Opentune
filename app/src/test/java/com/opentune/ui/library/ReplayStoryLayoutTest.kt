package com.opentune.ui.library

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.history.ReplaySummary
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.theme.OpenTuneTheme
import com.opentune.ui.wrapped.SHARE_HEIGHT
import com.opentune.ui.wrapped.SHARE_WIDTH
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Every page of the Replay story on a small phone, a tall one, a tablet and a phone on its
 * side, with a short Replay (one runner-up) and a long one (four, with long names), as
 * pictures under build/screenshots/replay-story to look at.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = android.app.Application::class)
class ReplayStoryLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi") fun smallPhoneShort() = story("small", "short")
    @Test @Config(qualifiers = "w360dp-h640dp-xhdpi") fun smallPhoneLong() = story("small", "long")
    @Test @Config(qualifiers = "w411dp-h891dp-xxhdpi") fun tallPhoneShort() = story("tall", "short")
    @Test @Config(qualifiers = "w411dp-h891dp-xxhdpi") fun tallPhoneLong() = story("tall", "long")
    @Test @Config(qualifiers = "w800dp-h1280dp-hdpi") fun tabletShort() = story("tablet", "short")
    @Test @Config(qualifiers = "w800dp-h1280dp-hdpi") fun tabletLong() = story("tablet", "long")
    @Test @Config(qualifiers = "w891dp-h411dp-land-xxhdpi") fun sidewaysShort() = story("land", "short")
    @Test @Config(qualifiers = "w891dp-h411dp-land-xxhdpi") fun sidewaysLong() = story("land", "long")

    private fun story(device: String, data: String) {
        covers()
        compose.mainClock.autoAdvance = false
        val summary = if (data == "short") ReplayFixtures.short() else ReplayFixtures.long()
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
                ReplayStory(summary, ReplayRange.YEAR, onDismiss = {})
            }
        }
        // Each page caught three seconds in, once its motion has settled.
        for (page in 0 until 7) {
            compose.mainClock.advanceTimeBy(if (page == 0) 3_000 else 6_000)
            save("$device-$data-$page", topWindow() ?: compose.activity.window.decorView)
        }
    }

    @Test @Config(qualifiers = "w411dp-h891dp-xxhdpi") fun sharedPicturesShort() = pictures("short")
    @Test @Config(qualifiers = "w411dp-h891dp-xxhdpi") fun sharedPicturesLong() = pictures("long")

    /** Each page as it's shared: recorded off screen at the story size, then drawn here to look at. */
    private fun pictures(data: String) {
        covers()
        val summary = if (data == "short") ReplayFixtures.short() else ReplayFixtures.long()
        var index by mutableIntStateOf(0)
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
                val layer = rememberGraphicsLayer()
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    ReplaySharePicture(summary, ReplayRange.YEAR, index, layer)
                    Box(Modifier.fillMaxSize().drawBehind { drawLayer(layer) })
                }
            }
        }
        repeat(replayPageCount(summary, ReplayRange.YEAR)) { i ->
            compose.runOnIdle { index = i }
            compose.waitForIdle()
            val view = compose.activity.window.decorView
            val full = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            compose.runOnUiThread { view.draw(Canvas(full)) }
            // The picture sits at the content's top left.
            val at = IntArray(2).also { compose.activity.findViewById<View>(android.R.id.content).getLocationInWindow(it) }
            val card = Bitmap.createBitmap(full, at[0], at[1], SHARE_WIDTH, SHARE_HEIGHT)
            File("build/screenshots/replay-story/share-$data-$i.png").apply { parentFile!!.mkdirs() }.outputStream().use { card.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun covers() {
        val engine = FakeImageLoaderEngine.Builder().apply {
            for (i in 0 until 8) {
                val url = "https://img.test/c$i"
                intercept({ it is String && it.startsWith(url) }, android.graphics.drawable.BitmapDrawable(compose.activity.resources, ReplayFixtures.cover(url)).asImage())
            }
        }.build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(compose.activity).components { add(engine) }.build())
    }

    private fun topWindow(): View? = runCatching {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val views = global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as List<*>
        views.filterIsInstance<View>().lastOrNull { it.isAttachedToWindow }
    }.getOrNull()

    private fun save(name: String, view: View) {
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        File("build/screenshots/replay-story/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

/** Made-up listening for the Replay pictures and tests: every name here is invented. */
internal object ReplayFixtures {
    private val longSongs = listOf(
        Triple("The Lantern Keeper's Unbelievably Long Midnight Confession (Extended Orchestral Version)", "Mira Kestrel & The Hollow Pines Ensemble", "Songs From a Lighthouse at the Edge of Everything"),
        Triple("Paper Comets", "Oskar Vellund", "Weatherglass"),
        Triple("Salt and Saffron Afternoons Beneath the Old Bridge", "The Velvet Orchards, Juniper Hale, Tamsin Rook", "Orchard Radio"),
        Triple("Nine Small Rivers", "Ada Quillon", "Low Tide Atlas"),
        Triple("Neon Monsoon", "Kavi Ardent", "City of Umbrellas"),
        Triple("Glasshouse", "Lio Marrow", "Glasshouse"),
    )
    private val shortSongs = listOf(
        Triple("Ember", "Noa Fenn", "Kindling"),
        Triple("Tide", "Rue Calder", "Shoreline"),
    )

    fun short(): ReplaySummary = summary(shortSongs, plays = { i -> 6 - i * 2 })
    fun long(): ReplaySummary = summary(longSongs, plays = { i -> 14 - i * 2 })

    private fun summary(songs: List<Triple<String, String, String>>, plays: (Int) -> Int): ReplaySummary {
        val now = System.currentTimeMillis()
        var n = 0
        val records = songs.flatMapIndexed { i, (title, artist, album) ->
            List(plays(i)) {
                n++
                PlayRecord("v$i", title, artist, "https://img.test/c$i", "3:30", album, now - n * 3_100_000L, 210_000L)
            }
        }
        return History.replay(records, 0)
    }

    /** A cover: a diagonal wash in a colour of its own, with a few rings, so it reads as a picture. */
    fun cover(url: String, side: Int = 300): Bitmap {
        val hue = (url.substringAfterLast("c").toIntOrNull() ?: 0) * 47f % 360f
        val a = android.graphics.Color.HSVToColor(floatArrayOf(hue, 0.55f, 0.85f))
        val b = android.graphics.Color.HSVToColor(floatArrayOf((hue + 50f) % 360f, 0.7f, 0.35f))
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawRect(0f, 0f, side.toFloat(), side.toFloat(), Paint().apply { shader = LinearGradient(0f, 0f, side.toFloat(), side.toFloat(), a, b, Shader.TileMode.CLAMP) })
        val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = side * 0.03f; color = 0x55FFFFFF }
        for (k in 1..3) c.drawCircle(side * 0.62f, side * 0.4f, side * 0.12f * k, ring)
        return out
    }
}
