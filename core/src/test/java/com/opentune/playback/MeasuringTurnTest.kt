package com.opentune.playback

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

class MeasuringTurnTest {
    // Exports and background measuring used to queue on the lock ahead of the song playing,
    // which then waited for every one of them.
    @Test fun theSongPlayingGoesBeforeMeasurementsWaitingInTheBackground() = runBlocking {
        val order = java.util.Collections.synchronizedList(mutableListOf<String>())
        val holding = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        withTimeout(20_000) {
            val first = launch(Dispatchers.Default) {
                SpectralDecoder.measuringTurn(urgent = false) { started.complete(Unit); holding.await(); order += "export 1" }
            }
            started.await()
            val waiting = (2..4).map { n ->
                launch(Dispatchers.Default) { SpectralDecoder.measuringTurn(urgent = false) { order += "export $n" } }
            }
            val playing = launch(Dispatchers.Default) { SpectralDecoder.measuringTurn(urgent = true) { order += "playing" } }
            // Once the song playing waits, the exports step aside; no fixed sleep to race a busy machine.
            while (SpectralDecoder.urgentWaiting.get() == 0) delay(10)
            holding.complete(Unit)
            first.join(); playing.join(); waiting.forEach { it.join() }
        }
        assertEquals(listOf("export 1", "playing"), order.take(2))
        assertEquals(5, order.size)
    }
}
