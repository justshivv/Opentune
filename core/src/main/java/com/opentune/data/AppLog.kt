package com.opentune.data

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The app's own recent log lines, kept in memory for "Copy log".
 *
 * Reading them back out of logcat doesn't work on every phone: Android 15
 * logs a line per frame for every Compose window, and a few seconds of that
 * pushes every playback line out of the slice logcat hands back. So
 * [DebugLog], [TrackLog] and Media3's logger also write here.
 *
 * They're kept in a file too ([keepIn]), so what went wrong can still be read after the app was closed.
 */
object AppLog {
    private const val MAX_LINES = 4_000
    private const val MAX_TRACE_LINES = 14
    private val lines = ArrayDeque<String>()
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun add(level: Char, tag: String, message: String, error: Throwable? = null) {
        val line = buildString {
            append(time.format(Date())).append(' ').append(level).append(' ').append(tag).append(": ").append(message)
            if (error != null) {
                error.stackTraceToString().lineSequence().take(MAX_TRACE_LINES).forEach { append("\n    ").append(it.trim()) }
            }
        }
        lines.addLast(line)
        while (lines.size > MAX_LINES) lines.removeFirst()
        val to = dir ?: return
        writer.execute { if (runCatching { write(to, clean(line)) }.isFailure) unwritten = true }
    }

    private const val MAX_FILE = 1_000_000L
    @Volatile private var dir: File? = null
    /** Some lines didn't reach the file (a full phone, say). */
    @Volatile private var unwritten = false
    private val writer = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "AppLog").apply { isDaemon = true } }

    /** Keeps the lines in [folder] from now on: a file being written, and the one before it once that's full. */
    fun keepIn(folder: File) { dir = folder }

    private fun write(to: File, line: String) {
        val now = File(to, "app-log.txt")
        if (now.length() > MAX_FILE) now.renameTo(File(to, "app-log-before.txt"))
        now.appendText(line + "\n")
    }

    /** The lines kept, oldest first, from before the app was last opened too; those in memory when none are kept. */
    fun all(): List<String> {
        val from = dir ?: return snapshot()
        val kept = runCatching { writer.submit(java.util.concurrent.Callable {
            listOf("app-log-before.txt", "app-log.txt").map { File(from, it) }.filter { it.exists() }.flatMap { it.readLines() }
        }).get() }.getOrNull()
        if (kept != null && !unwritten) return kept
        val there = kept.orEmpty().toHashSet()
        return kept.orEmpty() + snapshot().flatMap { clean(it).lines() }.filterNot { it in there }
    }

    @Synchronized
    fun snapshot(): List<String> = lines.toList()

    /** [text] without what would let anyone else in: signed stream addresses, a music server's sign-in and podcast feeds' addresses. */
    internal fun clean(text: String) = STREAM_QUERY.replace(text, "googlevideo.com/…").replace(SERVER_SECRET, "$1…").replace(FEED_ID, "$1:…")

    private val STREAM_QUERY = Regex("""googlevideo\.com/\S*""")
    /** A music server URL's token, salt and password, which let anyone sign in to it. */
    private val SERVER_SECRET = Regex("""([?&](?:t|s|p)=)[^&\s]+""")
    /** A show or episode from a feed: its id is its address, and a private feed's has the listener's own key in it. */
    private val FEED_ID = Regex("""\b(rss|pod):[A-Za-z0-9_-]{12,}""")
}
