package com.opentune.overlay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.opentune.MainActivity
import com.opentune.R
import com.opentune.data.DebugLog
import com.opentune.data.model.ROW_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.data.settings.AppSettings
import com.opentune.playback.MixState
import com.opentune.playback.toSong
import com.opentune.ui.Links
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native bridge for Vivo / iQOO OriginOS **Origin Island** (原子岛) and Android 16+ Promoted
 * Live Updates.
 *
 * Pushes OpenTune's active background playback metadata (track title, artist, rounded album art,
 * playback status, and tap-to-open intent) via Vivo's `notification.superx.*` local capsule
 * protocol and Android 16's `android.requestPromotedOngoing` flag, and cleanly ends the capsule
 * (`operation = 2`) when OpenTune returns to the foreground or playback stops.
 */
object OriginIslandBridge {
    private const val TAG = "OriginIslandBridge"
    private const val CHANNEL_ID = "origin_island_playback"
    private const val NOTIFICATION_ID = 7_165

    // Vivo OriginOS SuperX (Origin Island) local notification keys.
    private const val EXTRA_SUPERX_OPERATION = "notification.superx.operation"
    private const val EXTRA_SUPERX_SHOW_NOTIFY = "notification.superx.showNotify"
    private const val EXTRA_SUPERX_TEMPLATE = "notification.superx.template"
    private const val EXTRA_SUPERX_SCENE = "notification.superx.scene"
    private const val EXTRA_SUPERX_CLICK_RESP = "notification.superx.clickResp"
    private const val EXTRA_SUPERX_BASE_INFOS = "notification.superx.baseInfos"
    private const val EXTRA_SUPERX_BASE_ICON = "notification.superx.baseInfos.icon"
    private const val EXTRA_SUPERX_BASE_TITLE = "notification.superx.baseInfos.title"
    private const val EXTRA_SUPERX_BASE_CONTENT = "notification.superx.baseInfos.content"
    private const val EXTRA_SUPERX_CAPSULE = "notification.superx.capsule"
    private const val EXTRA_SUPERX_CAPSULE_STATE = "notification.superx.capsule.state"
    private const val EXTRA_SUPERX_CAPSULE_ICON = "notification.superx.capsule.icon"
    private const val EXTRA_SUPERX_CAPSULE_CONTENT = "notification.superx.capsule.content"

    private const val EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing"

    private const val OP_CREATE = 0
    private const val OP_UPDATE = 1
    private const val OP_END = 2
    private const val TEMPLATE_INFO = 1
    private const val SCENE_MEDIA_PLAYBACK = "MEDIA_PLAYBACK"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private data class Snapshot(
        val mediaId: String,
        val title: String,
        val artist: String,
        val artworkUrl: String?,
        val isPlaying: Boolean,
    )

    @Volatile
    private var appInForeground: Boolean = false

    @Volatile
    private var currentSnapshot: Snapshot? = null

    @Volatile
    private var posted: Boolean = false

    private var cachedArtUrl: String? = null
    private var cachedArtBitmap: Bitmap? = null
    private var updateJob: Job? = null

    /** True on Vivo / iQOO hardware or ROMs exposing OriginOS / FuntouchOS system properties. */
    fun isVivoDevice(): Boolean {
        val manufacturer = Build.MANUFACTURER.orEmpty()
        val brand = Build.BRAND.orEmpty()
        if (manufacturer.contains("vivo", ignoreCase = true) ||
            brand.contains("vivo", ignoreCase = true) ||
            manufacturer.contains("iqoo", ignoreCase = true) ||
            brand.contains("iqoo", ignoreCase = true)
        ) {
            return true
        }
        return !readSystemProperty("ro.vivo.os.version").isNullOrBlank() ||
            !readSystemProperty("ro.vivo.os.name").isNullOrBlank()
    }

