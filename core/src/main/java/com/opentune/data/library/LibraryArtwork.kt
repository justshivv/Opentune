package com.opentune.data.library

import android.content.Context
import android.graphics.BitmapFactory
import com.opentune.data.DataPolicy
import com.opentune.data.Http
import com.opentune.data.model.PLAYER_ART_PX
import com.opentune.data.model.artworkAt
import com.opentune.data.toHex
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
 * Durable artwork shared by every display size. Bounded independently of Coil's temporary cache.
 *
 * While saving data ([com.opentune.data.DataPolicy]), only the covers of a page being looked at
 * are kept. The whole library's (a player-sized cover for every song in every playlist) wait for
 * a connection that isn't saving; the lists still show their covers as they're drawn.
 */
object LibraryArtwork {
    private var dir: File? = null
    private val pending = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Each cover to keep, and whether it's of a page open now (kept even while saving data). */
    private val queue = Channel<Pair<String, Boolean>>(Channel.UNLIMITED)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /**
     * One at a time: at start the library, the saved pages and the open page each hand over their
     * covers at once, and a big library looked up by several workers together left the screen
     * waiting for the processor.
     */
    private val looking = Dispatchers.IO.limitedParallelism(1)
    /**
     * The library's covers already looked for since the app started. Each like or playlist edit
     * hands over every cover in the library again, and each was hashed and looked up on the phone's
     * storage every time.
     */
    private val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Bytes kept, once counted. Only the one coroutine that fetches touches it. */
    private var keptBytes = -1L
    internal var maxBytes = 200L * 1024 * 1024
    /**
     * How full the store gets from covers not being looked at. Past it they'd only push each other
     * out: a big library fetched the same covers over and over.
     */
    private val libraryBytes get() = maxBytes * 9 / 10
    private const val MAX_IMAGE_BYTES = 8L * 1024 * 1024

    fun init(context: Context) {
        dir = File(context.filesDir, "library-artwork").apply { mkdirs() }
        scope.launch {
            for ((url, opened) in queue) {
                // Saving data since it was asked for: left for later, and asked for again next time.
                try {
                    if (opened || (!DataPolicy.saving() && kept() < libraryBytes)) runCatching { fetch(url) }
                    if (DataPolicy.saving() || (local(url) == null && kept() < libraryBytes)) seen.remove(url)
                } finally { pending.remove(url) }
            }
        }
    }

    /** Keeps copies of [urls]' covers; [opened] when they're a page being looked at now. */
    fun keep(urls: List<String?>, opened: Boolean = false) {
        // Not started (a watch): nothing is kept, and nothing piles up waiting.
        if (dir == null) return
        if (!opened && DataPolicy.saving()) return
        scope.launch(looking) {
            urls.filterNotNull().distinct().mapNotNull { it.artworkAt(PLAYER_ART_PX) }.distinct()
                .filter { it.startsWith("https://") && (seen.add(it) || opened) && local(it) == null }
                .forEach { if (pending.add(it)) queue.trySend(it to opened) }
        }
    }

    /**
     * Keeps the covers of a page being looked at: its own [cover] always, its [songs]' unless
     * data is being saved. They're player-sized, so a long playlist opened on mobile data
     * fetched many megabytes of pictures its small rows don't show.
     */
    fun keepPage(cover: String?, songs: List<String?>) {
        keep(listOf(cover), opened = true)
        keep(songs, opened = !DataPolicy.saving())
    }

    fun local(url: String): String? = target(url)?.takeIf { it.isFile && it.length() > 0 }?.toURI()?.toString()

    private fun target(url: String): File? {
        val normalized = url.artworkAt(PLAYER_ART_PX) ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray()).toHex()
        return dir?.let { File(it, key) }
    }

    private fun fetch(url: String) {
        val target = target(url) ?: return
        if (target.exists()) return
        val tmp = File(target.path + ".tmp")
        try {
            if (!download(url, tmp)) return
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return
            if (!tmp.renameTo(target)) {
                target.delete()
                if (!tmp.renameTo(target)) return
            }
            keptBytes = kept() + target.length()
            if (keptBytes > maxBytes) trim()
        } finally { tmp.delete() }
    }

    /** Puts what [url] holds in the file. Swapped in tests. */
    internal var download: (url: String, to: File) -> Boolean = ::fromNetwork

    private fun fromNetwork(url: String, tmp: File): Boolean {
        Http.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
            if (!response.isSuccessful) return false
            val body = response.body ?: return false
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
        return true
    }

    private fun files() = dir?.listFiles()?.filter { !it.name.endsWith(".tmp") }.orEmpty()

    private fun kept(): Long {
        if (keptBytes < 0) keptBytes = files().sumOf { it.length() }
        return keptBytes
    }

    /** Deletes the oldest covers until there's some room again, so the next one needn't. */
    private fun trim() {
        val files = files().sortedBy { it.lastModified() }
        var bytes = files.sumOf { it.length() }
        for (file in files) {
            if (bytes <= libraryBytes) break
            val size = file.length()
            if (file.delete()) bytes -= size
        }
        keptBytes = bytes
    }
}
