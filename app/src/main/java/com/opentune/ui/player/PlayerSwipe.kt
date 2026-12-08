package com.opentune.ui.player

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.pointer.util.addPointerInputChange
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * The finger's own speed along the player, from its steps: every sample the touch panel took,
 * the history each batched move carries included, timed by the panel, and each step measured
 * within one event, so the card's own motion between events isn't in it. The drag's velocity
 * is measured in the player card, which moves: it grows up under the finger while the player
 * opens, and a quick flick down then read as slow, or as upward.
 *
 * A phone hands the app one move a frame with the samples since the last as its history; read
 * one point a move, a 120 Hz screen gives a short flick only a handful of points. The speed is
 * the slope at the last sample of a curve fitted through the last [HORIZON_MS] of them, as
 * Android's own tracker has it.
 */
internal class FingerSpeed {
    private val times = LongArray(CAPACITY)
    private val ys = FloatArray(CAPACITY)
    private var count = 0
    private var head = 0
    private var y = 0f
    private var lastMove = 0L
    private var liftedAt = -1L

    fun down(change: PointerInputChange) {
        count = 0
        head = 0
        y = 0f
        liftedAt = -1L
        lastMove = change.uptimeMillis
        add(change.uptimeMillis, 0f)
    }

    /** One event's samples, oldest first, then the event's own; a lift notes when. */
    fun add(change: PointerInputChange) {
        if (!change.pressed) {
            liftedAt = change.uptimeMillis
            // The lift's own place is where the last move left it on every phone tried; a
            // lift a little further on still counts.
            val dy = change.positionChangeIgnoreConsumed().y
            if (dy != 0f) {
                y += dy
                add(change.uptimeMillis, y)
                lastMove = change.uptimeMillis
            }
            return
        }
        val from = change.previousPosition.y
        val base = y
        for (h in change.historical) add(h.uptimeMillis, base + (h.position.y - from))
        y = base + (change.position.y - from)
        add(change.uptimeMillis, y)
        lastMove = change.uptimeMillis
    }

    private fun add(t: Long, at: Float) {
        // Several samples at one time (a resampled point on a real one): the latest stands.
        if (count > 0 && times[(head - 1 + CAPACITY) % CAPACITY] == t) {
            ys[(head - 1 + CAPACITY) % CAPACITY] = at
            return
        }
        times[head] = t
        ys[head] = at
        head = (head + 1) % CAPACITY
        if (count < CAPACITY) count++
    }

    /** Px per second, down positive; none when the finger was held still before lifting. */
    fun velocity(): Float {
        if (count < 2) return 0f
        val last = (head - 1 + CAPACITY) % CAPACITY
        val end = times[last]
        if (liftedAt >= 0 && liftedAt - lastMove > STOPPED_MS) return 0f
        // The samples in the window, newest first, as times before the last one (ms) and places.
        val ts = DoubleArray(count)
        val ps = DoubleArray(count)
        var n = 0
        for (i in 0 until count) {
            val k = (last - i + CAPACITY) % CAPACITY
            val dt = (times[k] - end).toDouble()
            if (-dt > HORIZON_MS) break
            // A gap this long means the finger stopped there; what came before isn't this flick.
            if (n > 0 && ts[n - 1] - dt > STOPPED_MS) break
            ts[n] = dt
            ps[n] = ys[k].toDouble()
            n++
        }
        if (n < 2) return 0f
        return (slope(ts, ps, n) * 1_000.0).toFloat()
    }

    private companion object {
        const val CAPACITY = 64
        const val HORIZON_MS = 100.0
        const val STOPPED_MS = 40L
    }
}

/**
 * The slope at t = 0 of a least-squares quadratic through the first [n] points (a straight
 * line when there are only two, or the quadratic can't be solved).
 */
private fun slope(t: DoubleArray, p: DoubleArray, n: Int): Double {
    var s0 = 0.0; var s1 = 0.0; var s2 = 0.0; var s3 = 0.0; var s4 = 0.0
    var sp = 0.0; var stp = 0.0; var st2p = 0.0
    for (i in 0 until n) {
        val x = t[i]
        val x2 = x * x
        s0 += 1.0; s1 += x; s2 += x2; s3 += x2 * x; s4 += x2 * x2
        sp += p[i]; stp += x * p[i]; st2p += x2 * p[i]
    }
    fun line(): Double {
        val d = s0 * s2 - s1 * s1
        return if (abs(d) < 1e-9) 0.0 else (s0 * stp - s1 * sp) / d
    }
    if (n < 3) return line()
    // Normal equations for p = a + b·t + c·t²; b is the slope at t = 0, the last sample.
    val det = s0 * (s2 * s4 - s3 * s3) - s1 * (s1 * s4 - s3 * s2) + s2 * (s1 * s3 - s2 * s2)
    if (abs(det) < 1e-6) return line()
    val detB = s0 * (stp * s4 - s3 * st2p) - sp * (s1 * s4 - s3 * s2) + s2 * (s1 * st2p - stp * s2)
    return detB / det
}

