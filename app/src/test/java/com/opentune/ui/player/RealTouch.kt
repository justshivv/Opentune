package com.opentune.ui.player

import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.MainTestClock

/**
 * Touches as a phone delivers them, straight into the Compose view: the touch panel samples
 * the finger at [touchHz], and the samples between two frames reach the app together as one
 * move with the earlier ones as its history, once a frame at [frameHz]. The test rule's own
 * touch injection sends one sample per event, which no phone does.
 */
internal class RealTouch(private val root: View, private val clock: MainTestClock) {
    private var now = SystemClock.uptimeMillis() + 1_000L
    private var clockAt = 0.0

    /**
     * A finger put down at [from], moved to [to] over [durationMs] and lifted, moving all the
     * way. [firstMoveAfterMs] holds the first move back that long after the touch (a long
     * first frame, or a panel that only reports a move past its own small dead zone), so it
     * arrives as one larger step. [holdMs] keeps the finger still at [to] before lifting.
     */
    fun swipe(
        from: Offset,
        to: Offset,
        durationMs: Long,
        touchHz: Int = 240,
        frameHz: Int = 120,
        firstMoveAfterMs: Long = 0L,
        holdMs: Long = 0L,
        easing: (Float) -> Float = { it },
    ) = drag(durationMs, touchHz, frameHz, firstMoveAfterMs, holdMs) { from + (to - from) * easing(it) }

    /** Through [points] in turn, at an even pace. */
    fun path(points: List<Offset>, durationMs: Long, holdMs: Long = 0L) = drag(durationMs, holdMs = holdMs) { k ->
        val legs = points.size - 1
        val i = (k * legs).toInt().coerceAtMost(legs - 1)
        val f = k * legs - i
        points[i] + (points[i + 1] - points[i]) * f
    }

    /** A finger along [at] (0 at the touch, 1 at the lift). */
    fun drag(
        durationMs: Long,
        touchHz: Int = 240,
        frameHz: Int = 120,
        firstMoveAfterMs: Long = 0L,
        holdMs: Long = 0L,
        at: (Float) -> Offset,
    ) {
        val from = at(0f)
        val to = at(1f)
        val down = now
        send(MotionEvent.ACTION_DOWN, down, listOf(0.0 to from), down)
        val step = 1_000.0 / touchHz
        val frame = 1_000.0 / frameHz
        val samples = generateSequence(step) { it + step }.takeWhile { it <= durationMs + 0.01 }
            .map { t -> t to at((t / durationMs).toFloat().coerceAtMost(1f)) }
            .toList()
        var sent = 0
        var f = frame
        while (sent < samples.size) {
            val batch = samples.drop(sent).takeWhile { it.first <= f + 0.01 }
            if (batch.isNotEmpty() && f >= firstMoveAfterMs) {
                advanceTo(f)
                send(MotionEvent.ACTION_MOVE, down, batch, down + batch.last().first.toLong())
                sent += batch.size
            } else if (batch.isEmpty() && f > durationMs + frame) break
            f += frame
        }
        val end = samples.lastOrNull()?.first ?: 0.0
        if (holdMs > 0) advanceTo(end + holdMs)
        val upAt = end + holdMs + 1.0
        advanceTo(upAt)
        send(MotionEvent.ACTION_UP, down, listOf(upAt to to), down + upAt.toLong())
        now = down + upAt.toLong() + 50L
        clockAt = 0.0
    }

    /** A tap: down and up [ms] apart, wobbling [wobble] on the way. */
    fun tap(at: Offset, ms: Long = 60L, wobble: Offset = Offset(0f, 2f)) {
        val down = now
        send(MotionEvent.ACTION_DOWN, down, listOf(0.0 to at), down)
        advanceTo(ms / 2.0)
        send(MotionEvent.ACTION_MOVE, down, listOf(ms / 2.0 to at + wobble), down + ms / 2)
        advanceTo(ms.toDouble())
        send(MotionEvent.ACTION_UP, down, listOf(ms.toDouble() to at + wobble), down + ms)
        now = down + ms + 50L
        clockAt = 0.0
    }

    /** A long press: held still at [at] for [ms], the panel still reporting it each frame, then lifted. */
    fun longPress(at: Offset, ms: Long = 700L) = drag(ms) { at }

    private fun advanceTo(t: Double) {
        val by = (t - clockAt).toLong()
        if (by > 0) {
            clock.advanceTimeBy(by)
            clockAt += by
        }
    }

    private fun send(action: Int, downTime: Long, samples: List<Pair<Double, Offset>>, eventTime: Long) {
        val props = arrayOf(MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER })
        fun coords(o: Offset) = arrayOf(MotionEvent.PointerCoords().apply { x = o.x; y = o.y; pressure = 1f; size = 1f })
        val first = samples.first()
        val event = MotionEvent.obtain(
            downTime, downTime + first.first.toLong(), action, 1, props, coords(first.second),
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0,
        )
        for ((t, o) in samples.drop(1)) event.addBatch(downTime + t.toLong(), coords(o), 0)
        check(event.eventTime == eventTime) { "event at ${event.eventTime}, meant $eventTime" }
        check(event.historySize == samples.size - 1) { "history of ${event.historySize}" }
        root.dispatchTouchEvent(event)
        event.recycle()
    }

    companion object {
        /** The Compose view in [decor], whose own coordinates are the compose root's. */
        fun composeView(decor: View): View {
            fun find(view: View): View? {
                if (view.javaClass.simpleName == "AndroidComposeView") return view
                if (view is ViewGroup) for (i in 0 until view.childCount) find(view.getChildAt(i))?.let { return it }
                return null
            }
            return requireNotNull(find(decor)) { "no Compose view" }
        }
    }
}
