package com.opentune.data.innertube

import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The first way to a stream asked alone, then the other beside it once the first is slow. */
class EngineRaceTest {
    private val detached = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val after = 200L
    /** Said when the second is asked beside the first. */
    private val asked = CompletableDeferred<Unit>()

    @After fun tearDown() = detached.cancel()

    private suspend fun race(first: suspend () -> String?, second: suspend () -> String?) =
        EngineRace.run(detached, EmptyCoroutineContext, after, first, second, { asked.complete(Unit) })

    @Test fun aQuickFirstAnswerNeverAsksTheSecond() = runBlocking {
        val second = AtomicBoolean(false)
        val won = race({ "first" }, { second.set(true); "second" })
        assertEquals(EngineRace.Won("first", first = true), won)
        assertFalse(second.get())
    }

    @Test fun aQuickNothingAsksTheSecondAfterIt() = runBlocking {
        val won = race({ null }, { "second" })
        assertEquals(EngineRace.Won("second", first = false, beside = false), won)
        // Asked after the first, not beside it.
        assertFalse(asked.isCompleted)
    }

    @Test fun aSlowFirstGetsTheSecondAskedBesideItAndTheQuickerWinsAndStopsIt() = runBlocking {
        val firstStopped = CompletableDeferred<Unit>()
        val t0 = System.nanoTime()
        val won = race({ try { awaitCancellation() } finally { firstStopped.complete(Unit) } }, { "second" })
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertEquals(EngineRace.Won("second", first = false, beside = true), won)
        // Not the first's whole wait: the second was asked at the mark and answered.
        assertTrue("took $tookMs ms", tookMs in after until after + 2_000)
        withTimeout(2_000) { firstStopped.await() }
    }

    @Test fun aSlowFirstWithNothingLeavesItToTheSecondBesideIt() = runBlocking {
        val gate = CompletableDeferred<String?>()
        val won = race({ gate.await() }, { gate.complete(null); delay(50); "second" })
        assertEquals("second", won?.value)
    }

    @Test fun theFirstStillWinsIfItAnswersBeforeTheSecond() = runBlocking {
        val secondStopped = CompletableDeferred<Unit>()
        val won = race({ asked.await(); "first" }, { try { awaitCancellation() } finally { secondStopped.complete(Unit) } })
        assertEquals(EngineRace.Won("first", first = true), won)
        withTimeout(2_000) { secondStopped.await() }
    }

    @Test fun theWinnerIsntHeldUpByALoserThatCantStopAtOnce() = runBlocking {
        // A blocking network call goes on after it's cancelled, to its own timeout.
        val t0 = System.nanoTime()
        val won = race({ asked.await(); "first" }, { withContext(NonCancellable) { delay(3_000) }; "second" })
        assertEquals("first", won?.value)
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2_000)
    }

    @Test fun nothingFromEitherIsNothing() = runBlocking {
        assertNull(race({ asked.await(); null }, { null }))
        assertNull(race({ null }, { null }))
    }

    @Test fun theSecondsFailureCountsOnlyOnceTheFirstHasNothing() = runBlocking {
        // The second fails while the first is still out, and the first then answers: it plays.
        val failed = CompletableDeferred<Unit>()
        assertEquals("first", race({ failed.await(); "first" }, { try { throw IOException("offline") } finally { failed.complete(Unit) } })?.value)
        // The first then has nothing: the second's failure is the walk's, as when asked after it.
        val failedAgain = CompletableDeferred<Unit>()
        try {
            race({ failedAgain.await(); null }, { try { throw IOException("offline") } finally { failedAgain.complete(Unit) } })
            fail("expected the second's failure")
        } catch (e: IOException) {
            assertEquals("offline", e.message)
        }
    }

    @Test fun theFirstsFailureEndsTheRace() = runBlocking {
        val secondStopped = CompletableDeferred<Unit>()
        try {
            race({ asked.await(); throw IOException("broken") }, { try { awaitCancellation() } finally { secondStopped.complete(Unit) } })
            fail("expected the first's failure")
        } catch (e: IOException) {
            assertEquals("broken", e.message)
        }
        withTimeout(2_000) { secondStopped.await() }
    }

    @Test fun givingUpStopsBothWays() = runBlocking {
        val stopped = AtomicInteger(0)
        val job = launch {
            race({ try { awaitCancellation() } finally { stopped.incrementAndGet() } },
                { try { awaitCancellation() } finally { stopped.incrementAndGet() } })
        }
        asked.await()
        job.cancel()
        withTimeout(2_000) { while (stopped.get() < 2) delay(10) }
        assertEquals(2, stopped.get())
    }
}
