package com.opentune.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.opentune.R
import com.opentune.data.library.LibraryStore
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.LyricWord
import com.opentune.lyrics.LyricsNow
import com.opentune.data.settings.AppSettings
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The styled widgets, before anything has played and with a song on; saved to build/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "xxhdpi", application = Application::class)
class StyledWidgetsScreenshotTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    private class Case(val name: String, val provider: Class<out NowPlayingWidget>, val layout: Int, val widthDp: Int, val heightDp: Int)

    private val cases = listOf(
        Case("frost", FrostWidget::class.java, R.layout.widget_frost, 320, 170),
        Case("glass", GlassWidget::class.java, R.layout.widget_glass, 320, 170),
        Case("nightstand", NightstandWidget::class.java, R.layout.widget_nightstand, 170, 300),
        Case("marquee", MarqueeWidget::class.java, R.layout.widget_marquee, 330, 190),
        Case("cassette", CassetteWidget::class.java, R.layout.widget_cassette, 320, 200),
        Case("pocket", PocketWidget::class.java, R.layout.widget_pocket, 330, 170),
    )

    @Before fun setUp() {
        LibraryStore.init(context)
        AppSettings.init(context)
    }

    @Test fun nothingPlayedYet() {
        assumeIconsCanBeRead()
        context.getSharedPreferences("widget", 0).edit().clear().commit()
        for (case in cases) {
            val view = place(case)
            view.findViewById<TextView>(R.id.widget_title)?.let {
                assertEquals(context.getString(R.string.widget_nothing_playing), it.text.toString())
            }
            save("widget-${case.name}-empty", view, case.widthDp, case.heightDp)
        }
    }

    @Test fun aSongOn() {
        assumeIconsCanBeRead()
        songOn(warm = false)
        for (case in cases) {
            val view = place(case)
            assertEquals(context.getString(R.string.widget_play), view.findViewById<View>(R.id.widget_play).contentDescription)
            if (case.provider != MarqueeWidget::class.java) assertNotNull(view.findViewById<View>(R.id.widget_next))
            view.findViewById<TextView>(R.id.widget_title)?.let { assertEquals("Afterlight", it.text.toString()) }
            view.findViewById<TextView>(R.id.widget_total)?.let { assertEquals("3:48", it.text.toString()) }
            save("widget-${case.name}", view, case.widthDp, case.heightDp)
        }
    }

    @Test fun aWarmCover() {
        assumeIconsCanBeRead()
        songOn(warm = true)
        for (case in cases) save("widget-${case.name}-warm", place(case), case.widthDp, case.heightDp)
    }

    @Test fun pocketShowsLyrics() {
        assumeIconsCanBeRead()
        // Off by default, and the Pocket player shows lyrics all the same.
        AppSettings.updateLyrics { it.copy(onWidgets = false) }
        songOn(warm = false)
        val pocket = cases.single { it.provider == PocketWidget::class.java }
        NowPlayingWidget.showLyrics(context, LyricsNow("aaaaaaaaaa1", line("We hung the lanterns on the line"), line("And waited for the light to go")))
        val view = place(pocket)
        assertTrue(WidgetLyrics.wanted(context, playing = true))
        assertEquals(View.VISIBLE, view.findViewById<View>(R.id.widget_lyric_now).visibility)
        assertEquals("We hung the lanterns on the line", view.findViewById<TextView>(R.id.widget_lyric_now).text.toString())
        assertEquals("And waited for the light to go", view.findViewById<TextView>(R.id.widget_lyric_next).text.toString())
        save("widget-pocket-lyrics", view, pocket.widthDp, pocket.heightDp)
        NowPlayingWidget.showLyrics(context, null)
    }

    private fun line(text: String) = LyricLine(0, 1_000, text, listOf(LyricWord(text, 0, 1_000)), wordSynced = true)

    private fun place(case: Case): View {
        val manager = AppWidgetManager.getInstance(context)
        val shadow = shadowOf(manager)
        val id = shadow.createWidget(case.provider, case.layout)
        case.provider.getDeclaredConstructor().newInstance().onUpdate(context, manager, intArrayOf(id))
        return shadow.getViewFor(id)
    }

    /** A song saved as the widget keeps it: 1:12 into 3:48, paused, with three songs up next. */
    private fun songOn(warm: Boolean) {
        val thumb = "https://example.invalid/cover-$warm.jpg"
        val cover = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888)
        val c = Canvas(cover)
        if (warm) {
            c.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 0f, 384f, intArrayOf(0xFFF6C36B.toInt(), 0xFFE0703A.toInt(), 0xFF7A2E2A.toInt()), null, Shader.TileMode.CLAMP) })
            c.drawCircle(250f, 150f, 70f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFF1CF.toInt() })
        } else {
            c.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 384f, 384f, intArrayOf(0xFF7AD3FF.toInt(), 0xFF5B6BFF.toInt(), 0xFF22195E.toInt()), null, Shader.TileMode.CLAMP) })
            c.drawCircle(120f, 260f, 150f, Paint(Paint.ANTI_ALIAS_FLAG).apply { shader = RadialGradient(120f, 260f, 150f, 0xCCFF8AD8.toInt(), 0x00FF8AD8, Shader.TileMode.CLAMP) })
        }
        File(context.cacheDir, "widget-cover.jpg").outputStream().use { cover.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        context.getSharedPreferences("widget", 0).edit().clear().putString("id", "aaaaaaaaaa1")
            .putString("title", "Afterlight").putString("artist", "Sela").putString("thumb", thumb)
            .putString("cover-thumbnail", thumb).putLong("position", 72_000).putLong("duration", 228_000)
            .putString("up-next", "Paper Moons\nSlow Tide\nNorthern Line").commit()
    }

    private fun save(name: String, view: View, widthDp: Int, heightDp: Int) {
        val d = context.resources.displayMetrics.density
        val w = (widthDp * d).toInt()
        val h = (heightDp * d).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        // A wallpaper of sorts, with a shape on it, so a widget you can see through shows it.
        canvas.drawPaint(Paint().apply { shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0xFF9B1C24.toInt(), 0xFF2A0D12.toInt(), Shader.TileMode.CLAMP) })
        canvas.drawCircle(w * 0.7f, h * 0.55f, h * 0.38f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF14080A.toInt() })
        view.draw(canvas)
        File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
