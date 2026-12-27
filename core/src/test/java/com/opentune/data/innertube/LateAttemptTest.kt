package com.opentune.data.innertube

import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LateAttemptTest {
    private var lost = 0
    private val late = LateAttempt { lost++ }
    private fun attempt() = CompletableDeferred<Result<Any?>>().also { late.letFinish(it, late.session) }

    @Test fun lateOnceKeepsTheLeadAndTwiceRunningLosesIt() {
        attempt().complete(Result.success("stream"))
        assertEquals(0, lost)
        attempt().complete(Result.success("stream"))
        assertEquals(1, lost)
        // Counted afresh from there.
        attempt().complete(Result.success("stream"))
        assertEquals(1, lost)
    }

    @Test fun nothingOrAFailureLosesIt() {
        attempt().complete(Result.success(null))
        attempt().complete(Result.failure(java.io.IOException()))
        assertEquals(2, lost)
    }

    @Test fun lateAgainWhileTheLastIsOutLosesItAndLeavesOneAtWork() {
        val first = attempt()
        val second = attempt()
        assertEquals(1, lost)
        assertTrue(second.isCancelled)
        assertFalse(first.isCancelled)
    }

    @Test fun anAnswerInTimeForgetsTheOnesBefore() {
        attempt().complete(Result.success("stream"))
        val out = attempt()
        late.inTime()
        assertTrue(out.isCancelled)
        attempt().complete(Result.success("stream"))
        assertEquals(0, lost)
    }

    @Test fun anAttemptFromBeforeASignInSaysNothing() {
        val before = late.session
        val out = attempt()
        late.newSession()
        assertTrue(out.isCancelled)
        val old = CompletableDeferred<Result<Any?>>()
        late.letFinish(old, before)
        assertTrue(old.isCancelled)
        assertEquals(0, lost)
    }
}