    /** Optional human-readable OriginOS version tag when present on the device. */
    fun originOsLabel(): String? {
        val name = readSystemProperty("ro.vivo.os.name")?.takeIf { it.isNotBlank() }
        val version = readSystemProperty("ro.vivo.os.version")?.takeIf { it.isNotBlank() }
        return when {
            name != null && version != null -> "$name $version"
            name != null -> name
            version != null -> "OriginOS $version"
            else -> null
        }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun setAppForeground(context: Context, foreground: Boolean) {
        appInForeground = foreground
        sync(context)
    }

    fun onPlaybackChanged(context: Context, player: Player?) {
        val mixing = player?.let { p ->
            MixState.showing.value?.takeIf { it.index in 0 until p.mediaItemCount }
        }
        val activeItem = mixing?.item ?: player?.currentMediaItem
        val hasMedia = player != null &&
            activeItem != null &&
            player.mediaItemCount > 0 &&
            player.playbackState != Player.STATE_IDLE

        if (!hasMedia) {
            currentSnapshot = null
            sync(context)
            return
        }

        val song = activeItem?.toSong()
        val title = song?.title.orEmpty().ifBlank { activeItem?.mediaMetadata?.title?.toString().orEmpty() }
        val artist = song?.artist.orEmpty().ifBlank { activeItem?.mediaMetadata?.artist?.toString().orEmpty() }
        val artworkUrl = song?.thumbnailUrl ?: activeItem?.mediaMetadata?.artworkUri?.toString()
        val isPlaying = player!!.isPlaying ||
            (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)

        currentSnapshot = if (title.isNotBlank() || artist.isNotBlank()) {
            Snapshot(
                mediaId = activeItem?.mediaId.orEmpty(),
                title = title.ifBlank { "OpenTune" },
                artist = artist,
                artworkUrl = artworkUrl,
                isPlaying = isPlaying,
            )
        } else {
            null
        }
        sync(context)
    }

    fun onPlaybackStopped(context: Context) {
        currentSnapshot = null
        sync(context)
    }

    fun sync(context: Context) {
        val appContext = context.applicationContext
        val snapshot = currentSnapshot
        val shouldShow = AppSettings.ui.value.vivoOriginIsland &&
            !appInForeground &&
            snapshot != null &&
            hasNotificationPermission(appContext)

        if (!shouldShow) {
            updateJob?.cancel()
            updateJob = null
            dismissIsland(appContext)
            return
        }

        val active = snapshot ?: return
        updateJob?.cancel()
        updateJob = scope.launch {
            val bitmap = resolveArtworkBitmap(appContext, active.artworkUrl)
            // Re-verify state after async artwork fetch before posting.
            if (!AppSettings.ui.value.vivoOriginIsland || appInForeground || currentSnapshot == null) {
                dismissIsland(appContext)
                return@launch
            }
            postIslandNotification(appContext, active, bitmap)
        }
    }

    private suspend fun resolveArtworkBitmap(context: Context, artworkUrl: String?): Bitmap? {
        if (artworkUrl.isNullOrBlank()) return null
        if (artworkUrl == cachedArtUrl && cachedArtBitmap != null) {
            return cachedArtBitmap
        }
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val request = ImageRequest.Builder(context)
                    .data(artworkUrl.artworkAt(ROW_ART_PX))
                    .size(192)
                    .allowHardware(false)
                    .build()
                (SingletonImageLoader.get(context).execute(request) as? SuccessResult)
                    ?.image
                    ?.toBitmap()
                    ?.let { roundSquareBitmap(it, cornerFraction = 0.24f) }
            }.getOrNull()
        }
        if (loaded != null) {
            cachedArtUrl = artworkUrl
            cachedArtBitmap = loaded
        }
        return loaded
    }

    @SuppressLint("MissingPermission")
    private fun postIslandNotification(context: Context, snapshot: Snapshot, artwork: Bitmap?) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(manager)

        val clickIntent = openPlayerPendingIntent(context)
        val icon = artwork?.let { Icon.createWithBitmap(it) }
            ?: Icon.createWithResource(context, R.mipmap.ic_launcher)
        val subtitle = buildSubtitle(snapshot)
        val shortCapsuleText = buildShortCapsuleText(snapshot)
        val operation = if (posted) OP_UPDATE else OP_CREATE

        val extras = Bundle().apply {
            putInt(EXTRA_SUPERX_OPERATION, operation)
            putBoolean(EXTRA_SUPERX_SHOW_NOTIFY, true)
            putInt(EXTRA_SUPERX_TEMPLATE, TEMPLATE_INFO)
            putString(EXTRA_SUPERX_SCENE, SCENE_MEDIA_PLAYBACK)
            putParcelable(EXTRA_SUPERX_CLICK_RESP, clickIntent)
            putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true)

            putBundle(
                EXTRA_SUPERX_BASE_INFOS,
                Bundle().apply {
                    putParcelable(EXTRA_SUPERX_BASE_ICON, icon)
                    putCharSequence(EXTRA_SUPERX_BASE_TITLE, snapshot.title)
                    putCharSequence(EXTRA_SUPERX_BASE_CONTENT, subtitle)
                },
            )
            putBundle(
                EXTRA_SUPERX_CAPSULE,
                Bundle().apply {
                    putInt(EXTRA_SUPERX_CAPSULE_STATE, 1)
                    putParcelable(EXTRA_SUPERX_CAPSULE_ICON, icon)
                    putCharSequence(EXTRA_SUPERX_CAPSULE_CONTENT, shortCapsuleText)
                },
            )
        }

        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(com.opentune.core.R.drawable.ic_stat_opentune)
            .setContentTitle(snapshot.title)
            .setContentText(subtitle)
            .setContentIntent(clickIntent)
            .setOngoing(snapshot.isPlaying)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addExtras(extras)

        if (artwork != null) {
            builder.setLargeIcon(artwork)
        }

        if (Build.VERSION.SDK_INT >= 36) {
            runCatching {
                builder.setShortCriticalText(shortCapsuleText)
            }
        }

        runCatching {
            manager.notify(NOTIFICATION_ID, builder.build())
            posted = true
        }.onFailure { error ->
            DebugLog.w(TAG, "Failed to post Vivo Origin Island notification", error)
        }
    }

    @SuppressLint("MissingPermission")
    private fun dismissIsland(context: Context) {
        if (!posted) return
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager != null) {
            if (hasNotificationPermission(context)) {
                runCatching {
                    ensureChannel(manager)
                    val endExtras = Bundle().apply {
                        putInt(EXTRA_SUPERX_OPERATION, OP_END)
                        putBoolean(EXTRA_SUPERX_SHOW_NOTIFY, false)
                        putInt(EXTRA_SUPERX_TEMPLATE, TEMPLATE_INFO)
                        putString(EXTRA_SUPERX_SCENE, SCENE_MEDIA_PLAYBACK)
                    }
                    val endNotification = Notification.Builder(context, CHANNEL_ID)
                        .setSmallIcon(com.opentune.core.R.drawable.ic_stat_opentune)
                        .setOngoing(false)
                        .addExtras(endExtras)
                        .build()
                    manager.notify(NOTIFICATION_ID, endNotification)
                }
            }
            runCatching { manager.cancel(NOTIFICATION_ID) }
        }
        posted = false
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Origin Island",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Live playback capsule for Vivo Origin Island"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }

    private fun openPlayerPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            action = Links.ACTION_OPEN_PLAYER
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            NOTIFICATION_ID,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun buildSubtitle(snapshot: Snapshot): String {
        val stateLabel = if (snapshot.isPlaying) "Playing" else "Paused"
        return if (snapshot.artist.isNotBlank()) {
            "${snapshot.artist} · $stateLabel"
        } else {
            stateLabel
        }
    }

    private fun buildShortCapsuleText(snapshot: Snapshot): String {
        val raw = snapshot.title.trim().ifBlank { "OpenTune" }
        return if (raw.length <= 16) raw else "${raw.take(15)}…"
    }

    private fun roundSquareBitmap(source: Bitmap, cornerFraction: Float): Bitmap {
        val size = minOf(source.width, source.height).coerceAtLeast(1)
        val output = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val rect = RectF(0f, 0f, size.toFloat(), size.toFloat())
        val radius = size * cornerFraction
        canvas.drawRoundRect(rect, radius, radius, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        val left = (source.width - size) / 2
        val top = (source.height - size) / 2
        val srcRect = Rect(left, top, left + size, top + size)
        canvas.drawBitmap(source, srcRect, Rect(0, 0, size, size), paint)
        return output
    }

    @SuppressLint("PrivateApi")
    private fun readSystemProperty(key: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val method = cls.getMethod("get", String::class.java, String::class.java)
        (method.invoke(null, key, "") as? String)?.trim()
    }.getOrNull()
}
