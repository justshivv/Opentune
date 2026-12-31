package com.opentune.ui.components

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/*
 * Motion drawn only when it can be seen. A song playing used to redraw the screen on every frame
 * for a bar that moves a few pixels a second and lights that take a minute to cross it, and the
 * phone drew sixty frames a second for as long as music played.
 */

/**
 * Between steps of what drifts slowly: a cover inside its frame moves about a quarter of a pixel
 * in one, and wide, soft lights a pixel or two of a fade hundreds wide.
 */
internal const val DRIFT_MS = 64L

/**
 * Waits for the frame a slow drift takes its next step on, [stepMs] apart, and gives its time.
 * Steps are counted on one clock for the whole app, so drifts shown together move on the
 * same frame instead of each asking for one of its own.
 */
internal suspend fun driftFrame(stepMs: Long): Long {
    // Awake a little before the step is due, so drifts woken together ask for the same frame.
    delay(stepMs - (SystemClock.uptimeMillis() + FRAME_LEAD_MS) % stepMs)
    return withFrameNanos { it }
}

private const val FRAME_LEAD_MS = 4L

/**
 * [value] (0 to 1) in [steps] steps, for a line that creeps along with the song: whoever
 * draws it is told only when it has moved far enough to look any different. [steps] is read
 * as state, so it can follow the size of what is drawn; 0 passes the value on as it is.
 */
@Composable
internal fun rememberStepped(steps: () -> Int, value: () -> Float): () -> Float {
    val read by rememberUpdatedState(value)
    val count by rememberUpdatedState(steps)
    val shown = remember { derivedStateOf { stepped(read(), count()) } }
    return remember { { shown.value } }
}

internal fun stepped(value: Float, steps: Int): Float = if (steps <= 0 || !value.isFinite()) value else (value * steps).roundToInt() / steps.toFloat()
