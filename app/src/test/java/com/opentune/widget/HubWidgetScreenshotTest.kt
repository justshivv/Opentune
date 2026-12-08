package com.opentune.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.drawable.BitmapDrawable
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.R
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import java.io.File
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.opentune.playback.PlaySongs
import com.opentune.playback.PlaybackService
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The hub widget on each of its tabs, and switching tabs; saved to build/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "xxhdpi", application = Application::class)
class HubWidgetScreenshotTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    private val played = listOf(
        Triple("Afterlight", "Sela", 0xFF5B6BFF.toInt()),
        Triple("Paper Moons", "The Lanterns", 0xFFE0703A.toInt()),
        Triple("Slow Tide", "Mira Vale", 0xFF2FA58E.toInt()),
        Triple("Northern Line", "June Arden", 0xFFD94F7C.toInt()),
        Triple("Glasshouse", "Sela", 0xFF8E7CF0.toInt()),
    )

    @Before fun setUp() {
        HubWidgets.lookUpSearches = false
        LibraryStore.init(context)
        AppSettings.init(context)
        History.init(context)
        History.clear()
        val engine = FakeImageLoaderEngine.Builder().apply {
            played.forEachIndexed { i, (_, _, color) ->
                intercept({ it is String && it.startsWith("https://img.test/h$i") }, BitmapDrawable(context.resources, cover(color)).asImage())
            }
        }.build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(context).components { add(engine) }.coroutineContext(Dispatchers.Unconfined).build())
        val now = System.currentTimeMillis()
        History.addImported(played.mapIndexed { i, (title, artist, _) ->
            PlayRecord("hubsong000$i", title, artist, "https://img.test/h$i", playedAt = now - i * 600_000L, listenedMs = 180_000)
        })
        played.take(3).reversed().forEachIndexed { i, (title, artist, _) ->
            LibraryStore.setLiked(Song("hubsong000${2 - i}", title, artist, "https://img.test/h${2 - i}"), true)
        }
        AppSettings.clearRecentSearches()
        listOf("late night drive", "mira vale", "lo-fi piano").reversed().forEach(AppSettings::addRecentSearch)
        File(context.cacheDir, "widget-cover.jpg").outputStream().use { cover(0xFF5B6BFF.toInt()).compress(Bitmap.CompressFormat.JPEG, 92, it) }
        context.getSharedPreferences("widget", 0).edit().clear().putString("id", "hubsong0000")
            .putString("title", "Afterlight").putString("artist", "Sela").putString("thumb", "https://img.test/h0")
            .putString("cover-thumbnail", "https://img.test/h0").commit()
    }

    @Test fun eachTab() {
        val headings = listOf(R.string.widget_hub_recent, R.string.widget_hub_search, R.string.widget_hub_liked, R.string.widget_hub_for_you)
        val names = listOf("home", "search", "library", "radio")
        val manager = AppWidgetManager.getInstance(context)
        val shadow = shadowOf(manager)
        val id = shadow.createWidget(HubWidget::class.java, R.layout.widget_hub)
        HubWidget().onUpdate(context, manager, intArrayOf(id))
        HubWidgets.rememberTop("mira vale", Song("hubsong0002", "Slow Tide", "Mira Vale", "https://img.test/h2"))
        for (tab in 0..3) {
            // A tap on the tab: the broadcast its PendingIntent sends.
            HubWidget().onReceive(context, Intent(context, HubWidget::class.java).setAction(HubWidgets.ACTION_TAB).putExtra(HubWidgets.EXTRA_TAB, tab))
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val view = shadow.getViewFor(id)
            assertEquals(context.getString(headings[tab]), view.findViewById<TextView>(R.id.widget_hub_heading).text.toString())
            save("widget-hub-${names[tab]}", view, 330, 380)
        }
        val view = shadow.getViewFor(id)
        assertEquals(context.getString(R.string.widget_hub_artist_radio, "Sela"), view.findViewById<TextView>(R.id.widget_row_0_title).text.toString())
        // Sela played twice: one station for them.
        assertEquals(context.getString(R.string.widget_hub_artist_radio, "June Arden"), view.findViewById<TextView>(R.id.widget_row_3_title).text.toString())
    }

    @Test fun rowsForEachTab() {
        assertEquals(listOf("Afterlight", "Paper Moons", "Slow Tide", "Northern Line"), HubWidgets.rows(context, HubWidgets.Tab.HOME).map { it.title })
        assertEquals(listOf("late night drive", "mira vale", "lo-fi piano"), HubWidgets.rows(context, HubWidgets.Tab.SEARCH).map { it.title })
        val library = HubWidgets.rows(context, HubWidgets.Tab.LIBRARY)
        assertEquals(context.getString(R.string.widget_hub_shuffle_liked), library.first().title)
        assertEquals(4, library.size)
        // Rows play from the widget: songs and Shuffle liked go to the player service, not the app.
        assertEquals("hubsong0000", (HubWidgets.rows(context, HubWidgets.Tab.HOME).first().tap as HubWidgets.Tap.Songs).songs.single().videoId)
        assertEquals(HubWidgets.Tap.ShuffleLiked, library.first().tap)
        val tap = HubWidgets.pendingFor(context, 300, HubWidgets.rows(context, HubWidgets.Tab.HOME).first().tap)
        assertTrue(shadowOf(tap).isForegroundService)
        val sent = shadowOf(tap).savedIntent
        assertEquals(PlaySongs.ACTION, sent.action)
        assertEquals(PlaybackService::class.java.name, sent.component?.className)
        assertEquals(listOf("hubsong0000"), sent.getStringArrayExtra(PlaySongs.EXTRA_IDS)!!.toList())
        // A search not looked up yet opens the app to play it; one looked up plays its best match.
        assertTrue(HubWidgets.rows(context, HubWidgets.Tab.SEARCH).first().tap is HubWidgets.Tap.App)
        HubWidgets.rememberTop("late night drive", Song("hubsong0009", "Midnight Road", "Kite Lane", "https://img.test/h1"))
        val search = HubWidgets.rows(context, HubWidgets.Tab.SEARCH).first()
        assertEquals("Midnight Road · Kite Lane", search.subtitle)
        assertEquals("hubsong0009", (search.tap as HubWidgets.Tap.Songs).songs.single().videoId)
    }

    @Test fun nothingYet() {
        History.clear()
        context.getSharedPreferences("widget", 0).edit().clear().putInt("hub-tab", 0).commit()
        val manager = AppWidgetManager.getInstance(context)
        val shadow = shadowOf(manager)
        val id = shadow.createWidget(HubWidget::class.java, R.layout.widget_hub)
        HubWidget().onUpdate(context, manager, intArrayOf(id))
        val view = shadow.getViewFor(id)
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_hub_empty).visibility)
        save("widget-hub-empty", view, 330, 380)
    }

    private fun cover(color: Int): Bitmap {
        val b = Bitmap.createBitmap(288, 288, Bitmap.Config.ARGB_8888)
        Canvas(b).drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 288f, 288f, color or 0x00303030, color and 0xFF7F7F7F.toInt(), Shader.TileMode.CLAMP) })
        return b
    }

    private fun save(name: String, view: View, widthDp: Int, heightDp: Int) {
        val d = context.resources.displayMetrics.density
        val w = (widthDp * d).toInt()
        val h = (heightDp * d).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFF3B4A5E.toInt())
        view.draw(canvas)
        File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
