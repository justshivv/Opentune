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
        val context = context ?: return null
        val dir = File(context.cacheDir, "car-art").apply { mkdirs() }
        val file = File(dir, sha1(url))
        // Already fetched (so it passed the checks below): served even after a restart, when
        // the car still shows a feed's cover that [CarArtwork] hasn't handed out again yet.
        if (file.length() > 0) return file
        val parsed = url.toHttpUrlOrNull() ?: return null
        // https only, except your own server, which may be on a home network.
        if (parsed.scheme != "https" && parsed.host != Subsonic.host()) return null
        val host = parsed.host
        // YouTube's and Apple's image hosts, your own music server's covers, and any
        // cover the car library itself handed out (a podcast feed's art can be anywhere).
        if (ALLOWED_HOSTS.none { host == it || host.endsWith(".$it") } && host != Subsonic.host() && !CarArtwork.wasIssued(url)) return null
        // A file of its own per fetch: the car can ask for one cover twice at once.
        val tmp = runCatching { File.createTempFile(file.name, ".tmp", dir) }.getOrNull() ?: return null
        return try {
            runCatching {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    val body = response.body
                    if (!response.isSuccessful || body == null) return null
                    // Only pictures, and none bigger than a cover ever is.
                    if (body.contentLength() > MAX_BYTES || !looksLikeImage(body)) return null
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

    /**
     * A response typed as an image; or, with no type or a generic one (feed covers on S3 and the like
     * are often `application/octet-stream`), one whose first bytes are a JPEG, PNG, GIF or WebP.
     */
    private fun looksLikeImage(body: okhttp3.ResponseBody): Boolean {
        val type = body.contentType()
        if (type?.type == "image") return true
        if (type != null && "${type.type}/${type.subtype}" !in GENERIC_TYPES) return false
        val peek = body.source().peek()
        return isImageHeader(if (peek.request(12)) peek.readByteArray(12) else peek.readByteArray())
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

        private val GENERIC_TYPES = setOf("application/octet-stream", "binary/octet-stream")

        /** Whether [head] starts as a JPEG, PNG, GIF or WebP file does. */
        fun isImageHeader(head: ByteArray): Boolean {
            fun at(i: Int, vararg bytes: Int) = head.size >= i + bytes.size && bytes.indices.all { head[i + it] == bytes[it].toByte() }
            return at(0, 0xFF, 0xD8, 0xFF) ||
                at(0, 0x89, 'P'.code, 'N'.code, 'G'.code) ||
                at(0, 'G'.code, 'I'.code, 'F'.code, '8'.code) ||
                (at(0, 'R'.code, 'I'.code, 'F'.code, 'F'.code) && at(8, 'W'.code, 'E'.code, 'B'.code, 'P'.code))
        }

        // mzstatic.com: Apple's podcast directory, where followed feed shows' covers come from.
        private val ALLOWED_HOSTS = listOf("googleusercontent.com", "ytimg.com", "ggpht.com", "mzstatic.com")
    }
}
