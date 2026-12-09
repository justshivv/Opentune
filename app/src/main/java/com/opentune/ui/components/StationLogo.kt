package com.opentune.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import coil3.intercept.Interceptor
import coil3.request.ImageResult
import coil3.request.transformations
import coil3.size.Dimension
import coil3.size.Size
import coil3.transform.Transformation
import com.opentune.data.radio.Radio
import kotlin.math.roundToInt

/**
 * A radio station's logo as a square cover. Radio Browser only knows a
 * station's favicon, often 16 to 120 pixels and seldom square, so stretched
 * over the player it came out blurred and cut off. Instead the logo sits
 * whole in the middle of a square of its own background colour.
 */
class StationLogos : Interceptor {
    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val url = chain.request.data as? String ?: return chain.proceed()
        if (!Radio.isLogo(url)) return chain.proceed()
        val request = chain.request.newBuilder().transformations(chain.request.transformations + StationTile).build()
        return chain.withRequest(request).proceed()
    }
}

internal object StationTile : Transformation() {
    override val cacheKey = "opentune.stationTile.v1"

    /** Never drawn bigger than this; the logo itself has far fewer pixels. */
    private const val MAX_PX = 1024
    private const val FALLBACK_PX = 512

    override suspend fun transform(input: Bitmap, size: Size): Bitmap {
        val src = if (input.config == Bitmap.Config.HARDWARE) input.copy(Bitmap.Config.ARGB_8888, false) else input
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        val side = tileSide(size)
        val out = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val solid = solidCorners(px, w, h)
        canvas.drawColor(solid ?: tintOf(px))
        val (l, t, r, b) = logoBounds(w, h, side, share = if (solid != null) 0.86f else 0.62f)
        canvas.drawBitmap(src, null, RectF(l, t, r, b), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    private fun tileSide(size: Size): Int {
        val w = (size.width as? Dimension.Pixels)?.px
        val h = (size.height as? Dimension.Pixels)?.px
        return (listOfNotNull(w, h).maxOrNull() ?: FALLBACK_PX).coerceIn(48, MAX_PX)
    }

    /**
     * Where a [w]×[h] logo goes on a [side] square: whole, centred, filling
     * at most the middle part. A logo with its own background fills more of
     * the square, since that background carries on to the edges.
     */
    internal fun logoBounds(w: Int, h: Int, side: Int, share: Float): FloatArray {
        val box = side * share
        val scale = minOf(box / w, box / h)
        val dw = w * scale
        val dh = h * scale
        val l = (side - dw) / 2f
        val t = (side - dh) / 2f
        return floatArrayOf(l, t, l + dw, t + dh)
    }

    /** The logo's own background, when its four corners share one solid colour. */
    internal fun solidCorners(px: IntArray, w: Int, h: Int): Int? {
        val corners = intArrayOf(px[0], px[w - 1], px[(h - 1) * w], px[h * w - 1])
        return corners[0].takeIf { corners.all { alpha(it) > 240 } && corners.all { near(it, corners[0]) } }?.let { it or 0xFF000000.toInt() }
    }

    /**
     * The square's colour for a logo on clear: a dark tint of its colours,
     * or a light one when it's dark ink that would vanish on dark.
     */
    internal fun tintOf(px: IntArray): Int {
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0L
        var lum = 0.0
        for (c in px) {
            val a = alpha(c)
            if (a < 128) continue
            val cr = (c shr 16) and 0xFF
            val cg = (c shr 8) and 0xFF
            val cb = c and 0xFF
            r += cr; g += cg; b += cb; n++
            lum += (0.2126 * cr + 0.7152 * cg + 0.0722 * cb) / 255.0
        }
        if (n == 0L) return 0xFF202020.toInt()
        val avg = intArrayOf((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
        val darkInk = lum / n < 0.35
        // Mixed far toward near-black or near-white, keeping a hint of the logo's colour.
        val (toward, keep) = if (darkInk) 240 to 0.15f else 22 to 0.22f
        val mixed = avg.map { (it * keep + toward * (1 - keep)).roundToInt().coerceIn(0, 255) }
        return (0xFF shl 24) or (mixed[0] shl 16) or (mixed[1] shl 8) or mixed[2]
    }

    private fun alpha(c: Int) = (c ushr 24) and 0xFF

    private fun near(a: Int, b: Int): Boolean =
        listOf(16, 8, 0).all { s -> kotlin.math.abs(((a shr s) and 0xFF) - ((b shr s) and 0xFF)) <= 12 }
}
