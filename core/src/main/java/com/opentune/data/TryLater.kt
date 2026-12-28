package com.opentune.data

/**
 * How long work done ahead of need waits after it failed, so a connection that answers nothing
 * isn't asked the same things for hours with the radio kept awake: each thing on its own, and all
 * of them once several fail in a row. The pauses double up to a limit; one success or another
 * network ends them. What someone waits for (the song pressed) never asks this.
 */
internal class TryLater(private val now: () -> Long) {
    private class Pause(var fails: Int = 0, var until: Long = 0)

    private val each = LinkedHashMap<String, Pause>()
    private val all = Pause()

    @Synchronized
    fun failed(key: String) {
        val at = now()
        val own = each.getOrPut(key) { Pause() }
        own.fails++
        own.until = at + pause(own.fails, EACH_MOST_MS)
        if (each.size > KEPT) each.remove(each.keys.first())
        // Several under way as the connection went are one failure, not many.
        if (at < all.until) return
        all.fails++
        if (all.fails >= ROW) all.until = at + pause(all.fails - ROW + 1, ALL_MOST_MS)
    }

    @Synchronized
    fun worked(key: String) { each.remove(key); all.fails = 0; all.until = 0 }

    @Synchronized
    fun networkChanged() { each.clear(); all.fails = 0; all.until = 0 }

    /** Whether [key] is worth asking for ahead of need now. */
    @Synchronized
    fun due(key: String): Boolean = now().let { it >= all.until && it >= (each[key]?.until ?: 0) }

    /** Whether everything waits: the connection as a whole isn't answering. */
    @get:Synchronized
    val allWait: Boolean get() = now() < all.until

    private fun pause(fails: Int, most: Long) = (FIRST_MS shl (fails - 1).coerceAtMost(10)).coerceAtMost(most)

    private companion object {
        const val FIRST_MS = 60_000L
        const val EACH_MOST_MS = 30 * 60_000L
        const val ALL_MOST_MS = 10 * 60_000L
        /** How many failures in a row say it's the connection. */
        const val ROW = 3
        const val KEPT = 200
    }
}

/** Not asked now: it failed a moment ago (see [TryLater]). */
class NotNowException : java.io.IOException("Failed a moment ago; tried again later")
