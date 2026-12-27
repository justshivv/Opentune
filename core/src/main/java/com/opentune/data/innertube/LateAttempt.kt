package com.opentune.data.innertube

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * What the first engine still at work on a song, once the other has served it, says about the
 * next songs. It's left to finish, so a slow phone gets its set-up done once rather than stopped
 * and started again each time; one at a time, as they'd slow each other down. Ending with nothing
 * costs it the lead ([loseLead]), and so does being late twice running.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class LateAttempt(private val loseLead: () -> Unit) {
    private var out: Deferred<Result<Any?>>? = null
    private var wasLate = false
    /** The sign-in the attempts are made with. */
    var session = 0
        @Synchronized get
        private set

    /** [work], begun in [session], was late. */
    @Synchronized
    fun letFinish(work: Deferred<Result<Any?>>, session: Int) {
        if (session != this.session) return work.cancel()
        // Late again while the last one is still out.
        if (out != null) { work.cancel(); lose(); return }
        out = work
        work.invokeOnCompletion { ended(work) }
    }

    @Synchronized
    private fun ended(work: Deferred<Result<Any?>>) {
        if (out !== work) return
        out = null
        val answered = !work.isCancelled && work.getCompleted().getOrNull() != null
        if (!answered || wasLate) lose() else wasLate = true
    }

    private fun lose() {
        wasLate = false
        loseLead()
    }

    /** It had nothing, quickly: the other leads, and it starts afresh when its turn comes back. */
    @Synchronized
    fun gaveUp() { wasLate = false }

    /** It answered in time: how an older song's attempt ends says nothing any more. */
    @Synchronized
    fun inTime() {
        val old = out
        out = null
        wasLate = false
        old?.cancel()
    }

    /** Signed in or out: what came before says nothing of it. */
    @Synchronized
    fun newSession() {
        session++
        inTime()
    }
}
