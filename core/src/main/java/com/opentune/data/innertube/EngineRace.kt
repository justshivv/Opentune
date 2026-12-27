package com.opentune.data.innertube

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Two ways to the same answer, the first preferred. The first is asked alone; one that has
 * no answer after a while gets the second asked beside it, and whichever answers first is
 * taken. Either way's "nothing" (null) leaves it to the other, as asking them one after the
 * other did. The race never waits for the loser: both run apart from the caller, since much
 * of their work is blocking network calls that cancelling doesn't end at once (each ends at
 * its own timeout, and nothing after it starts).
 */
internal object EngineRace {
    /**
     * The answer [value]: [first]'s, or the second's. [late] is the first when it was still out
     * as the second answered: it goes on, for the caller to stop or to see how it ends.
     */
    class Won<T : Any>(val value: T, val first: Boolean, val late: Deferred<Result<T?>>? = null)

    /**
     * Asks [first], in [detached], and after [afterMs] without its answer asks [second] beside
     * it ([started] says when). An exception from the first ends it while it's asked alone, as it
     * ended the walk before; with both out, one's exception counts only once the other has
     * nothing either.
     */
    suspend fun <T : Any> run(
        detached: CoroutineScope,
        context: CoroutineContext,
        afterMs: Long,
        first: suspend () -> T?,
        second: suspend () -> T?,
        started: () -> Unit = {},
    ): Won<T>? {
        val ahead = detached.async(context) { attempt(first) }
        var beside: Deferred<Result<T?>>? = null
        try {
            withTimeoutOrNull(afterMs) { ahead.join() }
            if (ahead.isCompleted) {
                ahead.await().getOrThrow()?.let { return Won(it, first = true) }
                return second()?.let { Won(it, first = false) }
            }
            started()
            val other = detached.async(context) { attempt(second) }.also { beside = it }
            val (fromAhead, result) = select<Pair<Boolean, Result<T?>>> {
                ahead.onAwait { true to it }
                other.onAwait { false to it }
            }
            result.getOrNull()?.let {
                if (fromAhead) other.cancel()
                return Won(it, fromAhead, ahead.takeIf { !fromAhead })
            }
            val last = (if (fromAhead) other else ahead).await()
            last.getOrNull()?.let { return Won(it, first = !fromAhead) }
            (result.exceptionOrNull() ?: last.exceptionOrNull())?.let { throw it }
            return null
        } catch (e: Throwable) {
            // Given up on, or nothing from either: neither goes on.
            ahead.cancel()
            beside?.cancel()
            throw e
        }
    }

    /** A timeout inside [ask] is its failure, not this race being given up on. */
    private suspend fun <T : Any> attempt(ask: suspend () -> T?): Result<T?> = try {
        Result.success(ask())
    } catch (e: Throwable) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }
}
