package com.opentune.data

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.opentune.playback.AppOnScreen
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Notes in the app's log what the main thread was doing each time it stopped answering, so a
 * report of "the app hangs" says where. Android writes this down only after five seconds, and
 * only for itself.
 *
 * One small message a second to the main thread, and only while the app is on screen. When one
 * isn't answered within [HELD_MS], the main thread's stack is logged at once (the app may be
 * closed before it goes on), again when it has moved elsewhere, and how long it took at the end.
 */
object HangWatch {
    internal const val TAG = "Hang"
    private const val EVERY_MS = 1_000L
    private const val HELD_MS = 700L
    private const val AGAIN_MS = 1_000L
    private const val MAX_STACKS = 4
    private const val MAIN_FRAMES = 32
    private const val OTHER_FRAMES = 8
    private const val MAX_OTHERS = 5

    @Volatile private var started = false

    fun start() {
        synchronized(this) { if (started) return; started = true }
        Thread({
            runCatching { watch(Looper.getMainLooper()) }.onFailure { DebugLog.w(TAG, "The hang watch ended", it) }
        }, "hang-watch").apply { isDaemon = true }.start()
    }

    /** A stretch of late frames, which no single stop of the main thread explains: kept with the hangs. */
    fun slow(text: String) = DebugLog.w(TAG, text)

    private fun watch(looper: Looper) {
        val main = Handler(looper)
        while (true) {
            // Waits without waking the phone while the app is off screen.
            if (!AppOnScreen.shown.value) kotlinx.coroutines.runBlocking { AppOnScreen.awaitShown() }
            val sent = SystemClock.uptimeMillis()
            val answered = CountDownLatch(1)
            main.post { answered.countDown() }
            if (!answered.await(HELD_MS, TimeUnit.MILLISECONDS)) follow(looper.thread, answered, sent)
            Thread.sleep(EVERY_MS)
        }
    }

    private fun follow(main: Thread, answered: CountDownLatch, sent: Long) {
        var last = ""
        var stacks = 0
        do {
            // Left the screen meanwhile: Android may hold the whole app still there, which is no hang.
            if (!AppOnScreen.shown.value) return
            val stack = main.stackTrace
            if (stacks < MAX_STACKS && !idle(stack)) {
                val text = frames(stack, MAIN_FRAMES)
                if (text != last) {
                    last = text
                    val others = if (stacks == 0) busyThreads(main) else ""
                    stacks++
                    DebugLog.w(TAG, "The app hasn't answered for ${SystemClock.uptimeMillis() - sent} ms (${main.state})$text$others")
                }
            }
        } while (!answered.await(AGAIN_MS, TimeUnit.MILLISECONDS))
        if (AppOnScreen.shown.value) DebugLog.w(TAG, "The app went on after ${SystemClock.uptimeMillis() - sent} ms")
    }

    /** What else is at work: who holds the lock the main thread waits for, or takes the processor from it. */
    private fun busyThreads(main: Thread): String = runCatching {
        Thread.getAllStackTraces().asSequence()
            .filter { (t, stack) -> t !== main && t !== Thread.currentThread() && t.state == Thread.State.RUNNABLE && !idle(stack) }
            .take(MAX_OTHERS)
            .joinToString("") { (t, stack) -> "\n    also at work: ${t.name}${frames(stack, OTHER_FRAMES)}" }
    }.getOrDefault("")

    /** Whether [stack] is a thread waiting for something to do, or for the network. */
    internal fun idle(stack: Array<StackTraceElement>): Boolean {
        val top = stack.firstOrNull() ?: return true
        return top.methodName in WAITING
    }

    private val WAITING = setOf("nativePollOnce", "epollWait", "poll", "socketRead0", "recvfromBytes", "accept", "park", "wait", "sleep")

    internal fun frames(stack: Array<StackTraceElement>, max: Int): String =
        stack.take(max).joinToString("") { "\n    at $it" }
}
