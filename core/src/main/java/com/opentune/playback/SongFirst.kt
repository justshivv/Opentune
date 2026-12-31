package com.opentune.playback

import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * The song being waited for goes before downloads. Three songs downloading take nine connections,
 * and their lookups queue for the same one-at-a-time YouTube steps as the player's: a song that
 * had to load then stood still for as long as the downloads ran. While the player waits for its
 * song, downloads hold where they are, for [MAX_HOLD_MS] at most, so a song that can't load
 * at all doesn't stop them for good.
 */
internal object SongFirst {
    const val MAX_HOLD_MS = 30_000L
    private const val STEP_MS = 100L

    /** When the player started waiting (elapsedRealtime), or 0 while it isn't. */
    @Volatile private var since = 0L
    internal var now: () -> Long = SystemClock::elapsedRealtime

    /**
     * Whether the player here has a song on, playing or loading, told on every change of it. The
     * system's own answer is about sound: with the volume at nothing and the screen off, some
     * phones hold the app's output back after a minute and say that nothing plays.
     */
    @Volatile var playing = false
        internal set

    /** Told on every change of the player: whether it is stopped waiting for a song from the network. */
    fun waiting(on: Boolean) {
        if (!on) since = 0L else if (since == 0L) since = now().coerceAtLeast(1L)
    }

    /** Whether downloads should hold right now. */
    val holds: Boolean get() = since.let { it != 0L && now() - it < MAX_HOLD_MS }

    /** Between steps of a download. */
    suspend fun await() { while (holds) delay(STEP_MS) }

    /** Between two reads of a download's own thread; an interrupt (a cancelled download) ends it. */
    fun block() { while (holds) Thread.sleep(STEP_MS) }
}
