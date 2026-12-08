package com.opentune.data.connect

import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlayMailTest {
    private val secret = ByteArray(32) { 1 }
    /** A box the web player sealed (web/app/src/connect/playsVectors.json): each side opens the other's. */
    private val vectors = Json.parseToJsonElement(javaClass.getResource("/connect/playsVectors.json")!!.readText()).jsonObject

    private fun record(id: String, at: Long, ms: Long = 200_000, device: String? = null, fromAccount: Boolean = false) =
        PlayRecord(id, "Title $id", "Artist $id", null, "3:30", "Album $id", at, ms, fromAccount = fromAccount, device = device)

    @Test fun opensWhatTheWebPlayerSealed() {
        val mail = PlayMail(secret)
        assertEquals(vectors["author"]!!.jsonPrimitive.content, mail.author)
        assertEquals(vectors["tag"]!!.jsonPrimitive.content, mail.tag("phone0000001", "2026-12-08", 0))
        val event = NostrEvent.parse(vectors["event"]!!.jsonObject)!!
        val box = mail.open(event)!!
        assertEquals("phone0000001", box.device)
        assertEquals(listOf("dQw4w9WgXcQ", "abcdefghijk"), box.plays.map { it.videoId })
        assertEquals("Glasshouse", box.plays[0].albumName)
        assertNull(box.plays[1].albumName)
        assertEquals(31_000L, box.plays[1].listenedMs)
    }

    @Test fun aBoxOpensOnlyInItsGroupAndUnderItsOwnTag() {
        val mail = PlayMail(secret)
        val box = PlaysBox("pc", "2026-12-08", 0, listOf(SharedPlay("a", "A", "B", playedAt = 1L, listenedMs = 40_000)))
        val event = mail.event(box, 100)
        assertEquals(box, mail.open(event))
        assertNull(PlayMail(ByteArray(32) { 2 }).open(event))
        // Moved under another device's tag, it isn't read.
        val moved = event.copy(tags = listOf(listOf("d", mail.tag("phone", "2026-12-08", 0))))
        assertNull(mail.open(moved))
    }

    @Test fun onlyThisDevicesOwnPlaysAreShared() {
        val now = 1_765_190_000_000L
        val records = listOf(
            record("mine", now - 1_000),
            record("theirs", now - 2_000, device = "pc"),
            record("account", now - 3_000, fromAccount = true),
            record("old", now - 500L * 86_400_000),
        )
        assertEquals(listOf("mine"), PlayMailRules.shareable(records, now).map { it.videoId })
    }

    @Test fun boxesAreByDayAndSize() {
        val day = 86_400_000L
        val start = 1_765_152_000_000L // 2025-12-08T00:00Z
        val records = (0 until 90).map { record("s$it", start + it * 60_000L) } + record("next", start + day)
        val boxes = PlayMailRules.boxes("me", records)
        assertEquals(listOf("2025-12-08/0", "2025-12-08/1", "2025-12-09/0"), boxes.map { "${it.day}/${it.part}" })
        assertEquals(PlayMail.PER_BOX, boxes[0].plays.size)
        assertEquals("s0", boxes[0].plays.first().videoId)
        assertTrue(boxes.all { b -> b.plays.zipWithNext().all { it.first.playedAt <= it.second.playedAt } })
    }

    @Test fun sharedPlaysAreTakenOnceAndReplaceTheAccountsEcho() {
        History.clear()
        val at = 1_765_190_000_000L
        History.mergeShared(emptyList())
        // The account's history had the PC's play, at a guessed time that day.
        History.addImported(listOf(record("song", at + 3_600_000, fromAccount = true), record("other", at - 5_000)))
        val shared = listOf(record("song", at, device = "pc"), record("new", at + 10, device = "pc"))
        assertEquals(2, History.mergeShared(shared))
        assertEquals(0, History.mergeShared(shared))
        val ids = History.records.value.map { it.videoId to it.device }
        assertEquals(listOf("new" to "pc", "song" to "pc", "other" to null), ids)
        History.clear()
    }

    /** Relays that keep each box's newest version. */
    private class Relay(up: Boolean = true) {
        val kept = mutableMapOf<String, NostrEvent>()
        val live = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 256)
        val connected = MutableStateFlow(if (up) 1 else 0)
        var said = 0
        fun transport() = object : RoomTransport {
            override val events: SharedFlow<NostrEvent> = live
            override val connected: StateFlow<Int> = this@Relay.connected
            override fun start() {}
            override fun publish(event: NostrEvent): Boolean {
                if (connected.value == 0) return false
                said++
                synchronized(kept) { kept[event.tags.first { it[0] == "d" }[1]] = event }
                return live.tryEmit(event)
            }
            override fun close() {}
        }
        /** What a relay does for a new subscription: hands over every box it keeps. */
        suspend fun replay() = synchronized(kept) { kept.values.toList() }.forEach { live.emit(it) }
    }

    private class Store : PlaysStore {
        override var said: Map<String, String> = emptyMap()
        override var lastFull: Long = 0
    }

    @Test fun eachDeviceSaysOnlyWhatChangedAndTakesInTheOthers() = runBlocking {
        val now = System.currentTimeMillis()
        val relay = Relay()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val mail = PlayMail(secret)
        try {
            var phoneRecords = listOf(record("p1", now - 60_000))
            val taken = mutableListOf<PlayRecord>()
            val phone = PlaysSync(mail, "phone", relay.transport(), Store(), scope, { phoneRecords }, { taken += it; it.size }, pace = 0)
            val pcTaken = mutableListOf<PlayRecord>()
            val pc = PlaysSync(mail, "pc", relay.transport(), Store(), scope, { listOf(record("c1", now - 30_000)) }, { pcTaken += it; it.size }, pace = 0)
            pc.start()
            phone.start()
            delay(100)
            phone.sayChanged()
            pc.sayChanged()
            // Each said its box as it started, maybe before the other listened: the relay keeps them.
            relay.replay()
            delay(2_000)
            assertEquals(listOf("c1"), taken.map { it.videoId }.distinct())
            assertEquals(listOf("pc"), taken.map { it.device }.distinct())
            assertEquals(listOf("p1"), pcTaken.map { it.videoId }.distinct())
            // Said again with nothing new: nothing goes out.
            val before = relay.said
            phone.sayChanged()
            assertEquals(before, relay.said)
            // A new play that day: the day's box goes out again, with both.
            phoneRecords = listOf(record("p2", now - 1_000)) + phoneRecords
            phone.sayChanged()
            assertEquals(before + 1, relay.said)
            phone.stop(); pc.stop()
        } finally {
            scope.cancel()
        }
    }

    @Test fun withNoRelayTheBoxWaitsForTheNextTry() = runBlocking {
        val relay = Relay(up = false)
        val store = Store()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val sync = PlaysSync(PlayMail(secret), "phone", relay.transport(), store, scope, { listOf(record("p1", System.currentTimeMillis())) }, { 0 }, pace = 0)
            sync.sayChanged()
            assertTrue(store.said.isEmpty())
            assertEquals(0L, store.lastFull)
            relay.connected.value = 1
            sync.sayChanged()
            assertEquals(1, store.said.size)
            assertNotNull(relay.kept.values.firstOrNull())
        } finally {
            scope.cancel()
        }
    }
}
