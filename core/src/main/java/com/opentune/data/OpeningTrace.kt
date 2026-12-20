package com.opentune.data

import android.os.Build
import android.os.Process
import android.os.SystemClock

/**
 * The opening's proof instrument: one timestamped line per milestone of a
 * cold start, so a slow opening is measured instead of argued about.
 * Times are milliseconds since the process started (the platform's own
 * start stamp where it offers one), so the lines read as one timeline:
 * process, first frame, app mounted, app ready, dive, landing.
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
    const val FIRST_FRAME = "first-frame"
    const val SPLASH_GONE = "splash-gone"
    const val APP_MOUNTED = "app-mounted"
    const val APP_READY = "app-ready"
    const val READY_CAP = "ready-cap"
    const val SETTLE_START = "settle-start"
    const val DIVE_START = "dive-start"
    const val LANDING = "landing"
    const val GATE_OPEN = "gate-open"

    private val marks = LinkedHashMap<String, Long>()

    /**
     * The process's start on the elapsed-realtime clock. Android 7 and
     * later report it directly; older versions fall back to this object's
     * first touch, which understates the process age but keeps every
     * later gap exact.
     */
    private val processStartMs: Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) Process.getStartElapsedRealtime()
        else SystemClock.elapsedRealtime()

    /** Records [name] at its first occurrence and logs it on the timeline. */
    fun mark(name: String) {
        val atMs = SystemClock.elapsedRealtime() - processStartMs
        val first = synchronized(marks) {
            if (name in marks || marks.size >= MAX_MARKS) false
            else {
                marks[name] = atMs
                true
            }
        }
        if (first) DebugLog.i(TAG, "$name +${atMs}ms")
    }

    /** The whole timeline so far, one line, for a single summary log. */
    fun summary(): String = synchronized(marks) {
        marks.entries.joinToString(" ") { (name, atMs) -> "$name=+${atMs}ms" }
    }

    private const val TAG = "Opening"
    private const val MAX_MARKS = 16
}
