package com.opentune.data.innertube

import android.content.Context
import java.io.File

/**
 * YouTube's player JavaScript, kept on the phone between launches.
 *
 * NewPipe's extractor downloads it to solve signatures and to read the
 * signature timestamp, and holds it in memory only: close to a megabyte,
 * fetched again by the first song played after every fresh start of the app
 * (measured, issue #48). The address it comes from names its version
 * (`/s/player/<id>/…/base.js`), and what's at one address never changes, so a
 * copy kept under that address is as good as a download for as long as
 * YouTube points at that version, and is simply not asked for once it moves
 * on. The small request that says which version is current is still made
 * every time.
 */
internal object PlayerScripts {
    private var dir: File? = null

    fun init(context: Context) {
        dir = File(context.applicationContext.filesDir, "newpipe_players").apply { mkdirs() }
    }

    /** The file name a player script at [url] is kept under; null for any other address. */
    internal fun nameFor(url: String): String? {
        val path = url.substringAfter("://", "").substringAfter('/', "").substringBefore('?').substringBefore('#')
        val match = PLAYER_PATH.matchEntire(path) ?: return null
        return (match.groupValues[1] + "_" + match.groupValues[2]).replace(UNSAFE, "_")
    }

    /** The script kept for [url], if there is one. */
    fun read(url: String): String? {
        val file = File(dir ?: return null, nameFor(url) ?: return null)
        if (!file.isFile) return null
        return runCatching { file.readText() }.getOrNull()?.takeIf { it.length >= MIN_CHARS }
            // Read again now: the newest two are kept by when they were last used.
            ?.also { runCatching { file.setLastModified(System.currentTimeMillis()) } }
    }

    /** Keeps [body] as the script at [url]; anything too short to be one (an error page) is not kept. */
    fun write(url: String, body: String) {
        val d = dir ?: return
        val name = nameFor(url) ?: return
        if (body.length < MIN_CHARS) return
        runCatching {
            val tmp = File(d, "$name.tmp")
            tmp.writeText(body)
            if (!tmp.renameTo(File(d, name))) tmp.delete()
            // Players turn over every few days; only the newest are worth their megabytes.
            d.listFiles()?.filter { !it.name.endsWith(".tmp") }?.sortedByDescending { it.lastModified() }
                ?.drop(KEPT)?.forEach { it.delete() }
        }
    }

    private val PLAYER_PATH = Regex("""s/player/([A-Za-z0-9_-]+)/(.+/base\.js)""")
    private val UNSAFE = Regex("""[^A-Za-z0-9._-]""")
    private const val KEPT = 2
    /** A real player script is megabytes; this only has to rule out an error page. */
    private const val MIN_CHARS = 100_000
}
