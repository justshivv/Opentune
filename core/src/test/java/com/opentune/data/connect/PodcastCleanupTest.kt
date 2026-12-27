package com.opentune.data.connect

import android.content.Context
import com.opentune.data.SecretSealer
import com.opentune.data.together.CleanupReplies
import com.opentune.data.together.Refusal
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.opentune.data.together.RelayLink
import com.opentune.data.together.RelayReceipt
import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PodcastCleanupTest {
    @Test fun cleanupSurvivesDisconnectAndWaitsForTheRightRelayToAcknowledge() = runBlocking {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("cleanup", Context.MODE_PRIVATE)
        val mail = PodcastMail(ConnectGroup.generate().secret)
        val sent = Channel<Pair<String, NostrEvent>>(Channel.UNLIMITED)
        val pool = object : RoomTransport {
            var open = "a"
            override val connected = MutableStateFlow(1)
            override val events = MutableSharedFlow<NostrEvent>()
            override val receipts = MutableSharedFlow<RelayReceipt>()
            override fun reachable() = listOf(open)
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent): Boolean = error("Unexpected broadcast")
            override fun publish(event: NostrEvent, relays: Collection<String>) = sent.trySend(relays.single() to event).isSuccess
        }
        fun restored() = PodcastCleanup(prefs, "group", "phone", listOf("a", "b"))
        val cleanup = restored()
        cleanup.remember("a", 2, 100)
        cleanup.remember("b", 2, 100)
        withTimeout(10_000) {
            val first = launch { cleanup.clear(mail, pool, 500) }
            val (url, event) = sent.receive()
            assertEquals("a", url)
            assertEquals(PodcastPart("phone", 2, PodcastBackup()), mail.open(event))
            pool.receipts.emit(RelayReceipt("b", event.id))
            pool.receipts.emit(RelayReceipt("a", event.id))
            while (prefs.all.keys.any { it.endsWith("_a") && prefs.getStringSet(it, emptySet())!!.isNotEmpty() }) kotlinx.coroutines.delay(5)
            first.cancelAndJoin()
            assertTrue(restored().pending())
            assertEquals(setOf(2), restored().knownIndices())
            pool.open = "b"
            val retry = launch { restored().clear(mail, pool, 500) }
            val (second, next) = sent.receive()
            assertEquals("b", second)
            assertEquals(PodcastPart("phone", 2, PodcastBackup()), mail.open(next))
            pool.receipts.emit(RelayReceipt(second, next.id))
            retry.join()
            assertFalse(restored().pending())
        }
    }

    private val prefs get() = RuntimeEnvironment.getApplication().getSharedPreferences("retired", Context.MODE_PRIVATE)

    private class Relay(private val refusal: Refusal? = null) : RoomTransport {
        val sent = mutableListOf<NostrEvent>()
        var closed = false
        override val connected = MutableStateFlow(1)
        override val events = MutableSharedFlow<NostrEvent>()
        override val receipts = MutableSharedFlow<RelayReceipt>(extraBufferCapacity = 8)
        override fun reachable() = listOf("a")
        override fun start() {}
        override fun close() { closed = true }
        override fun publish(event: NostrEvent): Boolean = error("Unexpected broadcast")
        override fun publish(event: NostrEvent, relays: Collection<String>): Boolean {
            assertEquals(listOf("a"), relays.toList())
            sent.add(event)
            return receipts.tryEmit(RelayReceipt("a", event.id, refusal))
        }
    }

    @Test fun formerGroupSurvivesRestartAndOnlyErasesTheRelayThatReceivedData() = runBlocking {
        val group = ConnectGroup.generate()
        val sealer = object : SecretSealer {
            override fun seal(plain: String): String {
                check(plain == group.encoded)
                return "sealed"
            }
            override fun open(sealed: String): String {
                check(sealed == "sealed")
                return group.encoded
            }
            override fun forget() = error("Unexpected key deletion")
        }
        val relay = Relay()
        fun queue() = PodcastCleanupQueue(prefs, sealer, "phone", listOf("a", "b")) { urls ->
            assertEquals(listOf("a"), urls)
            relay
        }
        val before = queue()
        before.parts(group.tag).remember("a", 2, 100)
        before.enqueue(group)
        assertFalse(prefs.all.values.contains(group.encoded))
        val restored = queue()
        assertEquals(setOf(group.tag), restored.pending())
        withTimeout(5000) { restored.drain() }
        assertEquals(PodcastPart("phone", 2, PodcastBackup()), PodcastMail(group.secret).open(relay.sent.single()))
        assertTrue(relay.closed)
        assertTrue(queue().pending().isEmpty())
        assertFalse(prefs.all.values.contains("sealed"))
    }

    @Test fun keystoreFailureNeverFallsBackToPlaintextAndSealingIsRetried() = runBlocking {
        val group = ConnectGroup.generate()
        var locked = true
        val sealer = object : SecretSealer {
            override fun seal(plain: String): String {
                check(!locked)
                return "sealed"
            }
            override fun open(sealed: String) = group.encoded
            override fun forget() = error("Unexpected key deletion")
        }
        val queue = PodcastCleanupQueue(prefs, sealer, "phone", listOf("a")) {
            assertTrue(prefs.all.values.contains("sealed"))
            Relay()
        }
        queue.parts(group.tag).remember("a", 0, 10)
        queue.enqueue(group)
        assertFalse(prefs.all.values.contains(group.encoded))
        assertEquals(setOf(group.tag), queue.pending())
        locked = false
        withTimeout(5000) { queue.drain() }
        assertTrue(queue.pending().isEmpty())
    }

    @Test fun permanentRefusalKeepsPartWithoutRetryingAfterRestart() = runBlocking {
        fun restored() = PodcastCleanup(prefs, "group", "phone", listOf("a", "b"))
        val relay = Relay(Refusal.Unwelcome)
        restored().remember("a", 1, 100)
        withTimeout(5000) { restored().clear(PodcastMail(ConnectGroup.generate().secret), relay, 50) }
        assertTrue(restored().pending())
        assertTrue(restored().due().isEmpty())
        assertEquals(1, relay.sent.size)
    }

    @Test fun anOldPartNotKnownOfIsRememberedAtEveryRelayThatHoldsIt() = runBlocking {
        val mail = PodcastMail(ConnectGroup.generate().secret)
        val parts = PodcastCleanup(prefs, "group", "phone", listOf("a", "b", "c"))
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(0)
            override val events = MutableSharedFlow<NostrEvent>()
            override val links = MutableSharedFlow<RelayLink>(extraBufferCapacity = 8)
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent): Boolean = error("Offline")
        }
        val sync = PodcastSync(mail, "phone", pool, cleanup = parts)
        sync.start(this)
        try {
            val old = PodcastBackup().subscription(com.opentune.data.podcasts.PodcastShow("MPSPrestore", "Show"), true, 10)
            withTimeout(5000) {
                val event = mail.event(PodcastPart("phone", 5, old), 100)
                // The pool passes the event on once, but says it of each relay.
                pool.events.emit(event)
                for (url in listOf("b", "c")) pool.links.emit(RelayLink.Stored(url, event))
                while (parts.due().size < 2) kotlinx.coroutines.delay(5)
            }
            assertEquals(listOf("b", "c"), parts.due())
            assertEquals(setOf(5), parts.knownIndices())
        } finally {
            sync.stop()
        }
    }

    @Test fun loginResendsOnlyTheOriginalReplacementAndWaitsForItsOwnReceipt() {
        val relay = CleanupReplies("wss://example.org")
        val sent = mutableListOf<String>()
        fun answer(id: String, refusal: Refusal?) =
            relay.answer(id, refusal, "replacement") { sent.add(it) }
        assertEquals(Refusal.Other, answer("part", Refusal.AuthRequired)?.refusal)
        relay.challenge = "test-challenge"
        assertEquals(null, answer("part", Refusal.AuthRequired))
        val auth = Json.parseToJsonElement(sent.single()).jsonArray
        assertEquals("AUTH", auth[0].jsonPrimitive.content)
        assertTrue(auth[1].jsonObject.getValue("tags").toString().contains("test-challenge"))
        assertEquals(null, answer(auth[1].jsonObject.getValue("id").jsonPrimitive.content, null))
        assertEquals("replacement", sent.last())
        assertEquals(RelayReceipt("wss://example.org", "part"), answer("part", null))
        assertEquals(Refusal.AuthRequired, answer("next", Refusal.AuthRequired)?.refusal)
        assertEquals(2, sent.size)
    }

    @Test fun silentOfflineAndTemporaryFailuresPersistGrowingDelays() = runBlocking {
        for (kind in listOf("silent", "offline", "temporary")) {
            var now = 1000L
            fun restored() = PodcastCleanup(prefs, kind, "phone", listOf("a")) { now }
            val mail = PodcastMail(ConnectGroup.generate().secret)
            var attempts = 0
            val relay = object : RoomTransport {
                override val connected = MutableStateFlow(if (kind == "offline") 0 else 1)
                override val events = MutableSharedFlow<NostrEvent>()
                override val receipts = MutableSharedFlow<RelayReceipt>(extraBufferCapacity = 4)
                override fun reachable() = listOf("a")
                override fun start() {}
                override fun close() {}
                override fun publish(event: NostrEvent): Boolean {
                    attempts++
                    if (kind == "temporary") receipts.tryEmit(RelayReceipt("a", event.id, Refusal.RateLimited))
                    return true
                }
            }
            restored().remember("a", 0, 100)
            repeat(2) { pass ->
                restored().clear(mail, relay, 50)
                assertEquals(now + (pass + 1) * 60_000L, restored().nextAttempt())
                restored().clear(mail, relay, 50)
                assertEquals(if (kind == "offline") 0 else pass + 1, attempts)
                now = restored().nextAttempt()!!
            }
        }
    }

    // Off (refused), on again (accepted), off: the links go at once, not when the old wait ends.
    @Test fun anEarlierRefusalDoesNotHoldUpErasingWhatWasAcceptedSince() = runBlocking {
        fun restored() = PodcastCleanup(prefs, "again", "phone", listOf("a", "b"))
        val mail = PodcastMail(ConnectGroup.generate().secret)
        restored().remember("a", 0, 100)
        restored().clear(mail, Relay(Refusal.Unwelcome), 50)
        assertTrue(restored().due().isEmpty())
        restored().accepted("a")
        assertEquals(listOf("a"), restored().due())
        restored().clear(mail, Relay(Refusal.Unwelcome), 50)
        assertTrue(restored().due().isEmpty())
        restored().forgetWaits()
        val relay = Relay()
        restored().clear(mail, relay, 50)
        assertEquals(1, relay.sent.size)
        assertFalse(restored().pending())
    }

    @Test fun aRelayRefusingForAWeekIsLeftAlone() = runBlocking {
        var now = 1000L
        fun restored() = PodcastCleanup(prefs, "never", "phone", listOf("a")) { now }
        val mail = PodcastMail(ConnectGroup.generate().secret)
        val relay = Relay(Refusal.Banned)
        restored().remember("a", 0, 100)
        repeat(PodcastCleanup.GIVE_UP_AFTER) {
            assertTrue(restored().pending())
            restored().clear(mail, relay, 50)
            now += 86_400_000L
        }
        assertFalse(restored().pending())
        assertEquals(PodcastCleanup.GIVE_UP_AFTER, relay.sent.size)
    }

    // Nothing is left to erase where a part was turned away, unless it was sent there before or
    // the relay never answered.
    @Test fun onlyWhatARelayMayHoldIsRemembered() = runBlocking {
        val parts = PodcastCleanup(prefs, "held", "phone", listOf("no", "silent", "before"))
        parts.remember("before", 0, 100)
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(3)
            override val events = MutableSharedFlow<NostrEvent>()
            override val receipts = MutableSharedFlow<RelayReceipt>(extraBufferCapacity = 8)
            val asked = Channel<String>(Channel.UNLIMITED)
            override fun reachable() = listOf("no", "silent", "before")
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent): Boolean = error("Unexpected broadcast")
            override fun publish(event: NostrEvent, relays: Collection<String>): Boolean {
                val url = relays.single()
                if (url != "silent") receipts.tryEmit(RelayReceipt(url, event.id, Refusal.Unwelcome))
                return asked.trySend(url).isSuccess
            }
        }
        val show = com.opentune.data.podcasts.PodcastShow("MPSPheld", "Show")
        val sync = PodcastSync(PodcastMail(ConnectGroup.generate().secret), "phone", pool, MutableStateFlow(0L),
            { PodcastBackup().subscription(show, true, 10) }, {}, interval = 5, pace = 0, cleanup = parts, receiptTimeoutMs = 50)
        sync.start(this)
        try {
            withTimeout(5000) {
                repeat(3) { pool.asked.receive() }
                while (parts.due().contains("no")) kotlinx.coroutines.delay(5)
            }
            assertEquals(listOf("silent", "before"), parts.due())
        } finally {
            sync.stop()
        }
    }

    @Test fun aRelayNotThereForAMonthIsTakenToBeGone() = runBlocking {
        var now = 1000L
        fun restored() = PodcastCleanup(prefs, "gone", "phone", listOf("a")) { now }
        val offline = object : RoomTransport {
            override val connected = MutableStateFlow(0)
            override val events = MutableSharedFlow<NostrEvent>()
            override val receipts = MutableSharedFlow<RelayReceipt>()
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent): Boolean = error("Offline")
        }
        val mail = PodcastMail(ConnectGroup.generate().secret)
        restored().remember("a", 0, 100)
        restored().clear(mail, offline, 20)
        now += PodcastCleanup.GONE_MS - 1
        restored().clear(mail, offline, 20)
        assertTrue(restored().pending())
        now = restored().nextAttempt()!!
        restored().clear(mail, offline, 20)
        assertFalse(restored().pending())
    }
}
