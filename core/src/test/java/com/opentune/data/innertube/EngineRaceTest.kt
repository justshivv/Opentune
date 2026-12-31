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
        assertTrue(won?.value == "first" && won.first)
        assertFalse(second.get())
    }

    @Test fun aQuickNothingAsksTheSecondAfterIt() = runBlocking {
        val won = race({ null }, { "second" })
        assertTrue(won?.value == "second" && !won.first && won.late == null)
        // Asked after the first, not beside it.
        assertFalse(asked.isCompleted)
    }

    @Test fun aSlowFirstGetsTheSecondAskedBesideItAndTheQuickerWins() = runBlocking {
        val gate = CompletableDeferred<String?>()
        val t0 = System.nanoTime()
        val won = race({ gate.await() }, { "second" })
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue(won?.value == "second" && !won.first)
        // Not the first's whole wait: the second was asked at the mark and answered.
        assertTrue("took $tookMs ms", tookMs in after until after + 2_000)
        // The slow one goes on, and says how it ended.
        gate.complete("late")
        assertEquals("late", withTimeout(2_000) { won?.late?.await()?.getOrNull() })
    }

    @Test fun aSlowFirstWithNothingLeavesItToTheSecondBesideIt() = runBlocking {
        val gate = CompletableDeferred<String?>()
        val won = race({ gate.await() }, { gate.complete(null); delay(50); "second" })
        assertEquals("second", won?.value)
    }

    @Test fun theFirstStillWinsIfItAnswersBeforeTheSecond() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val secondStopped = CompletableDeferred<Unit>()
        val won = race({ began.await(); "first" }, { try { began.complete(Unit); awaitCancellation() } finally { secondStopped.complete(Unit) } })
        assertTrue(won?.value == "first" && won.first)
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

    @Test fun theFirstsFailureLeavesItToTheSecondAlreadyAsked() = runBlocking {
        val failed = CompletableDeferred<Unit>()
        val won = race({ asked.await(); try { throw IOException("broken") } finally { failed.complete(Unit) } }, { failed.await(); delay(50); "second" })
        assertEquals("second", won?.value)
        try {
            EngineRace.run(detached, EmptyCoroutineContext, after, { delay(400); throw IOException("broken") }, { null })
            fail("expected the first's failure")
        } catch (e: IOException) {
            assertEquals("broken", e.message)
        }
        // Asked alone, its failure still ends it.
        val second = AtomicBoolean(false)
        try {
            race({ throw IOException("broken") }, { second.set(true); "second" })
            fail("expected the first's failure")
        } catch (e: IOException) {
            assertFalse(second.get())
        }
    }

    @Test fun aTimeoutInsideTheSecondDoesntStopTheFirst() = runBlocking {
        val timedOut = CompletableDeferred<Unit>()
        val won = race({ timedOut.await(); delay(50); "first" }, { try { withTimeout(20) { awaitCancellation() } } finally { timedOut.complete(Unit) } })
        assertEquals("first", won?.value)
    }

    @Test fun givingUpStopsBothWays() = runBlocking {
        val began = CompletableDeferred<Unit>()
        val stopped = AtomicInteger(0)
        val job = launch {
            race({ try { awaitCancellation() } finally { stopped.incrementAndGet() } },
                { try { began.complete(Unit); awaitCancellation() } finally { stopped.incrementAndGet() } })
        }
        began.await()
        job.cancel()
        withTimeout(2_000) { while (stopped.get() < 2) delay(10) }
        assertEquals(2, stopped.get())
    }
}
