package com.opentune.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.widget.RemoteViews
import com.opentune.R
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Frosted glass over the cover's colours: the song, its time and the controls. */
class FrostWidget : NowPlayingWidget()

/** A pane of glass over the wallpaper, with a thick bright edge, the song, its time and the controls. */
class GlassWidget : NowPlayingWidget()

/** The cover large, over a panel in its colour with the time and controls. */
class NightstandWidget : NowPlayingWidget()

/** An LED strip with the song's name, a record with the cover on it, and the time large. */
class MarqueeWidget : NowPlayingWidget()

/** The song on a cassette's label, with what's up next. */
class CassetteWidget : NowPlayingWidget()

/** A small pocket player: a screen with the song, and a round pad of controls. */
class PocketWidget : NowPlayingWidget()

/**
 * The styled widgets. They share [NowPlayingWidget]'s song, cover and buttons; each draws what
 * its views can't (glass, an LED strip, a record, a tape) with [WidgetArt], at the size it is
 * placed at. The time runs on its own in Chronometers; the bar under it moves every few seconds
 * while a song plays, and jumps when the player seeks.
 */
internal object StyledWidgets {
    private class Design(val provider: Class<out NowPlayingWidget>, val layout: Int, val widthDp: Int, val heightDp: Int, val hasBar: Boolean)

    private val designs = listOf(
        Design(FrostWidget::class.java, R.layout.widget_frost, 320, 170, hasBar = true),
        Design(GlassWidget::class.java, R.layout.widget_glass, 320, 170, hasBar = true),
        Design(NightstandWidget::class.java, R.layout.widget_nightstand, 170, 300, hasBar = true),
        Design(MarqueeWidget::class.java, R.layout.widget_marquee, 330, 190, hasBar = true),
        Design(CassetteWidget::class.java, R.layout.widget_cassette, 320, 200, hasBar = false),
        Design(PocketWidget::class.java, R.layout.widget_pocket, 330, 170, hasBar = true),
    )

    val providers: List<Class<out NowPlayingWidget>> = designs.map { it.provider }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ticker: Job? = null
    private var accent: Pair<Bitmap?, Int>? = null

