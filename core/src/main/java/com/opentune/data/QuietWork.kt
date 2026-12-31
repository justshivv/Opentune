package com.opentune.data

import android.os.Process
import java.util.concurrent.Executors
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Long work nobody is waiting for (matching a whole Spotify library, say), on two threads that
 * Android runs behind everything the listener sees and hears. The same work on the usual threads
 * took the processor from the screen for as long as it lasted.
 */
object QuietWork {
    private class Mark : AbstractCoroutineContextElement(Mark) {
        companion object : CoroutineContext.Key<Mark>
    }

    private val threads by lazy {
        Executors.newFixedThreadPool(2) { r ->
            Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
                r.run()
            }, "quiet-work").apply { isDaemon = true }
        }.asCoroutineDispatcher()
    }

    suspend fun <T> run(block: suspend () -> T): T = withContext(threads + Mark()) { block() }

    /** [block] on the threads for reading and waiting, or where it is when it is quiet work already. */
    internal suspend fun <T> io(block: suspend () -> T): T =
        if (coroutineContext[Mark] != null) block() else withContext(Dispatchers.IO) { block() }
}
