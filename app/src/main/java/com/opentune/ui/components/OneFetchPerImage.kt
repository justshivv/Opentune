package com.opentune.ui.components

import coil3.intercept.Interceptor
import coil3.request.ImageResult
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Lets one request for a picture's address through at a time.
 *
 * Coil keeps what it has fetched, but two requests for the same address that
 * start together each find nothing kept yet and each download it. A song
 * starting set off four at once for its cover (the theme's colour, the mini
 * player's tint, the note pills' tint and the cover itself), and the same
 * 1200 px file came down four times, most of a megabyte for one picture
 * (measured, issue #48).
 *
 * Here the first of them goes ahead and the others wait for it. By the time
 * they're let through the picture is on disk, and they read it from there.
 * Requests for different addresses never wait on each other, and one for a
 * picture already in memory is through at once: nothing is waiting on it.
 */
class OneFetchPerImage : Interceptor {
    private class Gate {
        val mutex = Mutex()
        var waiting = 0
    }

    private val gates = HashMap<String, Gate>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        // Only what comes over the network: a file or a resource is read, not downloaded.
        val address = (chain.request.data as? String)?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            ?: return chain.proceed()
        val gate = synchronized(gates) { gates.getOrPut(address) { Gate() }.also { it.waiting++ } }
        try {
            return gate.mutex.withLock { chain.proceed() }
        } finally {
            synchronized(gates) { if (--gate.waiting == 0) gates.remove(address) }
        }
    }
}
