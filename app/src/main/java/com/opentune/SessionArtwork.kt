package com.opentune

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.toBitmap
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.google.common.util.concurrent.SettableFuture
import com.opentune.data.model.NOTIFICATION_ART_PX
import com.opentune.data.model.PLAYER_ART_PX
import com.opentune.data.model.artworkAt

/**
 * The covers the media session hands to the notification, the lock screen, the watch and the
 * car, loaded through the app's own image loader.
 *
 * Media3's loader keeps no copy on disk and remembers only the last cover, so every song that
 * started downloaded its cover again, a song heard an hour before included; and it asked for the
 * notification's size, a second file beside the player's size of the same cover, which the app
 * fetches anyway. Here the player's size is asked for, from the app's image cache (on disk, kept
 * between plays), and scaled down to the notification's size.
 */
@OptIn(UnstableApi::class)
class SessionArtwork(
    private val context: Context,
    private val images: () -> ImageLoader = { SingletonImageLoader.get(context) },
) : BitmapLoader {
    /** Covers in the media item itself, and files on the phone (a downloaded song's cover). */
    private val plain = DataSourceBitmapLoader.Builder(context).build()

    override fun supportsMimeType(mimeType: String): Boolean = plain.supportsMimeType(mimeType)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = plain.decodeBitmap(data)

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> {
        if (uri.scheme != "http" && uri.scheme != "https") return plain.loadBitmap(uri)
        val result = SettableFuture.create<Bitmap>()
        val request = ImageRequest.Builder(context)
            .data(sharedUrl(uri.toString()))
            .size(NOTIFICATION_ART_PX)
            .precision(Precision.EXACT)
            // The bitmap is sent to the system: it has to be an ordinary one.
            .allowHardware(false)
            .listener(
                onCancel = { result.cancel(false) },
                onError = { _, error -> result.setException(error.throwable) },
                onSuccess = { _, success -> result.set(success.image.toBitmap()) },
            )
            .build()
        val running = images().enqueue(request)
        result.addListener({ if (result.isCancelled) running.dispose() }, MoreExecutors.directExecutor())
        return result
    }

    companion object {
        /** The same cover at the player's size, so the two share one file in the image cache. */
        fun sharedUrl(url: String): String = url.artworkAt(PLAYER_ART_PX) ?: url
    }
}
