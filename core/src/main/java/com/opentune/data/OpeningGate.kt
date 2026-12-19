package com.opentune.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The opening's one gate: heavy startup work waits behind the mark instead of
 * competing with its first frames. Every wait is capped by the caller's own
 * fallback, and a deep link or a recreate skips the gate outright, so nothing
 * can ever wait on an opening that is not playing.
 */
object OpeningGate {
    /** True while the opening holds the screen; Home holds its swap until it clears. */
    private val _holding = MutableStateFlow(false)
    val holding: StateFlow<Boolean> = _holding

    @Volatile var splashGone = false
        private set
    @Volatile private var opened = false
    private val waiting = mutableListOf<() -> Unit>()

    /** A fresh launch with the opening playing: the gate holds until [open]. */
    fun begin() {
        if (opened) return
        _holding.value = true
    }

    /** No opening this launch (deep link, recreate, reduced motion): nothing waits. */
    fun skip() = open()

    fun onSplashGone() {
        splashGone = true
    }

    /** The opening landed (or was skipped): everything waiting runs, once. */
    fun open() {
        val run: List<() -> Unit>
        synchronized(waiting) {
            if (opened) return
            opened = true
            run = waiting.toList()
            waiting.clear()
        }
        _holding.value = false
        run.forEach { runCatching(it) }
    }

    /**
     * Runs [work] when the opening lands, or at once when it already has.
     * The caller arms its own capped fallback (see Core) so a process that
     * never shows the opening still runs the work.
     */
    fun afterOpening(work: () -> Unit) {
        val now = synchronized(waiting) {
            if (opened) true else {
                waiting += work
                false
            }
        }
        if (now) runCatching(work)
    }
}