/** Why a swipe down on the player closed it, or [NONE]. */
internal enum class CloseRule(val label: String) {
    DISTANCE("distance"),
    SPEED("speed"),
    FLICK("flick"),
    NONE("none"),
}

/**
 * Whether a swipe down that let go [distancePx] down, moving at [speedPxS], closes the player:
 * past the line ([dismissPx]); fast ([CLOSE_SPEED_PX_S], as before); or a short quick flick,
 * moving at least [FLICK_MIN_DP_S] as it let go, that carried on at that speed and slowing as a
 * fling does would have gone past the line (as Material's sheets settle a flick).
 */
internal fun closeRule(distancePx: Float, speedPxS: Float, dismissPx: Float, density: Float): CloseRule = when {
    distancePx > dismissPx -> CloseRule.DISTANCE
    speedPxS > CLOSE_SPEED_PX_S -> CloseRule.SPEED
    speedPxS >= FLICK_MIN_DP_S * density && distancePx + speedPxS * FLICK_CARRY_S > dismissPx -> CloseRule.FLICK
    else -> CloseRule.NONE
}

internal const val CLOSE_SPEED_PX_S = 2_000f
/** A flick slower than this as it lets go doesn't count as one: the finger was easing off. */
internal const val FLICK_MIN_DP_S = 300f
/** How far a flick is taken to carry on, in seconds of its speed as it let go. */
internal const val FLICK_CARRY_S = 0.35f

/** How a swipe on the player ended. */
internal class SwipeEnd(
    /** Measured in the player card, px per second down. */
    val velocity: Float,
    /** The finger's own, px per second down. */
    val finger: Float,
    val ms: Long,
    /** Taken before the part under the finger saw it ([PlayerSwipe.earlyAt]). */
    val early: Boolean,
    /** Ended by something other than the finger lifting (taken away, the player gone). */
    val cancelled: Boolean,
)

/**
 * The player's swipe: up and down anywhere on it, past the touch slop. Where [earlyAt] says so
 * (no list under the finger, or lyrics that follow the song), a swipe that is clearly down (past the slop, more down than
 * sideways) is taken before the parts under the finger see it, as a native sheet's parent
 * intercepts: a flick down that began on the cover, the seek bar or a button closes the
 * player instead of going to the cover's sideways skip or the bar's scrub, which took it when
 * its first move (a frame's worth of samples, or two) had gone a slop sideways as well. Any
 * other vertical swipe is taken after the parts have had their look, as a plain vertical drag.
 *
 * The callbacks are read at each gesture, so they're set afresh on every composition.
 */
internal class PlayerSwipe {
    var earlyAt: (Offset) -> Boolean = { false }
    var onStart: (Offset) -> Unit = {}
    var onDelta: (Float) -> Unit = {}
    var onStop: (SwipeEnd) -> Unit = {}
    /** A part under the finger took a swipe that went on clearly down: from, and how far it went. */
    var onTaken: (Offset, Offset) -> Unit = { _, _ -> }
    /**
     * Whether the rest of a swipe a part took, from here, now goes to the player as it moves
     * down: the lyrics, scrolled back by it as far as they go.
     */
    var handOverAt: (Offset) -> Boolean = { false }
    val speed = FingerSpeed()
}

/**
 * What the lyrics tell the player's swipe, set by them while they're shown: a swipe down on
 * them is the player's while the lines follow the song or can't go back any further, and the
 * lines' own once someone is looking through them (dragged up away from the line being sung).
 */
class LyricsReach {
    /** A swipe down here goes to the player first. */
    var swipeDownIsPlayers: () -> Boolean = { true }
    /** Scrolled back as far as they go: a drag down that they took goes on as the player's. */
    var atTop: () -> Boolean = { true }
    /** Where they are, in root coordinates; null while they aren't there. */
    var bounds: Rect? = null

