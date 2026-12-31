package com.opentune.data

import android.os.Handler
import android.os.Looper
import android.view.Choreographer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The opening's one gate: heavy startup work waits behind the mark instead of
 * competing with its first frames. The fallback that force-opens the gate is
 * tied to the opening, not to process start: registration arms it for a start
 * that may never show an opening, and [begin] re-arms it from the moment the
 * opening takes the screen, so time spent reaching the first frame no longer
 * eats the animation's own budget. A deep link or a recreate skips the gate
 * outright, the TV and the watch skip it in Core.init (no opening ever plays
 * there), and a background start that begins playing opens it from the
 * playback service — so nothing can ever wait on an opening that is not
 * playing.
 */
object OpeningGate {
    /** True while the opening holds the screen; Home holds its swap until it clears. */
    private val _holding = MutableStateFlow(false)
    val holding: StateFlow<Boolean> = _holding

    @Volatile private var opened = false

    /** The opening began in this process: a background start must not pre-empt it. */
    @Volatile private var begun = false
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
            begun = true
            _holding.value = true
        }
        OpeningTrace.mark(OpeningTrace.BEGIN)
        armFallback(BEGIN_FALLBACK_MS)
    }

    /** No opening this launch (deep link, recreate, reduced motion, TV, watch): nothing waits. */
    fun skip() {
        OpeningTrace.mark(OpeningTrace.SKIPPED)
        open()
    }

    /**
     * Playback is starting with no opening ahead of it — a media button, the
     * widget, another device handing this one a song. The deferred work the
     * player is about to need (the resolver first) must not sit behind an
     * opening that is not coming, so the gate opens now. When the opening
     * did begin, this does nothing: the service starting under the mark is
     * the ordinary launch, and the gate keeps its hold until landing.
     */
    fun openForBackgroundStart() {
        open(onlyIfNotBegun = true)
    }

    /**
     * Arms (or re-arms) the force-open fallback [ms] from now, replacing any
     * pending arm. Registration arms it for starts that never show an
     * opening; [begin] re-arms it once the opening is playing. A gate that
     * has already opened ignores it.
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
     * The opening landed (or was skipped): the gate opens once and holding
     * clears at once, so Home's swap is never delayed by the queue. The
     * waiting work itself starts after the next frame — a skip in onCreate
     * used to post the whole backlog ahead of the first frame, and the
     * first tasks ran in front of it — then runs as separate main-looper
     * tasks in registration order, each posted only after the one before it
     * ran, so frames and input already queued get their turn between items
     * instead of the whole backlog landing as one burst. A start with no
     * frame coming (the process is in the background) is capped: the queue
     * starts anyway after [FRAME_WAIT_CAP_MS], whichever comes first.
     */
    fun open() {
        open(onlyIfNotBegun = false)
    }

    private fun open(onlyIfNotBegun: Boolean) {
        val run: List<() -> Unit>
        val handler: Handler?
        synchronized(waiting) {
            if (opened || (onlyIfNotBegun && begun)) return
            opened = true
            run = waiting.toList()
            waiting.clear()
            handler = mainHandler
        }
        handler?.removeCallbacks(fallback)
        _holding.value = false
        OpeningTrace.mark(OpeningTrace.GATE_OPEN)
        if (run.isEmpty()) return
        val main = handler ?: Handler(Looper.getMainLooper())
        val started = AtomicBoolean(false)

        fun start() {
            if (started.compareAndSet(false, true)) postWaiting(main, run, 0)
        }
        // Registered on the main thread, where the Choreographer lives;
        // the cap beside it is the honest bound for a frameless start.
        main.post {
            Choreographer.getInstance().postFrameCallback { start() }
            main.postDelayed({ start() }, FRAME_WAIT_CAP_MS)
        }
    }

    private fun postWaiting(handler: Handler, run: List<() -> Unit>, index: Int) {
        if (index >= run.size) return
        handler.post {
            // One item failing never stops the rest, but it is no longer
            // silent: a deferred init that died used to surface only as a
            // feature quietly missing for the session.
            runCatching(run[index]).onFailure { DebugLog.w("OpeningGate", "Deferred startup work failed", it) }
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
        if (now) runCatching(work).onFailure { DebugLog.w("OpeningGate", "Deferred startup work failed", it) }
    }

    /** From [begin] to force-open: a slow first frame, the reveal's whole
     *  capped readiness hold and the animation itself fit inside it, so
     *  the fallback can only fire when the opening is truly stuck — never
     *  mid-hold or mid-dive, where it would release deferred work into
     *  the animation's own frames. */
    private const val BEGIN_FALLBACK_MS = 6_500L

    /** Longest the opened queue waits for a frame that may never come. */
    private const val FRAME_WAIT_CAP_MS = 1_000L
}
