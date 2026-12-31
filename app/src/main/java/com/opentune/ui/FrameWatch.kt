package com.opentune.ui

import android.app.Activity
import android.app.ActivityManager
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.Window
import com.opentune.data.HangWatch

/**
 * Notes in the app's log when the screen ran slowly for a while, and what the time went to: the
 * app's own drawing, the phone's graphics, or a busy processor. [HangWatch] only sees the main
 * thread stop altogether; an app that stutters for minutes left no trace of it.
 *
 * Android reports each frame it drew anyway; nothing is drawn for this, and nothing is written
 * while the screen keeps up.
 */
object FrameWatch {
    private const val EVERY_MS = 20_000L
    private const val MS = 1_000_000L

    private var thread: HandlerThread? = null
    private var watched: Pair<Activity, Window.OnFrameMetricsAvailableListener>? = null

    fun watch(activity: Activity) {
        if (watched != null) return
        val t = thread ?: HandlerThread("frame-watch", Process.THREAD_PRIORITY_BACKGROUND).also { it.start(); thread = it }
        val memory = activity.getSystemService(ActivityManager::class.java)
        var stretch = FrameStretch()
        var since = SystemClock.elapsedRealtime()
        var cpu = Process.getElapsedCpuTime()
        var collected = gcMs()
        val listener = Window.OnFrameMetricsAvailableListener { _, m, _ ->
            // The first frame of a new screen is always slow; it says nothing.
            if (m.getMetric(FrameMetrics.FIRST_DRAW_FRAME) != 1L) {
                fun ms(id: Int) = m.getMetric(id) / MS
                stretch.add(
                    total = ms(FrameMetrics.TOTAL_DURATION),
                    waited = ms(FrameMetrics.UNKNOWN_DELAY_DURATION),
                    app = ms(FrameMetrics.INPUT_HANDLING_DURATION) + ms(FrameMetrics.ANIMATION_DURATION) +
                        ms(FrameMetrics.LAYOUT_MEASURE_DURATION) + ms(FrameMetrics.DRAW_DURATION),
                    graphics = ms(FrameMetrics.SYNC_DURATION) + ms(FrameMetrics.COMMAND_ISSUE_DURATION) + ms(FrameMetrics.SWAP_BUFFERS_DURATION),
                )
            }
            val now = SystemClock.elapsedRealtime()
            val passed = now - since
            if (passed < EVERY_MS) return@OnFrameMetricsAvailableListener
            val cpuNow = Process.getElapsedCpuTime()
            val gcNow = gcMs()
            stretch.report()?.let { frames ->
                val low = runCatching { ActivityManager.MemoryInfo().also { memory.getMemoryInfo(it) } }.getOrNull()
                HangWatch.slow(
                    "Slow for ${passed / 1000} s: $frames; processor ${(cpuNow - cpu) * 100 / passed}% of one core, " +
                        "memory tidying ${gcNow - collected} ms, phone memory free ${low?.let { it.availMem shr 20 } ?: "?"} MB${if (low?.lowMemory == true) " (low)" else ""}",
                )
            }
            stretch = FrameStretch(); since = now; cpu = cpuNow; collected = gcNow
        }
        runCatching { activity.window.addOnFrameMetricsAvailableListener(listener, Handler(t.looper)) }
            .onSuccess { watched = activity to listener }
    }

    fun unwatch(activity: Activity) {
        val (on, listener) = watched ?: return
        if (on !== activity) return
        watched = null
        runCatching { activity.window.removeOnFrameMetricsAvailableListener(listener) }
    }

    private fun gcMs(): Long = Debug.getRuntimeStat("art.gc.gc-time")?.toLongOrNull() ?: 0
}

/** The frames of one stretch of time, in ms: how many came late, and where the late ones spent it. */
internal class FrameStretch {
    private var frames = 0
    private var late = 0
    private var worst = 0L
    private var waited = 0L
    private var app = 0L
    private var graphics = 0L

    fun add(total: Long, waited: Long, app: Long, graphics: Long) {
        frames++
        if (total < LATE_MS) return
        late++
        worst = maxOf(worst, total)
        this.waited += waited; this.app += app; this.graphics += graphics
    }

    /** What to say of it, or null when the screen kept up. */
    fun report(): String? {
        if (worst < STUCK_MS && (late < FEW || late * 10 < frames)) return null
        return "$late of $frames frames late, the worst $worst ms; a late one waited ${waited / late} ms for the main thread, " +
            "took ${app / late} ms in the app and ${graphics / late} ms in graphics"
    }

    private companion object {
        /** From here a frame is seen to be missing. */
        const val LATE_MS = 34L
        /** One frame this late is worth a line by itself. */
        const val STUCK_MS = 400L
        const val FEW = 20
    }
}
