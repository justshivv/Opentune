package com.opentune.widget

import android.app.Activity
import android.app.Dialog
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.view.View
import android.view.WindowManager
import android.widget.RemoteViews
import com.opentune.MainActivity
import com.opentune.R

/**
 * Ways to name a song from outside the app: a home-screen widget, a Quick Settings tile and
 * the icon's shortcut. Where NepTune may display over other apps ([RecognizeOverlay.usable]),
 * each listens in a small card over the app on screen, which keeps playing; otherwise each
 * opens NepTune listening, as it always did (and where the microphone permission is still to
 * be asked for, which only the app can do).
 */
object RecognizeLaunch {
    const val ACTION = "com.opentune.action.RECOGNIZE"

    /** Set by the card's Open: the app's page shows the song found rather than listening again. */
    @Volatile internal var showFound = false

    /** Whether [showFound] was set, clearing it. */
    fun takeShowFound(): Boolean = showFound.also { showFound = false }

    fun intent(context: Context): Intent = Intent(context, MainActivity::class.java)
        .setAction(ACTION)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    fun pending(context: Context): PendingIntent =
        PendingIntent.getActivity(context, ACTION.hashCode(), intent(context), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

    /** From a tap outside the app: listens in the card when it can, else opens the app listening. */
    internal fun fromOutside(context: Context) {
        if (RecognizeOverlay.usable(context) && RecognizeOverlay.show(context)) return
        runCatching { context.startActivity(intent(context)) }
    }
}

/**
 * "Name that song" on the home screen. Its tap is fixed when the widget is drawn: with the card
 * usable, a broadcast here, which puts the card up (and opens the app after all, should the card
 * have stopped being allowed since); otherwise the app's page, opened directly as before. It's
 * drawn again when that may have changed: the app starting, the recogniser page shown, the
 * setting changed.
 */
class RecognizeWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_recognize).apply {
            setOnClickPendingIntent(R.id.recognize_root, tap(context))
        }
        ids.forEach { manager.updateAppWidget(it, views) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_TAP) {
            RecognizeLaunch.fromOutside(context)
            return
        }
        super.onReceive(context, intent)
    }

    companion object {
        internal const val ACTION_TAP = "com.opentune.action.RECOGNIZE_WIDGET_TAP"

        /** What a tap on the widget sends, as things stand. */
        internal fun tap(context: Context): PendingIntent =
            if (RecognizeOverlay.usable(context)) {
                PendingIntent.getBroadcast(
                    context, ACTION_TAP.hashCode(),
                    Intent(context, RecognizeWidget::class.java).setAction(ACTION_TAP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            } else {
                RecognizeLaunch.pending(context)
            }

        /** Draws the widgets again, so their tap follows the permission and the setting. */
        fun refresh(context: Context) {
            runCatching {
                val manager = AppWidgetManager.getInstance(context) ?: return
                val ids = manager.getAppWidgetIds(ComponentName(context, RecognizeWidget::class.java))
                if (ids.isNotEmpty()) RecognizeWidget().onUpdate(context, manager, ids)
            }
        }
    }
}

/** "Name that song" in Quick Settings. */
class RecognizeTileService : TileService() {
    override fun onClick() {
        super.onClick()
        // Over the lock screen the card can't show: the app opens, after unlocking, as before.
        if (!isLocked && RecognizeOverlay.usable(this) && RecognizeOverlay.show(this)) {
            collapse()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startActivityAndCollapse(RecognizeLaunch.pending(this))
        } else {
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(RecognizeLaunch.intent(this))
        }
    }

    /**
     * Closes the Quick Settings panel, which would otherwise hide the card. A tile has no way to
     * do that but showing a dialog; this one is empty, can't be seen or touched, and goes at once.
     */
    private fun collapse() {
        runCatching {
            val dialog = Dialog(this, android.R.style.Theme_Translucent_NoTitleBar)
            dialog.setContentView(View(this))
            dialog.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setDimAmount(0f)
                addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
                setLayout(1, 1)
            }
            showDialog(dialog)
            Handler(Looper.getMainLooper()).postDelayed({ runCatching { dialog.dismiss() } }, COLLAPSE_DIALOG_MS)
        }
    }

    private companion object {
        const val COLLAPSE_DIALOG_MS = 400L
    }
}

/**
 * The icon's "Recognize" shortcut. A launcher can only start an activity, so this one shows
 * nothing: it puts the card up and is gone, or hands over to the app's page when the card can't
 * be used.
 */
class RecognizeShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RecognizeLaunch.fromOutside(this)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}
