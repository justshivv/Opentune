package com.opentune.playback

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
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
 * is the app's own lasting copy of that cover when it has one (the library's, or a download's),
 * and otherwise fetched once into the cache and served from there. Only YouTube's and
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
        // Older entries trusted the response type alone. Validate them once before reuse.
        val key = sha1(url)
        val file = File(dir, "v2-$key")
        // Already fetched (so it passed the checks below): served even after a restart, when
        // the car still shows a feed's cover that [CarArtwork] hasn't handed out again yet.
        if (file.length() > 0) return file
        val old = File(dir, key)
        if (old.isFile) {
            // Another request may have migrated the same cover while this one opened it.
            runCatching { if (decodable(old)) old.renameTo(file) else old.delete() }
            if (file.length() > 0) return file
        }
        // The app's own lasting copy of this cover, kept for the library or saved with a
        // download: offline it's the only one there is, and online it saves fetching it again.
        kept(url)?.let { return it }
        val parsed = url.toHttpUrlOrNull() ?: return null
        // https only, except your own server, which may be on a home network.
        if (parsed.scheme != "https" && parsed.host != Subsonic.host()) return null
        val host = parsed.host
        // YouTube's and Apple's image hosts, your own music server's covers, and any
        // cover the car library itself handed out (a podcast feed's art can be anywhere).
        if (ALLOWED_HOSTS.none { host == it || host.endsWith(".$it") } && host != Subsonic.host() && !CarArtwork.wasIssued(url)) return null
        // A cover that isn't one would be fetched whole again each time the car draws its row.
        failed[url]?.let { if (SystemClock.elapsedRealtime() - it < RETRY_MS) return null }
        return runCatching {
            client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                // Only an HTTP/1 answer with neither a length nor chunks can be cut off without a word.
                val sure = response.networkResponse?.let {
                    it.protocol >= okhttp3.Protocol.HTTP_2 || it.header("Content-Length") != null || it.header("Transfer-Encoding") != null
                } != false
                val cover = if (response.isSuccessful) cacheImage(response.body, file, sure) else null
                // Not there, or not a picture: a server busy or a download cut off may do better next time.
                if (cover == null && (response.code == 404 || response.code == 410 || (response.isSuccessful && sure))) {
                    if (failed.size > 1_000) failed.clear()
                    failed[url] = SystemClock.elapsedRealtime()
                }
                cover
            }
        }.onFailure { Log.w(TAG, "artwork fetch failed", it) }.getOrNull()
    }

    /** The library's copy, else a download's, that passes the same checks as a fetched cover. */
    private fun kept(url: String): File? =
        sequenceOf({ com.opentune.data.library.LibraryArtwork.local(url) }, { Downloads.artForArtwork(url) })
            .mapNotNull { it()?.let { address -> runCatching { File(java.net.URI(address)) }.getOrNull() } }
            .firstOrNull { file -> runCatching { file.isFile && keptDecodes(file) }.getOrDefault(false) }

    /** [decodable], once for each version of a kept file (its time and length): the car asks for the same covers over and over. */
    private fun keptDecodes(file: File): Boolean {
        val stamp = file.lastModified() to file.length()
        keptVerdicts[file.path]?.takeIf { it.first == stamp }?.let { return it.second }
        if (keptVerdicts.size > 5_000) keptVerdicts.clear()
        return decodable(file).also { keptVerdicts[file.path] = stamp to it }
    }

    /** Covers their servers don't have, or answered with something else for, and when. */
    private val failed = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val keptVerdicts = java.util.concurrent.ConcurrentHashMap<String, Pair<Pair<Long, Long>, Boolean>>()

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
        private const val RETRY_MS = 10 * 60_000L

        /**
         * The app's client, but one that won't follow a redirect between https and http, so a
         * cover asked for over https is never fetched in the clear (or from the home network).
         */
        private val client by lazy { Http.client.newBuilder().followSslRedirects(false).build() }

        /** Only publish a complete, decodable cover. Concurrent requests get separate files. [sure]: a [body] cut off would have failed. */
        fun cacheImage(body: okhttp3.ResponseBody, file: File, sure: Boolean = true): File? {
            val type = body.contentType()
            if (type != null && type.type != "image" && "${type.type}/${type.subtype}" !in GENERIC_TYPES) return null
            if (body.contentLength() > MAX_BYTES) return null
            val tmp = File.createTempFile(file.name, ".tmp", file.parentFile)
            return try {
                val whole = tmp.outputStream().use { copyCapped(body.byteStream(), it, MAX_BYTES) }
                if (whole && (sure || hasEnd(tmp)) && decodable(tmp) && tmp.renameTo(file)) file else null
            } finally {
                tmp.delete()
            }
        }

        private const val MAX_PIXELS = 16_777_216L

        fun fitsCover(width: Int, height: Int): Boolean =
            width > 0 && height > 0 && width.toLong() * height <= MAX_PIXELS

        private fun decodable(file: File): Boolean {
            if (file.length() !in 1L..MAX_BYTES) return false
            val head = ByteArray(12)
            if (file.inputStream().use { it.read(head) } != head.size) return false
            if (!isImageHeader(head)) return false
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, options)
            val width = options.outWidth
            val height = options.outHeight
            if (!fitsCover(width, height)) return false
            // A sampled decode checks the payload without allocating a full-size cover.
            options.inJustDecodeBounds = false
            options.inSampleSize = 1
            while (maxOf(width, height) / options.inSampleSize > 512) options.inSampleSize *= 2
            val bitmap = BitmapFactory.decodeFile(file.path, options) ?: return false
            bitmap.recycle()
            return true
        }

        /** Whether [file] is all there, by its format's end mark or the length it gives: cut off, it would still decode in part. */
        internal fun hasEnd(file: File): Boolean = java.io.RandomAccessFile(file, "r").use { f ->
            val head = ByteArray(minOf(f.length(), 8L).toInt()).also(f::readFully)
            fun length(at: Int) = (0..3).sumOf { (head.getOrElse(at + it) { 0 }.toLong() and 0xFF) shl (8 * it) }
            val tail = ByteArray(minOf(f.length(), 1024L).toInt())
            f.seek(f.length() - tail.size)
            f.readFully(tail)
            fun ends(vararg mark: Int) = (0..tail.size - mark.size).any { i -> mark.indices.all { tail[i + it] == mark[it].toByte() } }
            when (head.firstOrNull()?.let { it.toInt() and 0xFF }) {
                0xFF -> ends(0xFF, 0xD9)
                0x89 -> ends('I'.code, 'E'.code, 'N'.code, 'D'.code)
                'G'.code -> tail.last { it != 0.toByte() } == 0x3B.toByte()
                'R'.code -> f.length() >= length(4) + 8
                'B'.code -> f.length() >= length(2)
                else -> true
            }
        }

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

        /** AVIF and HEIF pictures, among the formats that start as an MP4 does. */
        private val STILL_BRANDS = setOf("avif", "avis", "heic", "heix", "heim", "heis", "mif1", "msf1")
        private val GENERIC_TYPES = setOf("application/octet-stream", "binary/octet-stream")

        /** Whether [head] starts as a JPEG, PNG, GIF, WebP, BMP, AVIF or HEIF file does. Whether this phone reads it is for the decoder to say. */
        fun isImageHeader(head: ByteArray): Boolean {
            fun at(i: Int, vararg bytes: Int) = head.size >= i + bytes.size && bytes.indices.all { head[i + it] == bytes[it].toByte() }
            return at(0, 0xFF, 0xD8, 0xFF) ||
                at(0, 0x89, 'P'.code, 'N'.code, 'G'.code) ||
                at(0, 'G'.code, 'I'.code, 'F'.code, '8'.code) ||
                (at(0, 'R'.code, 'I'.code, 'F'.code, 'F'.code) && at(8, 'W'.code, 'E'.code, 'B'.code, 'P'.code)) ||
                at(0, 'B'.code, 'M'.code) ||
                (at(4, 'f'.code, 't'.code, 'y'.code, 'p'.code) && String(head, 8, minOf(4, head.size - 8), Charsets.ISO_8859_1) in STILL_BRANDS)
        }

        // mzstatic.com: Apple's podcast directory, where followed feed shows' covers come from.
        private val ALLOWED_HOSTS = listOf("googleusercontent.com", "ytimg.com", "ggpht.com", "mzstatic.com")
    }
}
