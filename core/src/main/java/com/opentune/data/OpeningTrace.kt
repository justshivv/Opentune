package com.opentune.data

import android.os.Build
import android.os.Process
import android.os.SystemClock

/**
 * The opening's proof instrument: one timestamped line per milestone of a
 * cold start, so a slow opening is measured instead of argued about.
 * Times are milliseconds since the process started (the platform's own
 * start stamp where it offers one), so the lines read as one timeline:
 * process, first frame, settle, dive, landing, app mounted, app ready,
 * gate open, with one mark per presented mount chunk between landing
 * and app mounted. The settle's place in that line is the proof it no longer
 * waits on the app: it follows the first frame, not the mount.
 *
 * Bounded by construction: a fixed set of milestone names, each recorded
 * once (the first time wins), at most [MAX_MARKS] of them, and nothing
 * but the name and the elapsed time is ever logged — no titles, no
 * accounts, no device detail. It costs one map lookup per milestone and
 * nothing per frame.
 */
object OpeningTrace {
    /** Milestone names, spelled once so log lines stay greppable. */
    const val BEGIN = "begin"
    const val SKIPPED = "skipped"
    const val RESTORE = "restore"
    const val FIRST_FRAME = "first-frame"
    const val SPLASH_GONE = "splash-gone"
    const val MOUNT_ROOT = "mount-root"
    const val MOUNT_PAGES = "mount-pages"
    const val MOUNT_CHROME = "mount-chrome"
    const val MOUNT_HOSTS = "mount-hosts"
    const val APP_MOUNTED = "app-mounted"
    const val APP_READY = "app-ready"
    const val SETTLE_START = "settle-start"
    const val DIVE_START = "dive-start"
    const val LANDING = "landing"
    const val GATE_OPEN = "gate-open"
    const val SECTIONS_COMPOSED = "sections-composed"
    const val SEED_SNAPSHOT = "seed-snapshot"

    private val marks = LinkedHashMap<String, Long>()

    /**
     * The process's start on the elapsed-realtime clock. Android 7 and
     * later report it directly; older versions fall back to this object's
     * first touch, which understates the process age but keeps every
     * later gap exact. The opening's settle deadline is anchored here, so
     * it is a wall-clock bound from process start, never a frame count.
     */
    val processStartElapsedMs: Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) Process.getStartElapsedRealtime()
        else SystemClock.elapsedRealtime()

    /** Milliseconds since the process started, on the same clock as the marks. */
    fun elapsedMs(): Long = SystemClock.elapsedRealtime() - processStartElapsedMs

    /** Records [name] at its first occurrence and logs it on the timeline. */
    fun mark(name: String) {
        val atMs = elapsedMs()
        val first = synchronized(marks) {
            if (name in marks || marks.size >= MAX_MARKS) false
            else {
                marks[name] = atMs
                true
            }
        }
        if (first) DebugLog.i(TAG, "$name +${atMs}ms")
    }

    private var shellCompositions = 0
    private var shellSections = 0
    private var seedShelves = -1
    private var seedItems = 0

    /**
     * Counts a shell composition and keeps its section count. The shell
     * composes once on the configuration's shape and, where a saved
     * Home lands during the dive, once more on the seed's: the summary
     * must read one or two, never a stream. No log line per call.
     */
    fun noteShell(sections: Int) {
        synchronized(marks) {
            shellCompositions++
            shellSections = sections
        }
    }

    /**
     * The saved Home reaching the shell: when, and how much of it, in
     * counts only. A summary without this mark is a shell that stood on
     * the configuration alone, which is a fact worth seeing plainly.
     */
    fun noteSeedSnapshot(shelves: Int, items: Int) {
        synchronized(marks) {
            seedShelves = shelves
            seedItems = items
        }
        mark(SEED_SNAPSHOT)
    }

    private var reveals = 0
    private var publishesInDive = 0
    private val publishSources = LinkedHashMap<String, Int>()

    /** Counts a reveal composing; the summary must read exactly one. */
    fun noteReveal() {
        val n = synchronized(marks) { ++reveals }
        DebugLog.i(TAG, "reveal #$n +${elapsedMs()}ms")
    }

    /**
     * Counts a publish that lands inside the dive window. No per-publish
     * log line: the proof must never become load of its own. Sources are
     * capped so a stray caller cannot grow the map without bound.
     */
    fun notePublish(source: String) {
        synchronized(marks) {
            if (DIVE_START !in marks || LANDING in marks) return
            publishesInDive++
            if (source in publishSources || publishSources.size < MAX_SOURCES) {
                publishSources[source] = (publishSources[source] ?: 0) + 1
            }
        }
    }

    /** First real Home sections composed; first call wins, like [mark]. */
    fun markSectionsComposed() {
        mark(SECTIONS_COMPOSED)
        logSummary()
    }

    /** The whole timeline so far, one line, for a single summary log. */
    fun summary(): String = synchronized(marks) {
        val line = marks.entries.joinToString(" ") { (name, atMs) -> "$name=+${atMs}ms" }
        val sources = publishSources.entries.joinToString(",") { (k, v) -> "$k=$v" }
        "$line reveals=$reveals publishes-during-dive=$publishesInDive($sources) " +
                "shell-compositions=$shellCompositions shell-sections=$shellSections " +
                "seed-shelves=$seedShelves seed-items=$seedItems"
    }

    fun logSummary() {
        DebugLog.i(TAG, summary())
    }

    private const val TAG = "Opening"
    private const val MAX_MARKS = 20
    private const val MAX_SOURCES = 12
}