    fun reset() {
        swipeDownIsPlayers = { true }
        atTop = { true }
    }
}

internal fun Modifier.playerSwipe(swipe: PlayerSwipe, enabled: Boolean): Modifier =
    if (!enabled) this else pointerInput(swipe) { detectPlayerSwipe(swipe) }

private suspend fun PointerInputScope.detectPlayerSwipe(swipe: PlayerSwipe) {
    val tracker = VelocityTracker()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        val slop = viewConfiguration.touchSlop
        val early = swipe.earlyAt(down.position)
        tracker.resetTracking()
        tracker.addPointerInputChange(down)
        swipe.speed.down(down)
        var pointer = down.id
        var total = Offset.Zero
        var overSlop: Float
        var claimedEarly = false
        // Until it's a swipe.
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == pointer } ?: return@awaitEachGesture
            // Lifted within the slop (a tap), or taken by something over the player.
            if (!change.pressed || change.isConsumed) return@awaitEachGesture
            tracker.addPointerInputChange(change)
            swipe.speed.add(change)
            total += change.positionChangeIgnoreConsumed()
            if (early && total.y >= slop && total.y >= abs(total.x)) {
                change.consume()
                overSlop = total.y - slop
                claimedEarly = true
                break
            }
            // The same move, once the parts under the finger have seen it.
            val after = awaitPointerEvent(PointerEventPass.Main).changes.firstOrNull { it.id == pointer }
                ?: return@awaitEachGesture
            if (after.isConsumed) {
                // A part took it: the swipe is theirs. Watched to its end, untouched, for the log,
                // unless it's the lyrics and a drag down has taken them back as far as they go:
                // from there on the drag is the player's, as a sheet's list hands over at its top.
                var moved = total
                var handed: PointerInputChange? = null
                while (true) {
                    val c = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == pointer } ?: break
                    val step = c.positionChangeIgnoreConsumed()
                    if (c.pressed && !c.isConsumed && step.y > 0f && step.y >= abs(step.x) && swipe.handOverAt(down.position)) {
                        handed = c
                        break
                    }
                    moved += step
                    if (!c.pressed) break
                }
                if (handed == null) {
                    if (moved.y >= TAKEN_LOG_DP.dp.toPx() && moved.y >= abs(moved.x)) swipe.onTaken(down.position, moved)
                    return@awaitEachGesture
                }
                // Taken from the part (its drag ends there, with no fling), the swipe starts here.
                handed.consume()
                tracker.resetTracking()
                tracker.addPointerInputChange(handed)
                swipe.speed.down(handed)
                overSlop = handed.positionChangeIgnoreConsumed().y
                break
            }
            if (abs(total.y) >= slop) {
                after.consume()
                overSlop = total.y - sign(total.y) * slop
                break
            }
        }
        swipe.onStart(down.position)
        if (overSlop != 0f) swipe.onDelta(overSlop)
        var lifted = false
        var endedAt = down.uptimeMillis
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == pointer } ?: break
                // Taken by something over the player: the swipe ends where it is.
                if (change.isConsumed) break
                endedAt = change.uptimeMillis
                tracker.addPointerInputChange(change)
                swipe.speed.add(change)
                if (!change.pressed) {
                    change.consume()
                    // Another finger still down carries the swipe on, as a drag does.
                    val other = event.changes.firstOrNull { it.pressed && !it.isConsumed }
                    if (other != null) {
                        pointer = other.id
                        continue
                    }
                    lifted = true
                    break
                }
                val dy = change.positionChangeIgnoreConsumed().y
                change.consume()
                if (dy != 0f) swipe.onDelta(dy)
            }
        } finally {
            val max = viewConfiguration.maximumFlingVelocity
            swipe.onStop(
                SwipeEnd(
                    velocity = if (lifted) tracker.calculateVelocity().y.coerceIn(-max, max) else 0f,
                    finger = if (lifted) swipe.speed.velocity().coerceIn(-max, max) else 0f,
                    ms = endedAt - down.uptimeMillis,
                    early = claimedEarly,
                    cancelled = !lifted,
                )
            )
        }
    }
}

/** A part's own swipe that went on this far down is logged as one meant for the player. */
private const val TAKEN_LOG_DP = 48

