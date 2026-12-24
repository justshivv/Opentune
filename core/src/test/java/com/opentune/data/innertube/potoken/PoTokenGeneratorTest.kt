package com.opentune.data.innertube.potoken

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class PoTokenGeneratorTest {

    private companion object {
        /** Long enough for a call meant to succeed on a busy CI machine; calls meant to time out hang. */
        const val TIMEOUT_MS = 2_000L
    }

    /**
     * Mints "pot-<id>"; never answers for [hangOn], waits for [gate] before answering [gatedId],
     * fails for [failOn], takes [slowMs] for [slowId] and [slowPlayerMs] for every player token.
     */
    private class FakeMinter(
        private val hangOn: String? = null,
        private val gatedId: String? = null,
        private val gate: CompletableDeferred<Unit>? = null,
        private val failOn: String? = null,
        private val timeoutOn: String? = null,
        private val slowId: String? = null,
        private val slowMs: Long = 0,
        private val slowPlayerMs: Long = 0,
    ) : PoTokenMinter() {
        override var isDead = false
        override var isExpired = false
        @Volatile var closed = false
        val minted: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        override suspend fun generatePoToken(identifier: String): String {
            if (identifier == hangOn) awaitCancellation()
            if (identifier == gatedId) gate?.await()
            if (identifier == failOn) {
                answered() // as PoTokenWebView: an error is an answer
                throw PoTokenException("WebView content lost")
            }
            if (identifier == timeoutOn) throw AnswerTimeout()
            if (identifier == slowId) delay(slowMs)
            if (identifier.startsWith("video")) delay(slowPlayerMs)
            answered()
            minted += identifier
            return "pot-$identifier"
        }

        override fun close() {
            closed = true
            isDead = true // as PoTokenWebView: a closed instance can't mint
        }
    }

    private fun generator(
        timeoutMs: Long = TIMEOUT_MS,
        clockNs: () -> Long = { System.nanoTime() + sleptNs },
        awakeNs: () -> Long = System::nanoTime,
        create: suspend () -> PoTokenMinter,
    ) = PoTokenGenerator({ true }, create, timeoutMs, Dispatchers.Unconfined, clockNs, awakeNs)

    /** Time the phone spent asleep, which the WebView spent too. */
    @Volatile private var sleptNs = 0L

    /** Polls instead of sleeping a fixed time, so a slow CI machine doesn't fail the test. */
    private suspend fun until(what: String, check: () -> Boolean) {
        withTimeout(5_000) { while (!check()) delay(10) }.also { assertTrue(what, check()) }
    }

    @Test
    fun `a set-up slower than the caller's limit keeps going and serves the next play`() = runBlocking {
        val created = AtomicInteger()
        val ready = CompletableDeferred<Unit>()
        val minter = FakeMinter()
        val generator = generator {
            created.incrementAndGet()
            ready.await() // a phone that takes longer than the caller waits
            minter
        }

        assertNull(generator.getWebClientPoToken("video1", "session"))
        ready.complete(Unit)

        val token = generator.getWebClientPoToken("video2", "session")
        assertNotNull(token)
        assertEquals("pot-video2", token!!.playerRequestPoToken)
        assertEquals("pot-session", token.streamingDataPoToken)
        assertEquals("one set-up, not one per play", 1, created.get())
        assertFalse(minter.closed)
    }

    @Test
    fun `a mint that hangs for the whole limit closes that WebView, without recreating it in the same call`() = runBlocking {
        val created = AtomicInteger()
        val minter = FakeMinter(hangOn = "slow")
        val generator = generator { created.incrementAndGet(); minter }

        assertNotNull(generator.getWebClientPoToken("video1", "session"))
        // Times out in the caller: must not be turned into a failure that recreates the WebView
        // inside the same call.
        assertNull(generator.getWebClientPoToken("slow", "session"))
        assertEquals(1, created.get())
        // A mint that hung for the whole call is taken for a hung renderer and that WebView closed.
        until("the hung WebView is closed") { minter.closed }
    }

    @Test
    fun `an individual deadline on a responsive instance does not trigger replacement`() = runBlocking {
        val created = AtomicInteger()
        val generator = generator { created.incrementAndGet(); FakeMinter(timeoutOn = "slow") }
        try {
            assertNotNull(generator.getWebClientPoToken("warm", "session"))
            assertNull(generator.getWebClientPoToken("slow", "session"))
            assertNotNull(generator.getWebClientPoToken("next", "session"))
            assertEquals(1, created.get())
        } finally {
            generator.close()
        }
    }

    @Test
    fun `late watchdog and queued cleanup respect progress on their own instance`() {
        val active = FakeMinter()
        val silent = FakeMinter()
        val before = active.answerCount
        active.answered()
        assertFalse(active.retireIfSilent(before))
        assertTrue(silent.retireIfSilent(before))
        assertFalse(silent.retireIfSilent(before))
        assertTrue(active.retireIfSilent(active.answerCount))
    }

    @Test
    fun `a slow request cannot close the WebView after another request succeeds`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val created = AtomicInteger()
        val minter = FakeMinter(hangOn = "A", gatedId = "C", gate = gate)
        val generator = generator { created.incrementAndGet(); minter }
        try {
            assertNotNull(generator.getWebClientPoToken("warm", "session"))
            val a = async(start = CoroutineStart.UNDISPATCHED) { generator.getWebClientPoToken("A", "session") }
            assertNotNull(generator.getWebClientPoToken("B", "session"))
            delay(TIMEOUT_MS / 2) // C has its own budget when A expires.
            val c = async(start = CoroutineStart.UNDISPATCHED) { generator.getWebClientPoToken("C", "session") }
            assertNull(a.await())
            assertFalse(minter.closed)
            gate.complete(Unit)
            assertEquals("pot-C", c.await()?.playerRequestPoToken)
            assertNotNull(generator.getWebClientPoToken("D", "session"))
            assertEquals(1, created.get())
        } finally {
            gate.complete(Unit)
            generator.close()
        }
    }

    @Test
    fun `a caller queued during the second failure cannot start a third setup`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val created = AtomicInteger()
        val generator = generator {
            if (created.incrementAndGet() == 2) {
                entered.complete(Unit)
                release.await()
            }
            throw BadWebViewException("SyntaxError")
        }
        try {
            assertNull(generator.getWebClientPoToken("first", "session"))
            val second = async { generator.getWebClientPoToken("second", "session") }
            withTimeout(5000) { entered.await() }
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                generator.getWebClientPoToken("queued", "session")
            }
            release.complete(Unit)
            assertNull(second.await())
            assertNull(queued.await())
            assertEquals(2, created.get())
        } finally {
            release.complete(Unit)
            generator.close()
        }
    }

    @Test
    fun `a set-up that failed is started again`() = runBlocking {
        val created = AtomicInteger()
        val generator = generator {
            if (created.incrementAndGet() == 1) throw PoTokenException("botguard said no")
            FakeMinter()
        }

        try {
            generator.getWebClientPoToken("video1", "session")
            fail("the first set-up's failure should reach the caller")
        } catch (e: PoTokenException) {
            assertEquals("botguard said no", e.message)
        }
        assertNotNull(generator.getWebClientPoToken("video2", "session"))
        assertEquals(2, created.get())
    }

    @Test
    fun `a set-up that finished late and then went stale is replaced`() = runBlocking {
        val created = AtomicInteger()
        val ready = CompletableDeferred<Unit>()
        val first = FakeMinter()
        val generator = generator {
            if (created.incrementAndGet() == 1) { ready.await(); first } else FakeMinter()
        }

        assertNull(generator.getWebClientPoToken("video1", "session"))
        ready.complete(Unit)
        until("the set-up has finished and sits ready") { generator.hasReadySetUp() }
        first.isExpired = true // then sat unused until its token ran out

        assertNotNull(generator.getWebClientPoToken("video2", "session"))
        assertEquals(2, created.get())
        assertTrue(first.closed)
    }

    @Test
    fun `a set-up for another session is dropped and its WebView closed`() = runBlocking {
        val created = AtomicInteger()
        val first = FakeMinter(hangOn = "sessionA")
        val generator = generator {
            if (created.incrementAndGet() == 1) first else FakeMinter()
        }

        assertNull(generator.getWebClientPoToken("video1", "sessionA"))
        assertNotNull(generator.getWebClientPoToken("video2", "sessionB"))
        assertEquals(2, created.get())
        until("the dropped set-up's WebView is closed") { first.closed }
    }

    @Test
    fun `close frees the WebView of a set-up nobody took, finished or not`() = runBlocking {
        for (finishFirst in listOf(true, false)) {
            val gate = CompletableDeferred<Unit>()
            val minter = FakeMinter(gatedId = "session", gate = gate)
            val generator = generator { minter }

            assertNull(generator.getWebClientPoToken("video1", "session"))
            if (finishFirst) gate.complete(Unit)
            generator.close()
            until("the unused WebView is closed (finishFirst=$finishFirst)") { minter.closed }
        }
    }

    @Test
    fun `a call that times out waiting for a set-up leaves alone the WebView another call took`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val minter = FakeMinter(gatedId = "session", gate = gate)
        val generator = generator { minter }

        // A starts the set-up and times out at TIMEOUT_MS; B queues behind it, takes the set-up
        // once it finishes and mints with it, while A's timeout handling is still to run.
        val a = async(Dispatchers.Default) { generator.getWebClientPoToken("videoA", "session") }
        delay(TIMEOUT_MS / 2)
        val b = async(Dispatchers.Default) { generator.getWebClientPoToken("videoB", "session") }
        delay(TIMEOUT_MS / 2 + TIMEOUT_MS / 5)
        gate.complete(Unit)

        assertNull(a.await())
        assertEquals("pot-videoB", b.await()?.playerRequestPoToken)
        assertFalse("A's timeout must not close the WebView B is using", minter.closed)
        assertEquals("pot-videoC", generator.getWebClientPoToken("videoC", "session")?.playerRequestPoToken)
    }

    @Test
    fun `a WebView that sat ready gets a retry when its first token fails`() = runBlocking {
        val created = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val first = FakeMinter(gatedId = "session", gate = gate, failOn = "video2")
        val generator = generator {
            if (created.incrementAndGet() == 1) first else FakeMinter()
        }

        assertNull(generator.getWebClientPoToken("video1", "session"))
        gate.complete(Unit)
        until("the set-up has finished and sits ready") { generator.hasReadySetUp() }

        assertEquals("pot-video2", generator.getWebClientPoToken("video2", "session")?.playerRequestPoToken)
        assertEquals("recreated once", 2, created.get())
    }

    @Test
    fun `a broken WebView found after its caller gave up turns tokens off at its second sign`() = runBlocking {
        val created = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val failed = CompletableDeferred<Unit>()
        val generator = generator {
            created.incrementAndGet()
            gate.await()
            failed.complete(Unit)
            throw BadWebViewException("SyntaxError")
        }

        assertNull(generator.getWebClientPoToken("video1", "session"))
        gate.complete(Unit)
        failed.await()
        delay(200) // the failure lands on the set-up
        generator.close() // dropping the failed set-up must not forget what it found

        // One late failure gets one more try (a stray script error shouldn't switch tokens off for
        // good); the second turns them off, and no further set-up is tried.
        assertNull(generator.getWebClientPoToken("video2", "session"))
        assertNull(generator.getWebClientPoToken("video3", "session"))
        assertNull(generator.getWebClientPoToken("video4", "session"))
        assertEquals("one more try, then off", 2, created.get())
    }

    @Test
    fun `a retry uses the WebView another call already made instead of closing it`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val first = FakeMinter(gatedId = "videoA", gate = gate, failOn = "videoA")
        val made = mutableListOf<FakeMinter>()
        val generator = generator {
            synchronized(made) { (if (made.isEmpty()) first else FakeMinter()).also { made += it } }
        }
        assertNotNull(generator.getWebClientPoToken("video0", "session"))

        // A mints with the first WebView and is still waiting when B finds it dead and replaces it.
        val a = async(Dispatchers.Default) { generator.getWebClientPoToken("videoA", "session") }
        delay(100)
        first.isDead = true
        assertNotNull(generator.getWebClientPoToken("videoB", "session"))
        gate.complete(Unit) // A's token now fails on the first WebView

        assertEquals("pot-videoA", a.await()?.playerRequestPoToken)
        synchronized(made) {
            assertEquals("A retried on B's WebView, not a third", 2, made.size)
            assertFalse("A's retry must not close B's WebView", made[1].closed)
        }
    }

    @Test
    fun `a call that runs out just after starting to mint keeps the new WebView`() = runBlocking {
        val created = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val minter = FakeMinter(gatedId = "session", gate = gate, slowId = "video1", slowMs = TIMEOUT_MS)
        val generator = generator { created.incrementAndGet(); minter }

        // The set-up takes most of the call's time; its first mint, healthy but not instant,
        // doesn't fit in what's left (however late the call got going).
        val call = async(Dispatchers.Default) { generator.getWebClientPoToken("video1", "session") }
        delay(TIMEOUT_MS - 150)
        gate.complete(Unit)
        assertNull(call.await())
        delay(100)

        assertFalse("a healthy WebView that just finished setting up must be kept", minter.closed)
        assertEquals("pot-video2", generator.getWebClientPoToken("video2", "session")?.playerRequestPoToken)
        assertEquals(1, created.get())
    }

    @Test
    fun `a WebView that sat ready while the phone slept is not taken for new`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val created = AtomicInteger()
        val first = FakeMinter(gatedId = "session", gate = gate, hangOn = "video2")
        val generator = generator { if (created.incrementAndGet() == 1) first else FakeMinter() }
        assertNull(generator.getWebClientPoToken("video1", "session"))
        gate.complete(Unit)
        until("the set-up is ready") { generator.hasReadySetUp() }

        sleptNs = 3_600_000_000_000L
        assertNull(generator.getWebClientPoToken("video2", "session"))
        until("the hung WebView is closed") { first.closed }
        assertEquals("pot-video3", generator.getWebClientPoToken("video3", "session")?.playerRequestPoToken)
    }

    @Test
    fun `a phone asleep during a mint does not make its WebView look hung`() = runBlocking {
        val minter = FakeMinter(hangOn = "slow")
        // Hardly awake at all while the call ran out.
        val generator = generator(awakeNs = { 0L }) { minter }
        assertNotNull(generator.getWebClientPoToken("video1", "session"))
        sleptNs = 60_000_000_000L
        assertNull(generator.getWebClientPoToken("slow", "session"))
        delay(100)
        assertFalse(minter.closed)
    }

    @Test
    fun `a WebView a call waited for is new even if the phone slept before the mint`() = runBlocking {
        val minter = FakeMinter(hangOn = "video1")
        // An hour asleep, straight after the set-up's finish is noted.
        var noted = false
        val generator = generator(clockNs = {
            val slept = if (noted) 3_600_000_000_000L else 0L
            if ("session" in minter.minted) noted = true
            System.nanoTime() + slept
        }) { minter }
        assertNull(generator.getWebClientPoToken("video1", "session"))
        delay(100)
        assertFalse("its own watch still covers it", minter.closed)
        assertEquals("pot-video2", generator.getWebClientPoToken("video2", "session")?.playerRequestPoToken)
    }

    @Test
    fun `an error on the same WebView counts as an answer`() = runBlocking {
        val created = AtomicInteger()
        val minter = FakeMinter(hangOn = "slow", failOn = "bad")
        val generator = generator { created.incrementAndGet(); minter }
        assertNotNull(generator.getWebClientPoToken("video1", "session"))
        val slow = async(start = CoroutineStart.UNDISPATCHED) { generator.getWebClientPoToken("slow", "session") }
        // Not through the generator, which would set up another one after an error.
        runCatching { minter.generatePoToken("bad") }
        assertNull(slow.await())
        delay(100)
        assertFalse(minter.closed)
        assertEquals(1, created.get())
    }

    @Test
    fun `a call whose WebView close() took away does not set up a new one`() = runBlocking {
        val created = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val first = FakeMinter(gatedId = "videoA", gate = gate, failOn = "videoA")
        val generator = generator { if (created.incrementAndGet() == 1) first else FakeMinter() }
        assertNotNull(generator.getWebClientPoToken("video0", "session"))

        val a = async(Dispatchers.Default) {
            runCatching { generator.getWebClientPoToken("videoA", "session") }
        }
        delay(100)
        generator.close()
        gate.complete(Unit) // A's mint now fails, as it would on the closed WebView

        val resultA = a.await()
        assertTrue("A stands down quietly (null, as on a timeout), not with an error", resultA.isSuccess)
        assertNull("A gets no token from a new WebView", resultA.getOrNull())
        delay(200)
        assertEquals("no WebView set up after close()", 1, created.get())
    }

    @Test
    fun `a WebView this call just made is used even if its token is already near expiry`() = runBlocking {
        val created = AtomicInteger()
        val generator = generator {
            created.incrementAndGet()
            FakeMinter().apply { isExpired = true } // Google's token lives under the 10-minute margin
        }

        assertEquals("pot-video1", generator.getWebClientPoToken("video1", "session")?.playerRequestPoToken)
        assertEquals("one set-up for one call, not two", 1, created.get())
    }

    @Test
    fun `a retry gives way to a WebView made for another session`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val first = FakeMinter(gatedId = "videoA", gate = gate, failOn = "videoA")
        val made = mutableListOf<FakeMinter>()
        val generator = generator {
            synchronized(made) { (if (made.isEmpty()) first else FakeMinter()).also { made += it } }
        }
        assertNotNull(generator.getWebClientPoToken("video0", "sessionA"))

        // A (session A) mints with the first WebView; B (session B) replaces it for its own session.
        val a = async(Dispatchers.Default) {
            runCatching { generator.getWebClientPoToken("videoA", "sessionA") }
        }
        delay(100)
        assertNotNull(generator.getWebClientPoToken("videoB", "sessionB"))
        gate.complete(Unit) // A's mint fails on the WebView B closed

        val resultA = a.await()
        assertTrue("A stands down quietly (null, as on a timeout), not with an error", resultA.isSuccess)
        assertNull("A gives up rather than taking B's WebView away", resultA.getOrNull())
        synchronized(made) {
            assertEquals("no third WebView", 2, made.size)
            assertFalse("B's WebView is left alone", made[1].closed)
        }
    }

    @Test
    fun `a WebView that hasn't given a player token yet isn't closed for a slow mint, whoever set it up`() = runBlocking {
        val created = AtomicInteger()
        val minter = FakeMinter(slowPlayerMs = TIMEOUT_MS * 3) // a slow phone's first mints
        val generator = generator { created.incrementAndGet(); minter }

        // Call 1 sets it up and runs out in its first mint; call 2 takes it as the stored one (not
        // one it made) and runs out in its own mint, well past the hang threshold.
        assertNull(generator.getWebClientPoToken("video1", "session"))
        assertNull(generator.getWebClientPoToken("video2", "session"))
        delay(200)

        assertFalse("a WebView with no player token yet is left to its own watch", minter.closed)
        assertEquals(1, created.get())
    }

    @Test
    fun `the expiry margin scales down for a short-lived integrity token`() {
        assertEquals("a long token keeps the full 10 minutes", 600L, integrityTokenMarginSeconds(6 * 3600L))
        assertEquals("exactly 40 minutes: a quarter is the full margin", 600L, integrityTokenMarginSeconds(2400L))
        assertEquals("an 8-minute token is usable for 6 of them, not expired at birth", 120L, integrityTokenMarginSeconds(480L))
        assertEquals(0L, integrityTokenMarginSeconds(0L))
        assertEquals("a nonsense negative life gives no margin", 0L, integrityTokenMarginSeconds(-5L))
    }

    @Test
    fun `two stray late script errors with another failure between them don't turn tokens off`() = runBlocking {
        val created = AtomicInteger()
        val gates = List(3) { CompletableDeferred<Unit>() }
        val landed = List(3) { CompletableDeferred<Unit>() }
        val generator = generator {
            when (created.incrementAndGet()) {
                1 -> { gates[0].await(); landed[0].complete(Unit); throw BadWebViewException("SyntaxError (late)") }
                2 -> { gates[1].await(); landed[1].complete(Unit); throw PoTokenException("botguard said no") }
                3 -> { gates[2].await(); landed[2].complete(Unit); throw BadWebViewException("SyntaxError (late)") }
                else -> FakeMinter()
            }
        }

        // Each set-up fails only after its caller has given up, so only the set-up sees it.
        for (i in 0..2) {
            assertNull(generator.getWebClientPoToken("video$i", "session"))
            gates[i].complete(Unit)
            landed[i].await()
            delay(200) // the failure lands on the set-up
        }

        assertEquals(
            "not two in a row, so tokens stay on",
            "pot-video3", generator.getWebClientPoToken("video3", "session")?.playerRequestPoToken,
        )
    }

    @Test
    fun `a call that joins a set-up someone else started gets null, not that set-up's error`() = runBlocking {
        val created = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val generator = generator {
            if (created.incrementAndGet() == 1) { gate.await(); throw PoTokenException("init timed out") }
            FakeMinter()
        }

        assertNull(generator.getWebClientPoToken("video1", "session")) // starts it, gives up
        val joined = async(Dispatchers.Default) {
            runCatching { generator.getWebClientPoToken("video2", "session") }
        }
        delay(100)
        gate.complete(Unit) // the earlier set-up now fails while video2 waits on it

        val result = joined.await()
        assertTrue("falls back quietly, as on a timeout", result.isSuccess)
        assertNull(result.getOrNull())
    }

    @Test
    fun `a broken WebView turns tokens off at its second set-up in a row`() = runBlocking {
        val created = AtomicInteger()
        val generator = generator {
            created.incrementAndGet()
            throw BadWebViewException("SyntaxError")
        }

        assertNull(generator.getWebClientPoToken("video1", "session")) // one more try next time
        assertNull(generator.getWebClientPoToken("video2", "session")) // the second: tokens off
        assertNull(generator.getWebClientPoToken("video3", "session"))
        assertEquals("one more try, then off", 2, created.get())
    }

    @Test
    fun `a WebView that sat ready a long time and then hangs is closed when a call runs out`() = runBlocking {
        val ready = CompletableDeferred<Unit>()
        val minter = FakeMinter(hangOn = "video2")
        val generator = generator { ready.await(); minter }

        assertNull(generator.getWebClientPoToken("video1", "session"))
        ready.complete(Unit)
        until("the set-up has finished and sits ready") { generator.hasReadySetUp() }
        delay(TIMEOUT_MS * 2 + 300) // sits ready past what counts as new

        assertNull(generator.getWebClientPoToken("video2", "session")) // its mint hangs
        until("the hung WebView is closed") { minter.closed }
    }
}
