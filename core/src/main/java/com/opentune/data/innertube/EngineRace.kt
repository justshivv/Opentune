package com.opentune.data.innertube

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Two ways to the same answer, the first preferred. The first is asked alone; one that has
 * no answer after a while gets the second asked beside it, and whichever answers first is
 * taken and the other stopped. Either way's "nothing" (null) leaves it to the other, as asking
 * them one after the other did. The race never waits for the loser to stop: both run apart from
 * the caller, since much of their work is blocking network calls that cancelling doesn't end at
 * once (each ends at its own timeout, and nothing after it starts).
 */
internal object EngineRace {
    /**
     * The answer [value]: [first]'s, or the second's. [beside] when the second's came while
     * the first was still out, rather than after the first had none.
     */
    data class Won<T : Any>(val value: T, val first: Boolean, val beside: Boolean = false)

    /**
     * Asks [first], in [detached], and after [afterMs] without its answer asks [second] beside
     * it ([started] says when). An exception from the first ends the race, as it ended the walk
     * before; one from the second counts only once the first has had nothing, as when the second
     * was asked after it.
     */
    suspend fun <T : Any> run(
        detached: CoroutineScope,
        context: CoroutineContext,
        afterMs: Long,
        first: suspend () -> T?,
        second: suspend () -> T?,
        started: () -> Unit = {},
    ): Won<T>? {
        val ahead = detached.async(context) { first() }
        try {
            withTimeoutOrNull(afterMs) { ahead.join() }
        } catch (e: CancellationException) {
            ahead.cancel()
            throw e
        }
        if (ahead.isCompleted) {
            ahead.await()?.let { return Won(it, first = true) }
            return second()?.let { Won(it, first = false) }
        }
        started()
        val beside = detached.async(context) {
            try {
                Result.success(second())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Result.failure<T?>(e)
            }
        }
        var aheadOpen = true
        var besideOpen = true
        var held: Throwable? = null
        try {
            while (aheadOpen || besideOpen) {
                val (fromAhead, value) = select<Pair<Boolean, T?>> {
                    if (aheadOpen) ahead.onAwait { true to it }
                    if (besideOpen) beside.onAwait { r ->
                        r.exceptionOrNull()?.let { held = it }
                        false to r.getOrNull()
                    }
                }
                if (fromAhead) aheadOpen = false else besideOpen = false
                if (value == null) continue
                if (fromAhead) {
                    beside.cancel()
                    return Won(value, first = true)
                }
                ahead.cancel()
                return Won(value, first = false, beside = aheadOpen)
            }
        } catch (e: Throwable) {
            // Given up on, or the first's failure: neither goes on.
            ahead.cancel()
            beside.cancel()
            throw e
        }
        held?.let { throw it }
        return null
    }
}
