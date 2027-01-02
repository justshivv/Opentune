package com.opentune.data.together

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.net.toUri
import com.opentune.core.R
import com.opentune.data.AppHooks
import com.opentune.data.DebugLog as Log
import com.opentune.data.releases.NewReleases
import com.opentune.i18n.Tr

/** Tells the host, away from the app, that someone waits to be let into their room; a tap opens the room. */
internal object KnockNotice {
    private const val CHANNEL = "room_requests"
    private const val ID = 7_421
    private const val TAG = "KnockNotice"

    /** False when the app may not post notifications. */
    fun show(context: Context, code: RoomCode, text: String): Boolean {
        if (!NewReleases.canNotify(context)) return false
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        if (nm.getNotificationChannel(CHANNEL) == null) {
            // High: a friend is waiting right now, with the host in another app.
            nm.createNotificationChannel(NotificationChannel(CHANNEL, Tr.t("Listen together"), NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            context, ID,
            AppHooks.openApp(context).setAction(Intent.ACTION_VIEW).setData("opentune://together/${code.raw}".toUri()),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_opentune)
            .setContentTitle(text)
            .setContentText(Tr.t("Listen together"))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return runCatching { nm.notify(ID, n) }.onFailure { Log.w(TAG, "not allowed to notify: ${it.message}") }.isSuccess
    }

    fun clear(context: Context) {
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(ID) }
    }
}
