package com.opentune.data.connect

import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonSyncTest {
    private val secret = ByteArray(32) { 1 }

    private fun own(name: String, on: Boolean = true) = SyncedAddon(url = "https://$name.example/", name = name, on = on)
    private fun admin(id: String, on: Boolean = true) = SyncedAddon(admin = id, on = on)

    // ---- The box ---------------------------------------------------------------------------

    @Test fun aBoxOpensOnlyInItsGroup() {
        val mail = AddonMail(secret)
        val box = AddonsBox(at = 5, by = "phone", sources = listOf(admin("lossless"), own("mine", on = false)))
        val event = mail.event(box, 100)
        assertEquals(box, mail.open(event))
        assertNull(AddonMail(ByteArray(32) { 2 }).open(event))
        // The address with its token is only ever in the sealed part.
        assertFalse(event.content.contains("mine.example"))
        assertNull(mail.open(event.copy(tags = listOf(listOf("d", "other")))))
    }

    @Test fun opensWhatTheWebPlayerSealed() {
        val vectors = Json.parseToJsonElement(javaClass.getResource("/connect/addonsVectors.json")!!.readText()).jsonObject
        val mail = AddonMail(secret)
        assertEquals(vectors["author"]!!.jsonPrimitive.content, mail.author)
        assertEquals(vectors["tag"]!!.jsonPrimitive.content, mail.tag)
        val box = mail.open(NostrEvent.parse(vectors["event"]!!.jsonObject)!!)!!
        assertEquals("web000000001", box.by)
        assertEquals(listOf("admin:lossless", "url:https://mine.example/key/abc/"), box.sources.map { it.ref })
        assertFalse(box.sources[0].on)
        assertEquals("Mine", box.sources[1].name)
    }

    // ---- The rules -------------------------------------------------------------------------

    private data class Item(val ref: String?, val admin: Boolean = false, val on: Boolean = true)

    private fun applied(local: List<Item>, incoming: List<SyncedAddon>) = AddonSyncRules.apply(
        local, incoming, { it.ref }, { it.admin }, { i, on -> i.copy(on = on) }, { s -> Item(s.ref, on = s.on) },
    )

    @Test fun takingAListFollowsItsOrderSwitchesAndRemovals() {
        val local = listOf(Item("admin:a", admin = true), Item("url:https://x.example/"), Item("url:https://gone.example/"), Item(null))
        val out = applied(local, listOf(own("new"), own("x", on = false), admin("a", on = false)))
        assertEquals(
            listOf(Item("url:https://new.example/"), Item("url:https://x.example/", on = false), Item("admin:a", admin = true, on = false), Item(null)),
            out,
        )
    }

    @Test fun publishedAddOnsKeepToTheCatalog() {
        val local = listOf(Item("admin:a", admin = true), Item("admin:b", admin = true))
        // "c" isn't published here yet: not made. "b" isn't named: kept, at the end.
        val out = applied(local, listOf(admin("c"), admin("a", on = false)))
        assertEquals(listOf(Item("admin:a", admin = true, on = false), Item("admin:b", admin = true)), out)
    }

    @Test fun aBoxIsCleanedBeforeItIsTaken() {
        val many = (1..30).map { own("s$it") }
        val odd = listOf(SyncedAddon(), SyncedAddon(admin = "bad id!"), SyncedAddon(url = "ftp://x/"), own("s1"))
        val clean = AddonSyncRules.clean(many + odd)
        assertEquals(AddonSyncRules.MAX_OWN, clean.size)
        assertEquals(many.take(AddonSyncRules.MAX_OWN), clean)
    }

    @Test fun mergingKeepsTheGroupsListFirst() {
        val merged = AddonSyncRules.merged(listOf(own("a"), admin("p")), listOf(own("b"), own("a", on = false), admin("q")))
        assertEquals(listOf(own("a"), admin("p"), own("b"), admin("q")), merged)
    }

    // ---- Between devices -------------------------------------------------------------------

    /** One relay the devices share: it keeps the newest box and hands it to every new subscription. */
    private class Relay {
        val connected = MutableStateFlow(1)
        private val live = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 64)
        var kept: NostrEvent? = null
        var said = 0

        fun transport(): RoomTransport {
            val caught = MutableSharedFlow<Unit>(replay = 1)
            val events = MutableSharedFlow<NostrEvent>(replay = 8, extraBufferCapacity = 64)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            return object : RoomTransport {
                override val events: SharedFlow<NostrEvent> = events
                override val connected: StateFlow<Int> = this@Relay.connected
                override val caughtUp: SharedFlow<Unit> = caught
                override fun start() {}
                init {
                    kept?.let { events.tryEmit(it) }
                    caught.tryEmit(Unit)
                    scope.launch { live.collect { events.emit(it) } }
                }
                override fun publish(event: NostrEvent): Boolean {
                    if (connected.value == 0) return false
                    said++
                    if (kept.let { it == null || event.createdAt >= it.createdAt }) kept = event
                    return live.tryEmit(event)
                }
                override fun close() { scope.cancel() }
            }
        }
    }

    private class FakeList(start: List<SyncedAddon>) : SyncedAddonList {
        val items = MutableStateFlow(start)
        override fun shared() = items.value
        override val changes: Flow<Unit> = items.drop(1).map { }
        override suspend fun take(incoming: List<SyncedAddon>) {
            items.value = AddonSyncRules.apply(items.value, incoming, { it.ref }, { it.admin != null }, { s, on -> s.copy(on = on) }, { it })
        }
    }

    private class Store : AddonSyncStore {
        override var takenAt = 0L
        override var said = ""
        override var settled = false
    }

    private class Device(val id: String, relay: Relay, start: List<SyncedAddon>, val store: Store = Store(), clock: () -> Long) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val list = FakeList(start)
        val sync = AddonsSync(AddonMail(ByteArray(32) { 1 }), id, relay.transport(), list, store, scope, clock, settleMs = 50, storedWaitMs = 500)
        init { sync.start() }
        fun stop() { sync.stop(); scope.cancel() }
    }

    private var now = 1_000_000L
    private fun tick(): Long = now++

    private fun waitFor(what: () -> Boolean) = runBlocking {
        repeat(200) { if (what()) return@runBlocking; delay(20) }
        assertTrue("timed out", what())
    }

    @Test fun aChangeOnOneDeviceReachesTheOther() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(admin("a"), own("x")), clock = ::tick)
        waitFor { relay.kept != null && phone.store.settled }
        // A fresh device with only the published add-ons takes the list without asking.
        val tv = Device("tv", relay, listOf(admin("a")), clock = ::tick)
        waitFor { tv.list.items.value == listOf(admin("a"), own("x")) }
        assertNull(tv.sync.question.value)

        phone.list.items.value = listOf(own("x", on = false), own("y"), admin("a"))
        waitFor { tv.list.items.value == listOf(own("x", on = false), own("y"), admin("a")) }
        // Taken, it isn't said back.
        val said = relay.said
        runBlocking { delay(300) }
        assertEquals(said, relay.said)
        phone.stop(); tv.stop()
    }

    @Test fun aChangeMadeBeforeTheRelaysAnsweredIsSaid() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")), clock = ::tick)
        waitFor { relay.kept != null }
        phone.stop()
        // Back with its list changed while it was away (or in the moment before the relays answered).
        val back = Device("phone", relay, listOf(own("x"), own("y")), phone.store, clock = ::tick)
        waitFor { AddonMail(secret).open(relay.kept!!)!!.sources == listOf(own("x"), own("y")) }
        back.stop()
    }

    @Test fun twoDifferentListsAskFirst() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")), clock = ::tick)
        waitFor { relay.kept != null }
        val pc = Device("pc", relay, listOf(own("y")), clock = ::tick)
        waitFor { pc.sync.question.value != null }
        assertEquals(AddonSyncQuestion(theirs = 1, mine = 1), pc.sync.question.value)
        // Nothing taken or said while asking.
        runBlocking { delay(200) }
        assertEquals(listOf(own("y")), pc.list.items.value)

        pc.sync.answer(AddonSyncChoice.BOTH)
        waitFor { phone.list.items.value == listOf(own("x"), own("y")) }
        assertEquals(listOf(own("x"), own("y")), pc.list.items.value)
        phone.stop(); pc.stop()
    }

    @Test fun anOldListComingBackDoesntOverwriteANewerOne() {
        val relay = Relay()
        val tvStore = Store()
        val phone = Device("phone", relay, listOf(own("x")), clock = ::tick)
        waitFor { relay.kept != null }
        val tv = Device("tv", relay, listOf(), tvStore, clock = ::tick)
        waitFor { tv.list.items.value == listOf(own("x")) }
        tv.stop()
        // Changed on the phone while the TV was off.
        phone.list.items.value = listOf(own("x"), own("new"))
        waitFor { phone.store.said == AddonSyncRules.fingerprint(listOf(own("x"), own("new"))) }
        val back = Device("tv", relay, listOf(own("x")), tvStore, clock = ::tick)
        waitFor { back.list.items.value == listOf(own("x"), own("new")) }
        assertNotNull(relay.kept)
        assertEquals(listOf(own("x"), own("new")), AddonMail(secret).open(relay.kept!!)!!.sources)
        phone.stop(); back.stop()
    }
}