/**
 * The sideways drag of a part on the player (the cover's skip, the seek bar's scrub): it starts
 * once the finger has gone the touch slop sideways and more sideways than up or down, so a swipe
 * down that wanders sideways goes to the player instead. Otherwise as
 * [androidx.compose.foundation.gestures.detectHorizontalDragGestures]: [onDragStart] where the
 * slop was crossed, then [onDrag] with each step (the first past the slop), and taken (consumed)
 * by [onDrag] as it chooses.
 */
internal suspend fun PointerInputScope.detectSidewaysDrag(
    onDragStart: (Offset) -> Unit = {},
    onDragEnd: () -> Unit = {},
    onDragCancel: () -> Unit = {},
    onDrag: (change: PointerInputChange, dragAmount: Float) -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val slop = viewConfiguration.touchSlop
        var total = Offset.Zero
        var start: PointerInputChange? = null
        while (start == null) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if (change.isConsumed || !change.pressed) return@awaitEachGesture
            total += change.positionChangeIgnoreConsumed()
            if (abs(total.x) >= slop && abs(total.x) > abs(total.y)) {
                start = change
            } else {
                // Taken by the player's own swipe (or a list) once they've seen it.
                awaitPointerEvent(PointerEventPass.Final)
                if (change.isConsumed) return@awaitEachGesture
            }
        }
        val first = start
        onDragStart(first.position)
        onDrag(first, total.x - sign(total.x) * slop)
        if (!first.isConsumed) first.consume()
        val done = horizontalDrag(first.id) { onDrag(it, it.positionChangeIgnoreConsumed().x) }
        if (done) onDragEnd() else onDragCancel()
    }
}

/**
 * Where on the player things are, by name, for the swipe's log line: the parts that
 * [swipeRegion] marks, in root coordinates, gone with the part.
 */
internal class SwipeRegions {
    private val rects = LinkedHashMap<String, Rect>()

    fun set(name: String, rect: Rect) { rects[name] = rect }
    fun remove(name: String) { rects.remove(name) }

    /** The smallest marked part at [root], or "background". */
    fun at(root: Offset): String =
        rects.entries.filter { it.value.contains(root) }.minByOrNull { it.value.width * it.value.height }?.key ?: "background"
}

/** Marks this part as [name] for the log; while not [on] (a page kept built out of sight), it isn't there. */
internal fun Modifier.swipeRegion(regions: SwipeRegions, name: String, on: Boolean = true): Modifier =
    if (on) this then SwipeRegionElement(regions, name) else this

private data class SwipeRegionElement(val regions: SwipeRegions, val name: String) : ModifierNodeElement<SwipeRegionNode>() {
    override fun create() = SwipeRegionNode(regions, name)
    override fun update(node: SwipeRegionNode) {
        if (node.name != name || node.regions !== regions) node.regions.remove(node.name)
        node.regions = regions
        node.name = name
    }
}

private class SwipeRegionNode(var regions: SwipeRegions, var name: String) : Modifier.Node(), GlobalPositionAwareModifierNode {
    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        if (coordinates.isAttached) regions.set(name, coordinates.boundsInRoot())
    }

    override fun onDetach() = regions.remove(name)
}

/**
 * The debug log's line for a swipe down on the player, for "Copy log": where it started, how
 * far and fast it went, and what came of it. No song, no account, nothing personal.
 */
internal fun swipeLogLine(
    region: String,
    pane: String,
    early: Boolean,
    distancePx: Float,
    ms: Long,
    end: SwipeEnd,
    rule: CloseRule,
    result: String,
    density: Float,
): String = buildString {
    append("swipe down from ").append(region).append(" on ").append(pane)
    append(if (early) ", taken first" else ", taken after the parts")
    append(": ").append((distancePx / density).roundToInt()).append(" dp in ").append(ms).append(" ms")
    append(", card ").append(end.velocity.roundToInt()).append(" px/s")
    append(", finger ").append(end.finger.roundToInt()).append(" px/s")
    append(" (").append((maxOf(end.velocity, end.finger) / density).roundToInt()).append(" dp/s)")
    if (end.cancelled) append(", cancelled")
    append(" -> ").append(result)
    if (rule != CloseRule.NONE) append(" (").append(rule.label).append(')')
}

/** The log line for a swipe down a part of the player took for its own. */
internal fun takenLogLine(region: String, pane: String, moved: Offset, density: Float): String =
    "swipe down from $region on $pane taken by the $region: ${(moved.y / density).roundToInt()} dp down, " +
        "${(abs(moved.x) / density).roundToInt()} dp sideways -> not closed"

internal const val SWIPE_LOG_TAG = "PlayerSwipe"
