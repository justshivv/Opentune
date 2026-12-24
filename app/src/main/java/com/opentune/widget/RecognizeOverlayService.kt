package com.opentune.widget

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.opentune.data.recognize.Recognizer
import com.opentune.i18n.Tr
import com.opentune.ui.theme.AppIcons
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * The microphone, for the card over other apps ([RecognizeOverlay]): a `microphone`
 * foreground service, running only while the card says Listening. Started by the card once
 * it is on screen (see there for why that order), it goes foreground first and only then
 * starts the recogniser; it stops the moment listening ends, however it ends. Its
 * notification is the one Android requires while the microphone is in use: "Listening for a
 * song…", with Stop.
 */
class RecognizeOverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watching: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                RecognizeOverlay.cancel()
                finish()
            }
            ACTION_LISTEN -> listen()
            else -> finish()
        }
        return START_NOT_STICKY
    }

    private fun listen() {
        val foreground = runCatching {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
        }
        foreground.exceptionOrNull()?.let { refused ->
            // Android said no (a SecurityException or ForegroundServiceStartNotAllowedException):
            // nothing is recorded, and the card tries once more or offers the app.
            com.opentune.data.DebugLog.w(TAG, "Couldn't listen over other apps", refused)
            RecognizeOverlay.micRefused()
            finish()
            return
        }
        val engine = RecognizeOverlay.engine
        engine.start(applicationContext)
        RecognizeOverlay.onListening()
        watching?.cancel()
        watching = scope.launch {
            engine.state.first { it !is Recognizer.State.Listening }
            finish()
        }
    }

    private fun finish() {
        watching?.cancel()
        watching = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        // Never recording without the notification: stopped from outside, it stops listening too.
        if (RecognizeOverlay.engine.state.value is Recognizer.State.Listening) RecognizeOverlay.cancel()
        super.onDestroy()
    }

    private fun notification(): android.app.Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm?.getNotificationChannel(CHANNEL) == null) {
            nm?.createNotificationChannel(
                NotificationChannel(CHANNEL, Tr.t("Naming a song"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
            )
        }
        val stop = PendingIntent.getService(
            this, 0, Intent(this, RecognizeOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(AppIcons.GraphicEq)
            .setContentTitle(Tr.t("Listening for a song…"))
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, Tr.t("Stop"), stop)
            .build()
    }

    companion object {
        private const val TAG = "RecognizeOverlay"
        const val ACTION_LISTEN = "com.opentune.action.RECOGNIZE_LISTEN"
        const val ACTION_STOP = "com.opentune.action.RECOGNIZE_STOP"
        private const val CHANNEL = "recognize"
        private const val NOTIFICATION_ID = 0x5EC0
    }
}
