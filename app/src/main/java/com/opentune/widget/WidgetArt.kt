package com.opentune.widget

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import com.materialkolor.hct.Hct
import com.materialkolor.quantize.QuantizerCelebi
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pictures the styled widgets need and a widget's own views can't draw: a cover with rounded
 * corners, a frosted pane, an LED strip, a record, a cassette. Each is drawn at the size it
 * shows at, so it stays sharp; the text a person reads stays in real views where it can.
 */
internal object WidgetArt {
    /** The colour a widget takes from its cover: its most telling one, or a calm violet with none. */
    fun accentOf(cover: Bitmap?): Int {
        cover ?: return FALLBACK_ACCENT
        return runCatching {
            val small = Bitmap.createScaledBitmap(cover, 48, 48, true)
            val pixels = IntArray(48 * 48)
            small.getPixels(pixels, 0, 48, 0, 0, 48, 48)
            val counts = QuantizerCelebi.quantize(pixels, 8)
            val total = counts.values.sum().toFloat().coerceAtLeast(1f)
            counts.entries.maxByOrNull { (argb, n) -> n / total * (1f + Hct.fromInt(argb).chroma.toFloat() / 20f) }?.key
        }.getOrNull() ?: FALLBACK_ACCENT
    }

    /** [argb]'s hue at a set tone and colourfulness, for a panel the text on it can count on. */
    fun tone(argb: Int, tone: Double, chroma: Double): Int {
        val hct = Hct.fromInt(argb)
        return Hct.from(hct.hue, min(hct.chroma, chroma).coerceAtLeast(if (hct.chroma < 6) 0.0 else 12.0), tone).toInt()
    }

