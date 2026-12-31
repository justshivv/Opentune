package com.opentune.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.opentune.R
import com.opentune.data.library.LibraryStore
import com.opentune.data.settings.AppSettings
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Retro TV widget, before anything has played and with a song on; saved to build/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "xxhdpi", application = Application::class)
class TvWidgetScreenshotTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Test fun nothingPlayedYet() {
        assumeIconsCanBeRead()
        LibraryStore.init(context)
        AppSettings.init(context)
        context.getSharedPreferences("widget", 0).edit().clear().commit()
        val shadow = shadowOf(AppWidgetManager.getInstance(context))
        val id = shadow.createWidget(TvWidget::class.java, R.layout.widget_tv)
        TvWidget().onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(id))
        val view = shadow.getViewFor(id)
        assertEquals(context.getString(R.string.widget_nothing_playing), view.findViewById<android.widget.TextView>(R.id.widget_title).text.toString())
        save("widget-tv-empty", view, 180, 180)
    }

    @Test fun aSongOn() {
        assumeIconsCanBeRead()
        LibraryStore.init(context)
        AppSettings.init(context)
        val thumb = "https://example.invalid/cover.jpg"
        // The cover the widget keeps for its song, as it would have saved it.
        val cover = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888)
        Canvas(cover).drawPaint(Paint().apply {
            shader = LinearGradient(0f, 0f, 384f, 384f, intArrayOf(0xFFFF7AB6.toInt(), 0xFF8E6BFF.toInt(), 0xFF2A3BB0.toInt()), null, Shader.TileMode.CLAMP)
        })
        File(context.cacheDir, "widget-cover.jpg").outputStream().use { cover.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        context.getSharedPreferences("widget", 0).edit().clear().putString("id", "aaaaaaaaaa1")
            .putString("title", "Afterlight").putString("artist", "Sela").putString("thumb", thumb)
            .putString("cover-thumbnail", thumb).commit()
        val shadow = shadowOf(AppWidgetManager.getInstance(context))
        val id = shadow.createWidget(TvWidget::class.java, R.layout.widget_tv)
        TvWidget().onUpdate(context, AppWidgetManager.getInstance(context), intArrayOf(id))
        val view = shadow.getViewFor(id)
        assertEquals("Afterlight · Sela", view.findViewById<android.widget.TextView>(R.id.widget_title).text.toString())
        assertEquals(context.getString(R.string.widget_previous), view.findViewById<View>(R.id.widget_previous).contentDescription)
        assertEquals(context.getString(R.string.widget_next), view.findViewById<View>(R.id.widget_next).contentDescription)
        save("widget-tv", view, 180, 180)
        save("widget-tv-wide", view, 260, 200)
    }

    private fun save(name: String, view: View, widthDp: Int, heightDp: Int) {
        val d = context.resources.displayMetrics.density
        val w = (widthDp * d).toInt()
        val h = (heightDp * d).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, w, h)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xFFE9E4F5.toInt())
        view.draw(canvas)
        File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
