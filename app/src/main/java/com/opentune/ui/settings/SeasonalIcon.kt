package com.opentune.ui.settings

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.opentune.data.Season
import com.opentune.data.settings.AppSettings
import com.opentune.playback.AppOnScreen
import com.opentune.ui.components.SeasonNow

/**
 * The launcher icon through the year (Settings › Icon follows the season): snowflakes in winter,
 * flames the rest of it. Only for someone on Classic or on one of the two already; an icon picked
 * by hand stays. It changes a moment after the app leaves the screen, with no music playing, and
 * only when the season asks for the other one: a launcher may redraw, or lose the icon from the
 * home screen, each time.
 */
internal object SeasonalIcon {
    private val ITS_OWN = setOf(AppIcon.Classic, AppIcon.Snow, AppIcon.Fire)
    private val main = Handler(Looper.getMainLooper())

    fun of(season: Season): AppIcon = if (season == Season.WINTER) AppIcon.Snow else AppIcon.Fire

    /** Whether the icon follows the season: asked for ([on]), and [current] is none picked by hand. */
    fun follows(on: Boolean, current: AppIcon): Boolean = on && current in ITS_OWN

    /** The icon to change to in [season], or null to leave [current] as it is. */
    fun due(on: Boolean, current: AppIcon, season: Season?): AppIcon? =
        if (season == null || !follows(on, current)) null else of(season).takeIf { it != current }

    /** The app left the screen: the icon changes if the season has, and the app is still away and quiet then. */
    fun leftScreen(context: Context) {
        val app = context.applicationContext
        main.removeCallbacksAndMessages(null)
        main.postDelayed({
            if (AppOnScreen.shown.value || AppOnScreen.songOn || !AppSettings.ui.value.seasonalIcon) return@postDelayed
            // The package service answers late on a busy phone.
            Thread({
                runCatching { due(true, AppIcon.selected(app), SeasonNow.today())?.let { selectAppIcon(app, it) } }
            }, "seasonal-icon").apply { isDaemon = true }.start()
        }, AFTER_MS)
    }

    private const val AFTER_MS = 4_000L
}