    /** [cover] cut to a [w]×[h] rectangle (cropped to fill) with corners of [radius] px. */
    fun rounded(cover: Bitmap, w: Int, h: Int, radius: Float): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply { shader = cropShader(cover, w, h) }
        Canvas(out).drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, paint)
        return out
    }

    /**
     * A pane of frosted glass [w]×[h]: the cover blurred behind it and darkened a little so white
     * text holds on a light one, a sheen across the top, and a bright edge where light catches it.
     */
    fun frost(cover: Bitmap?, accent: Int, w: Int, h: Int, radius: Float, density: Float): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val box = RectF(0f, 0f, w.toFloat(), h.toFloat())
        val fill = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        if (cover != null) {
            // Shrunk to a few pixels and drawn back up with filtering: a soft blur for nothing.
            val tiny = Bitmap.createScaledBitmap(cover, 6, 6, true)
            fill.shader = cropShader(tiny, w, h)
        } else {
            fill.shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), tone(accent, 55.0, 40.0), tone(accent, 30.0, 40.0), Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(box, radius, radius, fill)
        // A veil: darker toward the bottom, where the controls sit.
        c.drawRoundRect(box, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0x33000000, 0x73000000, Shader.TileMode.CLAMP)
        })
        // The sheen: light falling across the upper left.
        c.drawRoundRect(box, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, w * 0.7f, h.toFloat(), intArrayOf(0x40FFFFFF, 0x10FFFFFF, 0x00FFFFFF), floatArrayOf(0f, 0.45f, 1f), Shader.TileMode.CLAMP)
        })
        // The edge: bright at the top, fading round the sides.
        val edge = 1.2f * density
        c.drawRoundRect(RectF(edge / 2, edge / 2, w - edge / 2, h - edge / 2), radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = edge
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(), intArrayOf(0xB3FFFFFF.toInt(), 0x33FFFFFF, 0x59FFFFFF), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
        })
        return out
    }

    /**
     * A light card [w]×[h] washed with [accent]: pale at the top, a little deeper toward the
     * bottom, with a soft glow of the colour in the upper corner. Dark text reads on all of it.
     */
    fun wash(accent: Int, w: Int, h: Int, radius: Float): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val box = RectF(0f, 0f, w.toFloat(), h.toFloat())
        c.drawRoundRect(box, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, 0f, h.toFloat(), tone(accent, 94.0, 18.0), tone(accent, 84.0, 30.0), Shader.TileMode.CLAMP)
        })
        val glow = tone(accent, 82.0, 48.0)
        c.drawRoundRect(box, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(w * 0.95f, h * 0.02f, max(w, h) * 0.75f, intArrayOf(glow and 0x00FFFFFF or (0x8C shl 24), glow and 0x00FFFFFF), null, Shader.TileMode.CLAMP)
        })
        return out
    }

    /**
     * [text] as an LED dot-matrix strip [cols] dots wide: lit dots in [lit], the rest faintly
     * there, as on a real display. Text longer than the strip is cut with an ellipsis.
     */
    fun dotMatrix(text: String, cols: Int, lit: Int, dotPx: Float): Bitmap {
        val rows = 9
        // The words drawn tiny, without smoothing, so each pixel is one dot.
        val glyphs = Paint().apply {
            isAntiAlias = false
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = 9.6f
            color = Color.WHITE
        }
        var shown = text
        while (shown.length > 1 && glyphs.measureText(shown) > cols - 1) shown = shown.dropLast(2) + "…"
        val mask = Bitmap.createBitmap(cols, rows, Bitmap.Config.ARGB_8888)
        val m = Canvas(mask)
        m.drawText(shown, 1f, rows - 1.6f, glyphs)
        val pitch = dotPx * 1.45f
        val out = Bitmap.createBitmap((cols * pitch).roundToInt(), (rows * pitch).roundToInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val on = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = lit }
        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = lit; alpha = 70; maskFilter = BlurMaskFilter(dotPx * 0.9f, BlurMaskFilter.Blur.NORMAL) }
        val off = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x1FFFFFFF }
        for (y in 0 until rows) for (x in 0 until cols) {
            val cx = x * pitch + pitch / 2
            val cy = y * pitch + pitch / 2
            if (Color.alpha(mask.getPixel(x, y)) > 110) {
                c.drawCircle(cx, cy, dotPx * 0.85f, glow)
                c.drawCircle(cx, cy, dotPx / 2, on)
            } else c.drawCircle(cx, cy, dotPx / 2, off)
        }
        return out
    }

    /** A record [px] across: grooves catching the light, and the cover as its centre label. */
    fun record(cover: Bitmap?, accent: Int, px: Int): Bitmap {
        val out = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val r = px / 2f
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = RadialGradient(r, r, r, intArrayOf(0xFF1C1C1F.toInt(), 0xFF0B0B0C.toInt()), null, Shader.TileMode.CLAMP)
        c.drawCircle(r, r, r, paint)
        paint.shader = null
        // The grooves: fine rings, a little lighter and darker in turn.
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = max(1f, px / 260f)
        var g = r * 0.97f
        var i = 0
        while (g > r * 0.4f) {
            paint.color = if (i++ % 2 == 0) 0x24FFFFFF else 0x30000000
            c.drawCircle(r, r, g, paint)
            g -= px / 70f
        }
        // Two bands of light across the grooves, as a lamp makes on a turning record.
        paint.style = Paint.Style.FILL
        paint.shader = android.graphics.SweepGradient(r, r,
            intArrayOf(0x00FFFFFF, 0x2EFFFFFF, 0x00FFFFFF, 0x00FFFFFF, 0x2EFFFFFF, 0x00FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.08f, 0.16f, 0.5f, 0.58f, 0.66f, 1f))
        c.drawCircle(r, r, r * 0.97f, paint)
        paint.shader = null
        // The label.
        val label = r * 0.36f
        if (cover != null) {
            val circle = Bitmap.createBitmap((label * 2).toInt(), (label * 2).toInt(), Bitmap.Config.ARGB_8888)
            Canvas(circle).drawCircle(label, label, label, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                shader = cropShader(cover, circle.width, circle.height)
            })
            c.drawBitmap(circle, r - label, r - label, null)
        } else {
            paint.color = accent
            c.drawCircle(r, r, label, paint)
        }
        paint.color = 0xFF0B0B0C.toInt()
        c.drawCircle(r, r, max(2f, px / 60f), paint)
        return out
    }

    /**
     * A cassette [w]×[h]: a dark shell with screws, a label in the cover's colour printed with the
     * song, the artist and what's up next, the cover in its corner, and the window with its two
     * reels. The middle shows whether it's playing.
     */
    fun cassette(
        cover: Bitmap?,
        accent: Int,
        title: String,
        artist: String,
        upNext: List<String>,
        playing: Boolean,
        w: Int,
        h: Int,
        density: Float,
    ): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        val u = min(w / 360f, h / 228f) // one unit of a cassette drawn 360×228
        val ox = (w - 360 * u) / 2
        val oy = (h - 228 * u) / 2
        fun r(l: Float, t: Float, rr: Float, b: Float) = RectF(ox + l * u, oy + t * u, ox + rr * u, oy + b * u)

        // The shell.
        p.shader = LinearGradient(0f, oy, 0f, oy + 228 * u, 0xFF2B2B2E.toInt(), 0xFF161618.toInt(), Shader.TileMode.CLAMP)
        c.drawRoundRect(r(0f, 0f, 360f, 228f), 14 * u, 14 * u, p)
        p.shader = null
        p.style = Paint.Style.STROKE
        p.strokeWidth = 1.2f * u
        p.color = 0x33FFFFFF
        c.drawRoundRect(r(1f, 1f, 359f, 227f), 13 * u, 13 * u, p)
        p.style = Paint.Style.FILL
        // The screws in the corners.
        for ((x, y) in listOf(14f to 14f, 346f to 14f, 14f to 214f, 346f to 214f)) {
            p.color = 0xFF55565B.toInt(); c.drawCircle(ox + x * u, oy + y * u, 6 * u, p)
            p.color = 0xFF222225.toInt(); p.strokeWidth = 1.6f * u
            c.drawLine(ox + (x - 4) * u, oy + y * u, ox + (x + 4) * u, oy + y * u, p)
            c.drawLine(ox + x * u, oy + (y - 4) * u, ox + x * u, oy + (y + 4) * u, p)
        }
        // The label.
        val labelBox = r(22f, 18f, 338f, 168f)
        val labelColor = tone(accent, 42.0, 48.0)
        p.color = labelColor
        c.drawRoundRect(labelBox, 8 * u, 8 * u, p)
        val ink = tone(accent, 92.0, 30.0)
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD) }
        // The title, as big as fits.
        text.textSize = 26 * u
        text.textAlign = Paint.Align.CENTER
        // A long title is set smaller before it's cut.
        while (text.textSize > 17 * u && text.measureText(title.uppercase()) > 196 * u) text.textSize -= 1 * u
        val titleText = fit(title.uppercase(), text, 196 * u)
        c.drawText(titleText, ox + 180 * u, oy + 48 * u, text)
        text.textSize = 13 * u
        c.drawText(fit(artist.uppercase(), text, 196 * u), ox + 180 * u, oy + 66 * u, text)
        // Up next, down the left.
        text.textAlign = Paint.Align.LEFT
        text.textSize = 9.5f * u
        text.typeface = Typeface.create("sans-serif-condensed", Typeface.NORMAL)
        upNext.take(4).forEachIndexed { i, line -> c.drawText(fit(line.uppercase(), text, 64 * u), ox + 32 * u, oy + (36 + i * 12.5f) * u, text) }
        // The side, down the right, with the cover beside it.
        text.typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        text.textSize = 11 * u
        text.textAlign = Paint.Align.RIGHT
        c.drawText("SIDE A", ox + 328 * u, oy + 36 * u, text)
        cover?.let {
            val box = r(286f, 42f, 328f, 84f)
            c.drawBitmap(rounded(it, box.width().toInt().coerceAtLeast(1), box.height().toInt().coerceAtLeast(1), 4 * u), box.left, box.top, null)
        }
        // The window, with its reels.
        val window = r(90f, 86f, 270f, 150f)
        p.color = 0xFF121214.toInt()
        c.drawRoundRect(window, 30 * u, 30 * u, p)
        val reel = 22f
        for (x in listOf(124f, 236f)) {
            val cx = ox + x * u
            val cy = oy + 118 * u
            // The wound tape: more on the left reel early in the song would be truer, but both
            // look full enough at a glance.
            p.color = 0xFF3A2A22.toInt(); c.drawCircle(cx, cy, (reel + 4) * u, p)
            p.color = 0xFFEDEDED.toInt(); c.drawCircle(cx, cy, reel * 0.62f * u, p)
            p.color = 0xFF121214.toInt(); c.drawCircle(cx, cy, reel * 0.32f * u, p)
            p.color = 0xFFEDEDED.toInt()
            for (k in 0 until 6) {
                val a = Math.toRadians(k * 60.0)
                c.drawCircle(cx + (reel * 0.24f * u * Math.cos(a)).toFloat(), cy + (reel * 0.24f * u * Math.sin(a)).toFloat(), 2.2f * u, p)
            }
        }
        // Between the reels, the tape and whether it's running.
        p.color = 0xFF3A2A22.toInt()
        c.drawRect(r(146f, 132f, 214f, 136f), p)
        text.textAlign = Paint.Align.CENTER
        text.textSize = 10 * u
        text.color = if (playing) 0xFFFF5A4F.toInt() else 0xB3FFFFFF.toInt()
        c.drawText(if (playing) "● PLAY" else "❚❚ PAUSE", ox + 180 * u, oy + 116 * u, text)
        // The bottom of the shell, where the tape shows.
        val bottom = Path().apply {
            moveTo(ox + 70 * u, oy + 228 * u)
            lineTo(ox + 84 * u, oy + 182 * u)
            lineTo(ox + 276 * u, oy + 182 * u)
            lineTo(ox + 290 * u, oy + 228 * u)
            close()
        }
        p.color = 0xFF202023.toInt()
        c.drawPath(bottom, p)
        p.color = 0xFF0A0A0B.toInt()
        for (x in listOf(120f, 180f, 240f)) c.drawCircle(ox + x * u, oy + 206 * u, 5 * u, p)
        for (x in listOf(150f, 210f)) c.drawRoundRect(r(x - 5, 196f, x + 5, 214f), 3 * u, 3 * u, p)
        return out
    }

    /** [s], cut with an ellipsis until it fits [width] in [paint]. */
    private fun fit(s: String, paint: Paint, width: Float): String {
        if (paint.measureText(s) <= width) return s
        var t = s
        while (t.length > 1 && paint.measureText("$t…") > width) t = t.dropLast(1)
        return "$t…"
    }

    /** A shader drawing [bitmap] cropped to fill a [w]×[h] box. */
    private fun cropShader(bitmap: Bitmap, w: Int, h: Int): BitmapShader {
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val scale = max(w / bitmap.width.toFloat(), h / bitmap.height.toFloat())
        shader.setLocalMatrix(Matrix().apply {
            setScale(scale, scale)
            postTranslate((w - bitmap.width * scale) / 2, (h - bitmap.height * scale) / 2)
        })
        return shader
    }

    private const val FALLBACK_ACCENT = 0xFF8E7CF0.toInt()
}
