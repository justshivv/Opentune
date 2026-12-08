package com.opentune.playback

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A screen's timer loop does no work while the app is off screen, and picks up again when it's back. */
class AppOnScreenTest {
    @After fun back() { AppOnScreen.shown.value = true }

    @Test
    fun aTimerLoopRestsWhileTheAppIsOffScreen() = runBlocking {
        val steps = AtomicInteger()
        AppOnScreen.shown.value = false
        val loop = launch(Dispatchers.Default) {
            while (true) {
                AppOnScreen.awaitShown()
                steps.incrementAndGet()
                delay(10)
            }
        }
        delay(300)
        // Thirty turns of a 10 ms loop went by: none of them ran.
        assertEquals(0, steps.get())
        AppOnScreen.shown.value = true
        delay(300)
        loop.cancel()
        assertTrue("steps ${steps.get()}", steps.get() > 5)
    }

    @Test
    fun onScreenItReturnsAtOnce() = runBlocking {
        AppOnScreen.shown.value = true
        AppOnScreen.awaitShown()
    }
}
