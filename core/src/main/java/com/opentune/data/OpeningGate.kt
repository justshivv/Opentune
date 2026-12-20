package com.opentune.data

import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The opening's one gate: heavy startup work waits behind the mark instead of
 * competing with its first frames. The fallback that force-opens the gate is
 * tied to the opening, not to process start: registration arms it long (a
 * background start may never show an opening), and [begin] re-arms it from
 * the moment the opening takes the screen, so time spent reaching the first
 * frame no longer eats the animation's own budget. A deep link or a
 * recreate skips the gate outright, so nothing can ever wait on an opening
 * that is not playing.
 */
object OpeningGate {
    /** True while the opening holds the screen; Home holds its swap until it clears. */
    private val _holding = MutableStateFlow(false)
    val holding: StateFlow<Boolean> = _holding

    /**
     * True once the full app has composed under the mark and presented
     * frames of its own: the reveal's settle may start. Until then the
     * mark stands motionless, exactly as the splash left it, while the
     * app mounts beneath the opaque field. A skipped opening is ready
     * by definition, so nothing ever waits on a mark that is not playing.
     */
    private val _appReady = MutableStateFlow(false)
    val appReady: StateFlow<Boolean> = _appReady

    /** The app composed under the mark and presented its frames. */
    fun markAppReady() {
        if (_appReady.value) return
        _appReady.value = true
        OpeningTrace.mark(OpeningTrace.APP_READY)
    }

    private val _splashGone = MutableStateFlow(false)

    /** True once the system splash has fully left; the reveal waits on this. */
    val splashGoneFlow: StateFlow<Boolean> = _splashGone

    @Volatile var splashGone = false
        private set
    @Volatile private var opened = false
    private val waiting = mutableListOf<() -> Unit>()

    // Created on first use and only touched under the waiting lock, except
    // for posting and cancelling, which the Handler itself makes safe.
    private var mainHandler: Handler? = null
    private val fallback = Runnable { open() }

    /**
     * A fresh launch with the opening playing: the gate holds until [open],
     * and the fallback is re-armed from here, replacing any earlier arm, so
     * it can only fire well after the animation should have landed.
     */
    fun begin() {
        synchronized(waiting) {
            if (opened) return
            _holding.value = true
        }
        OpeningTrace.mark(OpeningTrace.BEGIN)
        armFallback(BEGIN_FALLBACK_MS)
    }

    /** No opening this launch (deep link, recreate, reduced motion): nothing waits. */
    fun skip() {
        OpeningTrace.mark(OpeningTrace.SKIPPED)
        markAppReady()
        open()
    }

    fun onSplashGone() {
        splashGone = true
        _splashGone.value = true
        OpeningTrace.mark(OpeningTrace.SPLASH_GONE)
    }

    /**
     * Arms (or re-arms) the force-open fallback [ms] from now, replacing any
     * pending arm. Registration arms it long for starts that never show an
     * opening; [begin] re-arms it short once the opening is playing. A gate
     * that has already opened ignores it.
     */
    fun armFallback(ms: Long) {
        synchronized(waiting) {
            if (opened) return
            val handler = mainHandler ?: Handler(Looper.getMainLooper()).also { mainHandler = it }
            handler.removeCallbacks(fallback)
            handler.postDelayed(fallback, ms)
        }
    }

    /**
     * The opening landed (or was skipped): the gate opens once, holding
     * clears at once, and the waiting work runs as separate main-looper
     * tasks in registration order — each posted only after the one before
     * it ran, so frames and input already queued get their turn between
     * items instead of the whole backlog landing as one burst on the
     * landing frame.
     */
    fun open() {
        val run: List<() -> Unit>
        val handler: Handler?
        synchronized(waiting) {
            if (opened) return
            opened = true
            run = waiting.toList()
            waiting.clear()
            handler = mainHandler
        }
        handler?.removeCallbacks(fallback)
        _holding.value = false
        // Landing implies the app is on screen; a late readiness signal
        // after a capped hold must not leave the gate half-armed. Set
        // directly, not via markAppReady: the trace must not claim a
        // readiness that never arrived.
        _appReady.value = true
        OpeningTrace.mark(OpeningTrace.GATE_OPEN)
        if (run.isEmpty()) return
        val main = handler ?: Handler(Looper.getMainLooper())
        postWaiting(main, run, 0)
    }

    private fun postWaiting(handler: Handler, run: List<() -> Unit>, index: Int) {
        if (index >= run.size) return
        handler.post {
            runCatching(run[index])
            postWaiting(handler, run, index + 1)
        }
    }

    /**
     * Runs [work] when the opening lands, or at once on the caller's thread
     * when it already has. Work registered before the gate opens runs on
     * the main thread, one item per looper task (see [open]).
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

    /** From [begin] to force-open: a slow first frame, the reveal's whole
     *  capped readiness hold and the animation itself fit inside it, so
     *  the fallback can only fire when the opening is truly stuck — never
     *  mid-hold or mid-dive, where it would release deferred work into
     *  the animation's own frames. */
    private const val BEGIN_FALLBACK_MS = 6_500L
}
