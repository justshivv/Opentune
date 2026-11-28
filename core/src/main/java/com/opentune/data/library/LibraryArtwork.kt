package com.opentune.data.library

import android.content.Context
import android.graphics.BitmapFactory
import com.opentune.data.DataPolicy
import com.opentune.data.Http
import com.opentune.data.model.CARD_ART_PX
import com.opentune.data.model.PLAYER_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.data.model.artworkPx
import com.opentune.data.settings.AppSettings
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import okhttp3.Request

/**
 * Durable artwork for the library: the covers of liked songs and of
 * playlists and what's in them, kept on the phone so the library shows its
 * pictures offline. Bounded independently of Coil's temporary cache.
 *
 * Kept at the size the library draws them, a card's ([KEPT_PX]), and fetched
 * on an unmetered connection only. They were kept at the player's size,
 * 1200 px and a hundred to a few hundred kilobytes each, for every song in
 * the library, the moment an account was signed in to, whatever the
 * connection: close to ten megabytes in the first minutes of a fresh install
 * (measured, issue #48), for pictures the library only ever draws small. A
 * card-sized copy is a fraction of that and does the same job in every list.
 *
 * A copy answers for any request no larger than itself ([local]); the
 * player's large cover is fetched when the player wants it, like any other
 * song's. Offline there's nothing larger to be had, so the copy answers for
 * every size rather than leaving the player with no cover. Copies kept at
 * the old size by an earlier version still answer for everything.
 */
object LibraryArtwork {
    private var dir: File? = null
    private val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val queue = Channel<String>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val MAX_BYTES = 200L * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 8L * 1024 * 1024

    /** The size kept: a shelf card's, the largest the library's own lists draw. */
    const val KEPT_PX = CARD_ART_PX

    fun init(context: Context) {
        dir = File(context.filesDir, "library-artwork").apply { mkdirs() }
        scope.launch {
            for (url in queue) {
                try { runCatching { fetch(url) } } finally { pending.remove(url) }
            }
        }
    }

    fun keep(urls: List<String?>) {
        scope.launch {
            // Not on mobile data or a metered Wi-Fi: every list still shows its covers as it's
            // looked at, and the copies are made the next time the library is read on Wi-Fi.
            if (DataPolicy.saving()) return@launch
            urls.filterNotNull().mapNotNull { it.artworkAt(KEPT_PX) }.distinct()
                .filter { it.startsWith("https://") && kept(it) == null }
                .forEach { if (pending.add(it)) queue.trySend(it) }
        }
    }

    /** The copy on the phone that can stand in for [url], as a file address; null to fetch it as usual. */
    fun local(url: String): String? = local(url, online = AppSettings::isOnline)

    internal fun local(url: String, online: () -> Boolean): String? {
        // Kept at the player's size by an earlier version: good for any size asked.
        file(url, PLAYER_ART_PX)?.takeIf { it.isFile && it.length() > 0 }?.let { return it.toURI().toString() }
        val copy = file(url, KEPT_PX)?.takeIf { it.isFile && it.length() > 0 } ?: return null
        val asked = url.artworkPx()
        // Large enough for what's asked; or nothing better can be fetched right now.
        return if ((asked != null && asked <= KEPT_PX) || !online()) copy.toURI().toString() else null
    }

    /** Any copy kept for [url], at either size. */
    private fun kept(url: String): File? =
        listOf(PLAYER_ART_PX, KEPT_PX).firstNotNullOfOrNull { px -> file(url, px)?.takeIf { it.isFile && it.length() > 0 } }

    /** Where [url]'s copy at [px] is kept: named for the picture and the size, whatever size [url] itself asks for. */
    private fun file(url: String, px: Int): File? {
        val normalized = url.artworkAt(px) ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray()).joinToString("") { "%02x".format(it) }
        return dir?.let { File(it, key) }
    }

    private fun fetch(url: String) {
        val target = file(url, KEPT_PX) ?: return
        if (target.exists()) return
        val tmp = File(target.path + ".tmp")
        try {
            Http.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return
                val body = response.body ?: return
                body.byteStream().use { input ->
                    tmp.outputStream().use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var bytes = 0L
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            bytes += n
                            if (bytes > MAX_IMAGE_BYTES) throw IOException("Artwork is too large")
                            output.write(buffer, 0, n)
                        }
                    }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
            if (!tmp.renameTo(target)) return
            val files = dir?.listFiles()?.filter { !it.name.endsWith(".tmp") }.orEmpty().sortedBy { it.lastModified() }
            var bytes = files.sumOf { it.length() }
            for (file in files) {
                if (bytes <= MAX_BYTES) break
                val size = file.length()
                if (file.delete()) bytes -= size
            }
        } finally { tmp.delete() }
    }
}
