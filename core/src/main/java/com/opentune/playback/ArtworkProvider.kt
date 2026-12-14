package com.opentune.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.opentune.data.DebugLog as Log
import com.opentune.data.Http
import com.opentune.data.download.Downloads
import com.opentune.data.subsonic.Subsonic
import java.io.File
import java.io.FileNotFoundException
import java.security.MessageDigest
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

/**
 * Serves cover art to Android Auto, which only loads `content://` artwork
 * for the items it browses (see [CarArtwork]).
 *
 * `download/<videoId>` is a downloaded song's own cover file. `web?u=<url>`
 * is fetched once into the cache and served from there. Only YouTube's and
 * Apple's image hosts, your own music server, and covers [CarArtwork] handed
 * out are fetched, so nothing can use this as a general web proxy. A fetch must be an image of
 * at most [MAX_BYTES], and a redirect between https and http isn't followed. The provider isn't
 * exported: the browser that asked for a list is granted read access to the artwork in it.
 */
class ArtworkProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = "image/jpeg"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("Artwork is read-only")
        val file = when (uri.pathSegments.firstOrNull()) {
            "download" -> uri.pathSegments.getOrNull(1)?.let(Downloads::artFor)
            "web" -> uri.getQueryParameter("u")?.let(::cached)
            else -> null
        } ?: throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    private fun cached(url: String): File? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        // https only, except your own server, which may be on a home network.
        if (parsed.scheme != "https" && parsed.host != Subsonic.host()) return null
        val host = parsed.host
        // YouTube's and Apple's image hosts, your own music server's covers, and any
        // cover the car library itself handed out (a podcast feed's art can be anywhere).
        if (ALLOWED_HOSTS.none { host == it || host.endsWith(".$it") } && host != Subsonic.host() && !CarArtwork.wasIssued(url)) return null
        val context = context ?: return null
        val dir = File(context.cacheDir, "car-art").apply { mkdirs() }
        val file = File(dir, sha1(url))
        if (file.length() > 0) return file
        val tmp = File(dir, "${file.name}.tmp")
        return try {
            runCatching {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful || body == null) return null
                    // Only pictures, and none bigger than a cover ever is.
                    if (body.contentType()?.type != "image" || body.contentLength() > MAX_BYTES) return null
                    val whole = tmp.outputStream().use { copyCapped(body.byteStream(), it, MAX_BYTES) }
                    if (!whole) return null
                    tmp.renameTo(file)
                }
                file.takeIf { it.length() > 0 }
            }.onFailure { Log.w(TAG, "artwork fetch failed", it) }.getOrNull()
        } finally {
            tmp.delete()
        }
    }

    private fun sha1(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    internal companion object {
        private const val TAG = "ArtworkProvider"
        /** No cover is near this; anything bigger isn't one. */
        const val MAX_BYTES = 5L * 1024 * 1024

        /**
         * The app's client, but one that won't follow a redirect between https and http, so a
         * cover asked for over https is never fetched in the clear (or from the home network).
         */
        private val client by lazy { Http.client.newBuilder().followSslRedirects(false).build() }

        /** Copies [input] to [output], giving up (false) once it passes [max] bytes. */
        fun copyCapped(input: java.io.InputStream, output: java.io.OutputStream, max: Long): Boolean {
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) return true
                total += read
                if (total > max) return false
                output.write(buffer, 0, read)
            }
        }

        // mzstatic.com: Apple's podcast directory, where followed feed shows' covers come from.
        private val ALLOWED_HOSTS = listOf("googleusercontent.com", "ytimg.com", "ggpht.com", "mzstatic.com")
    }
}