    fun render(context: Context, manager: AppWidgetManager, state: NowPlayingWidget.State, cover: Bitmap?, empty: Boolean, only: Class<out NowPlayingWidget>?) {
        val now = SystemClock.elapsedRealtime()
        var anyBar = false
        for (design in designs) {
            if (only != null && only != design.provider) continue
            val ids = manager.getAppWidgetIds(ComponentName(context, design.provider))
            if (ids.isEmpty()) continue
            anyBar = anyBar || design.hasBar
            for (id in ids) {
                val options = manager.getAppWidgetOptions(id)
                val w = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0).takeIf { it > 0 } ?: design.widthDp
                val h = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0).takeIf { it > 0 } ?: design.heightDp
                manager.updateAppWidget(id, views(context, design, state, cover, empty, w, h, now))
            }
        }
        if (only == null) keepTicking(context, state, anyBar)
    }

    private fun views(context: Context, design: Design, state: NowPlayingWidget.State, cover: Bitmap?, empty: Boolean, wDp: Int, hDp: Int, now: Long): RemoteViews {
        val views = RemoteViews(context.packageName, design.layout)
        val d = min(context.resources.displayMetrics.density, MAX_SCALE)
        fun px(dp: Number) = (dp.toFloat() * d).roundToInt().coerceAtLeast(1)
        val color = accentOf(cover)
        common(views, context, state, empty)
        when (design.provider) {
            FrostWidget::class.java -> {
                views.setImageViewBitmap(R.id.widget_backdrop, WidgetArt.frost(cover, color, px(wDp), px(hDp), 26 * d, d))
                cover(views, cover, px(58), px(14))
                clock(views, state, now, remaining = true)
            }
            GlassWidget::class.java -> {
                views.setImageViewBitmap(R.id.widget_backdrop, WidgetArt.glass(color, px(wDp), px(hDp), 28 * d, d, lightWallpaper(context)))
                if (cover != null) views.setImageViewBitmap(R.id.widget_cover, WidgetArt.glassTile(cover, px(58), 15 * d, d))
                else views.setImageViewResource(R.id.widget_cover, R.drawable.ic_widget_cover)
                clock(views, state, now, remaining = true)
            }
            NightstandWidget::class.java -> {
                val side = px(min(wDp, hDp) - 4)
                if (cover != null) views.setImageViewBitmap(R.id.widget_cover, WidgetArt.rounded(cover, side, side, 22 * d))
                views.setInt(R.id.widget_panel, "setColorFilter", WidgetArt.tone(color, 22.0, 26.0))
                views.setInt(R.id.widget_panel, "setImageAlpha", 0xEB)
                clock(views, state, now, remaining = true)
            }
            MarqueeWidget::class.java -> {
                val line = if (empty) context.getString(R.string.widget_nothing_playing) else listOf(state.title, state.artist).filter { it.isNotBlank() }.joinToString("  ·  ")
                val cols = ((wDp - 28) / LED_PITCH_DP).toInt().coerceIn(24, 140)
                views.setImageViewBitmap(R.id.widget_marquee, WidgetArt.dotMatrix(line.uppercase(), cols, WidgetArt.tone(color, 80.0, 70.0), LED_PITCH_DP / 1.45f * d))
                views.setImageViewBitmap(R.id.widget_record, WidgetArt.record(cover, color, px(min(wDp * 0.4f, hDp * 0.72f))))
                views.setInt(R.id.widget_panel, "setColorFilter", WidgetArt.tone(color, 82.0, 36.0))
                cover(views, cover, px(34), px(8))
                clock(views, state, now, remaining = false)
            }
            CassetteWidget::class.java -> {
                val title = if (empty) context.getString(R.string.widget_nothing_playing) else state.title
                views.setImageViewBitmap(R.id.widget_tape, WidgetArt.cassette(cover, color, title, state.artist, state.upNext, state.playing, px(wDp), px(hDp), d))
                views.setContentDescription(R.id.widget_tape, if (empty || state.artist.isBlank()) title else "$title · ${state.artist}")
            }
            PocketWidget::class.java -> {
                cover(views, cover, px(80), px(6))
                NowPlayingWidget.applyLyrics(views, state, titleLines = POCKET_TITLE_LINES, always = true)
                // A shell in a pale shade of the cover's colour, as players came in colours.
                views.setInt(R.id.widget_body, "setColorFilter", WidgetArt.tone(color, 90.0, 16.0))
                clock(views, state, now, remaining = false)
                views.setOnClickPendingIntent(R.id.widget_open, NowPlayingWidget.openApp(context))
                views.setOnClickPendingIntent(R.id.widget_center, playPause(context, state))
                views.setContentDescription(R.id.widget_center, context.getString(if (state.playing) R.string.widget_pause else R.string.widget_play))
            }
        }
        return views
    }

    /** What every design has: the song, play or pause, previous and next, the heart, and a tap to open. */
    private fun common(views: RemoteViews, context: Context, state: NowPlayingWidget.State, empty: Boolean) {
        views.setTextViewText(R.id.widget_title, if (empty) context.getString(R.string.widget_nothing_playing) else state.title)
        views.setTextViewText(R.id.widget_artist, if (empty) context.getString(R.string.widget_open) else state.artist)
        // The cassette's keys are its own picture, with nothing drawn over them.
        if (views.layoutId != R.layout.widget_cassette) {
            views.setImageViewResource(R.id.widget_play, if (state.playing) R.drawable.ic_widget_pause else R.drawable.ic_widget_play)
        }
        views.setContentDescription(R.id.widget_play, context.getString(if (state.playing) R.string.widget_pause else R.string.widget_play))
        views.setImageViewResource(R.id.widget_like, if (state.liked) R.drawable.ic_widget_heart_filled else R.drawable.ic_widget_heart)
        views.setContentDescription(R.id.widget_like, context.getString(if (state.liked) R.string.widget_unlike else R.string.widget_like))
        views.setViewVisibility(R.id.widget_like, if (empty) View.INVISIBLE else View.VISIBLE)
        views.setOnClickPendingIntent(R.id.widget_root, NowPlayingWidget.openApp(context))
        views.setOnClickPendingIntent(R.id.widget_open, NowPlayingWidget.openApp(context))
        views.setOnClickPendingIntent(R.id.widget_play, playPause(context, state))
        views.setOnClickPendingIntent(R.id.widget_previous, NowPlayingWidget.mediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS))
        views.setOnClickPendingIntent(R.id.widget_next, NowPlayingWidget.mediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT))
        views.setOnClickPendingIntent(R.id.widget_like, NowPlayingWidget.likeIntent(context))
    }

    /**
     * Whether the home screen's wallpaper is light (Android says so without any permission), so
     * the Glass widget dims its pane enough for white text. Asked at most once a minute.
     */
    private fun lightWallpaper(context: Context): Boolean {
        val now = SystemClock.elapsedRealtime()
        wallpaperLight?.let { (at, light) -> if (now - at < 60_000) return light }
        val light = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1 && runCatching {
            val colors = android.app.WallpaperManager.getInstance(context).getWallpaperColors(android.app.WallpaperManager.FLAG_SYSTEM)
            when {
                colors == null -> false
                // The system's own verdict, public from Android 12.
                android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S ->
                    colors.colorHints and android.app.WallpaperColors.HINT_SUPPORTS_DARK_TEXT != 0
                // Before that, judge by the wallpaper's main colour.
                else -> androidx.core.graphics.ColorUtils.calculateLuminance(colors.primaryColor.toArgb()) > 0.5
            }
        }.getOrDefault(false)
        wallpaperLight = now to light
        return light
    }

    private var wallpaperLight: Pair<Long, Boolean>? = null

    private fun playPause(context: Context, state: NowPlayingWidget.State) = if (state.playing) {
        NowPlayingWidget.mediaKey(context, KeyEvent.KEYCODE_MEDIA_PAUSE)
    } else {
        NowPlayingWidget.mediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY, foreground = true)
    }

    private fun cover(views: RemoteViews, cover: Bitmap?, side: Int, radius: Int) {
        if (cover != null) views.setImageViewBitmap(R.id.widget_cover, WidgetArt.rounded(cover, side, side, radius.toFloat()))
        else views.setImageViewResource(R.id.widget_cover, R.drawable.ic_widget_cover)
    }

    /**
     * The time gone (and left, when [remaining]), running on their own while the song plays, the
     * song's length, and the bar.
     */
    private fun clock(views: RemoteViews, state: NowPlayingWidget.State, now: Long, remaining: Boolean) {
        val at = state.positionAt(now)
        val known = state.durationMs > 0
        views.setChronometer(R.id.widget_elapsed, now - at, null, state.playing)
        if (remaining) {
            views.setViewVisibility(R.id.widget_remaining, if (known) View.VISIBLE else View.INVISIBLE)
            views.setChronometerCountDown(R.id.widget_remaining, true)
            views.setChronometer(R.id.widget_remaining, now + (state.durationMs - at).coerceAtLeast(0), "-%s", state.playing && known)
        }
        views.setTextViewText(R.id.widget_total, if (known) duration(state.durationMs) else "")
        views.setProgressBar(R.id.widget_progress, BAR_MAX, bar(state, now), false)
    }

    private fun bar(state: NowPlayingWidget.State, now: Long): Int =
        if (state.durationMs <= 0) 0 else (state.positionAt(now) * BAR_MAX / state.durationMs).toInt().coerceIn(0, BAR_MAX)

    internal fun duration(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
    }

    /** While a song plays and a widget with a bar is placed, moves the bars along every few seconds. */
    private fun keepTicking(context: Context, state: NowPlayingWidget.State, anyBar: Boolean) {
        if (!state.playing || !anyBar || state.durationMs <= 0) {
            ticker?.cancel()
            ticker = null
            return
        }
        if (ticker?.isActive == true) return
        val app = context.applicationContext
        ticker = scope.launch {
            while (isActive) {
                delay(TICK_MS)
                val shown = NowPlayingWidget.current(app)
                if (!shown.playing) break
                val manager = AppWidgetManager.getInstance(app) ?: break
                val now = SystemClock.elapsedRealtime()
                var placed = false
                for (design in designs) {
                    if (!design.hasBar) continue
                    val ids = manager.getAppWidgetIds(ComponentName(app, design.provider))
                    if (ids.isEmpty()) continue
                    placed = true
                    val views = RemoteViews(app.packageName, design.layout)
                    views.setProgressBar(R.id.widget_progress, BAR_MAX, bar(shown, now), false)
                    manager.partiallyUpdateAppWidget(ids, views)
                }
                if (!placed) break
            }
        }
    }

    private fun accentOf(cover: Bitmap?): Int {
        accent?.takeIf { it.first === cover }?.let { return it.second }
        return WidgetArt.accentOf(cover).also { accent = cover to it }
    }

    /** The Pocket player's title takes up to this many lines when no lyrics show under it. */
    const val POCKET_TITLE_LINES = 3
    private const val BAR_MAX = 1000
    private const val TICK_MS = 5_000L
    /** Pictures are drawn no finer than this many pixels a dp, to keep a widget's update small. */
    private const val MAX_SCALE = 3f
    /** The LED strip's dot spacing, in dp. */
    private const val LED_PITCH_DP = 24f / 9f
}
