package com.opentune.data.connect

import com.opentune.data.together.NostrEvent
import com.opentune.data.together.CatchUp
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
        // The one on this device stays after the add-on it followed here.
        assertEquals(
            listOf(Item("url:https://new.example/"), Item("url:https://x.example/", on = false), Item(null), Item("admin:a", admin = true, on = false)),
            out,
        )
    }

    @Test fun addOnsNotSharedKeepTheirPlace() {
        val local = listOf(Item(null), Item("url:https://x.example/"), Item("admin:b", admin = true), Item("url:https://y.example/"))
        // "b" isn't published on the other device: it stays between x and y, the local one first.
        val out = applied(local, listOf(own("x"), own("y")))
        assertEquals(listOf(Item(null), Item("url:https://x.example/"), Item("admin:b", admin = true), Item("url:https://y.example/")), out)
    }

    @Test fun publishedAddOnsKeepToTheCatalog() {
        val local = listOf(Item("admin:a", admin = true), Item("admin:b", admin = true))
        // "c" isn't published here yet: not made. "b" isn't named: kept where it was.
        val out = applied(local, listOf(admin("c"), admin("a", on = false)))
        assertEquals(listOf(Item("admin:a", admin = true, on = false), Item("admin:b", admin = true)), out)
    }

    @Test fun aBoxIsCleanedBeforeItIsTaken() {
        val many = (1..30).map { own("s$it") }
        val odd = listOf(SyncedAddon(), SyncedAddon(admin = "bad id!"), SyncedAddon(url = "ftp://x/"), SyncedAddon(url = "https://192.168.1.5/"), own("s1"))
        val clean = AddonSyncRules.clean(many + odd)
        assertEquals(AddonSyncRules.MAX_OWN, clean.size)
        assertEquals(many.take(AddonSyncRules.MAX_OWN), clean)
    }

    @Test fun addOnsOnThePersonsOwnNetworkAreNeverShared() {
        listOf(
            "http://127.0.0.1:8787/", "https://localhost:8443/", "https://192.168.1.20/", "https://10.0.0.2/x/", "https://172.20.1.1/",
            "https://100.100.1.1/", "https://169.254.1.1/", "https://nas.local/", "https://nas/", "https://[::1]/", "https://[fd00::1]/",
            "https://box.lan/", "https://box.home.arpa/", "http://addon.example.com/", "https://user:pw@addon.example.com/",
            // A trailing dot names the same host.
            "https://localhost.:8443/", "https://nas.local./",
        ).forEach { assertFalse(it, AddonSyncRules.shareable(it)) }
        listOf("https://addon.example.com/key/abc/", "https://8.8.8.8/", "https://172.32.0.1/").forEach { assertTrue(it, AddonSyncRules.shareable(it)) }
    }

    @Test fun mergingKeepsTheGroupsListFirst() {
        val merged = AddonSyncRules.merged(listOf(own("a"), admin("p")), listOf(own("b"), own("a", on = false), admin("q")))
        assertEquals(listOf(own("a"), admin("p"), own("b"), admin("q")), merged)
        assertTrue(AddonSyncRules.canCombine((1..10).map { own("g$it") }, (1..10).map { own("m$it") }))
        assertFalse(AddonSyncRules.canCombine((1..10).map { own("g$it") }, (1..11).map { own("m$it") }))
    }

    @Test fun whatADeviceCantTakeIsSaidOnInPlace() {
        val incoming = listOf(own("a"), admin("new"), own("b"), own("c"))
        val here = listOf(own("a"), own("b"))
        val kept = AddonSyncRules.keptOf(incoming, here)
        assertEquals(listOf(KeptAddon("url:https://a.example/", admin("new")), KeptAddon("url:https://b.example/", own("c"))), kept)
        assertEquals(incoming, AddonSyncRules.withKept(here, kept))
    }

    // ---- Between devices -------------------------------------------------------------------

    /** One relay the devices share: it keeps the newest box and hands it to every new subscription. */
    private class Relay {
        var kept: NostrEvent? = null
        var said = 0
        /** The kept box reaches a new subscription this long after the relay said it was through (a slow relay). */
        var lateMs = 0L
        /** Sends that are taken but never get anywhere (a dead socket). */
        var lose = 0
        /** How long a send takes to reach the others (a slow relay, a phone put away). */
        var liveMs = 0L
        private val live = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 64)
        private val later = CoroutineScope(SupervisorJob() + Dispatchers.Default)

        inner class Link : RoomTransport {
            private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            override val events = MutableSharedFlow<NostrEvent>(replay = 8, extraBufferCapacity = 64)
            override val connected = MutableStateFlow(0)
            override val catchUp = MutableStateFlow(CatchUp())
            init {
                scope.launch { live.collect { if (connected.value > 0) events.emit(it) } }
                up()
            }
            fun up() {
                val k = kept
                connected.value = 1
                catchUp.value = CatchUp(1, 0)
                if (lateMs == 0L) {
                    k?.let { events.tryEmit(it) }
                    catchUp.value = CatchUp(1, 1)
                } else {
                    catchUp.value = CatchUp(1, 1)
                    scope.launch { delay(lateMs); k?.let { events.emit(it) } }
                }
            }
            fun down() { connected.value = 0; catchUp.value = CatchUp() }
            override fun start() {}
            override fun publish(event: NostrEvent): Boolean {
                if (connected.value == 0) return false
                if (lose > 0) { lose--; return true }
                said++
                if (kept.let { it == null || event.createdAt >= it.createdAt }) kept = event
                if (liveMs == 0L) live.tryEmit(event) else later.launch { delay(liveMs); live.emit(event) }
                return true
            }
            override fun close() { scope.cancel() }
        }
    }

    private class FakeList(start: List<SyncedAddon>, private val clock: () -> Long) : SyncedAddonList {
        val items = MutableStateFlow(start)
        /** Add-ons this device can't take (one published here later, say). */
        var refuse = emptySet<String>()
        override var editedAt = 0L
        override fun shared() = items.value
        override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        fun edit(to: List<SyncedAddon>) { items.value = to; editedAt = clock(); changes.tryEmit(Unit) }
        override suspend fun take(incoming: List<SyncedAddon>) {
            items.value = AddonSyncRules.apply(items.value, incoming, { it.ref }, { it.admin != null }, { s, on -> s.copy(on = on) }, { it.takeIf { s -> s.ref !in refuse } })
        }
    }

    private class Store : AddonSyncStore {
        override var at = 0L
        override var seenEdit = 0L
        override var settled = false
        override var alone = false
        override var aloneAt = 0L
        override var kept = emptyList<KeptAddon>()
        override var freshSaid = emptySet<String>()
        override var freshSeen = emptyMap<String, Long>()
    }

    private inner class Device(val id: String, relay: Relay, start: List<SyncedAddon>, val store: Store = Store(), list: FakeList? = null) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val list = list ?: FakeList(start, ::tick)
        val link = relay.Link()
        val arrived = mutableListOf<AddonArrival>()
        val sync = AddonsSync(AddonMail(secret), id, link, this.list, store, scope, ::tick, myName = { id.uppercase() }, settleMs = 50, storedWaitMs = 300, graceMs = 50)
        init {
            scope.launch { sync.arrivals.collect { synchronized(arrived) { arrived += it } } }
            sync.start()
        }
        fun stop() { sync.stop(); link.close(); scope.cancel() }
    }

    private var now = 1_000_000L
    @Synchronized private fun tick(): Long = now++

    private fun waitFor(what: () -> Boolean) = runBlocking {
        repeat(250) { if (what()) return@runBlocking; delay(20) }
        assertTrue("timed out", what())
    }

    private fun Relay.list(): List<SyncedAddon>? = kept?.let { AddonMail(secret).open(it)?.sources }
    private fun Relay.box(): AddonsBox? = kept?.let { AddonMail(secret).open(it) }

    /** A list without where its add-ons were added, to compare. */
    private fun List<SyncedAddon>.bare() = map { it.copy(from = null) }

    @Test fun aChangeOnOneDeviceReachesTheOther() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(admin("a"), own("x")))
        waitFor { relay.kept != null && phone.store.settled }
        // A fresh device with only the published add-ons takes the list without asking.
        val tv = Device("tv", relay, listOf(admin("a")))
        waitFor { tv.list.items.value.bare() == listOf(admin("a"), own("x")) }
        assertNull(tv.sync.question.value)
        // It's told where the new one was added.
        waitFor { tv.arrived == listOf(AddonArrival("x", "PHONE")) }

        phone.list.edit(listOf(own("x", on = false), own("y"), admin("a")))
        waitFor { tv.list.items.value.bare() == listOf(own("x", on = false), own("y"), admin("a")) }
        // Taken, it isn't said back.
        val said = relay.said
        runBlocking { delay(300) }
        assertEquals(said, relay.said)
        phone.stop(); tv.stop()
    }

    @Test fun anOldListComingBackDoesntOverwriteANewerOne() {
        val relay = Relay()
        val tvStore = Store()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null }
        val tv = Device("tv", relay, listOf(), tvStore)
        waitFor { tv.list.items.value.bare() == listOf(own("x")) }
        val tvList = tv.list
        tv.stop()
        // Changed on the phone while the TV was off.
        phone.list.edit(listOf(own("x"), own("new")))
        waitFor { relay.list()?.bare() == listOf(own("x"), own("new")) }
        // The TV comes back with its unchanged old list: it takes the new one, and says nothing of its own.
        val back = Device("tv", relay, listOf(), tvStore, tvList)
        waitFor { back.list.items.value.bare() == listOf(own("x"), own("new")) }
        runBlocking { delay(300) }
        assertEquals(listOf(own("x"), own("new")), relay.list()?.bare())
        assertEquals(listOf(own("x"), own("new")), phone.list.items.value.bare())
        phone.stop(); back.stop()
    }

    @Test fun aChangeMadeOfflineCountsFromWhenItWasMade() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null }
        val tv = Device("tv", relay, listOf())
        waitFor { tv.list.items.value.bare() == listOf(own("x")) }
        // The TV's answer reached the phone: its list was merged, so a change made there is an edit like any.
        waitFor { !phone.store.alone }
        // The phone loses its relays and is changed; then the TV is changed, later.
        phone.link.down()
        phone.list.edit(listOf(own("x"), own("phone-only")))
        runBlocking { delay(100) }
        tv.list.edit(listOf(own("x", on = false)))
        waitFor { relay.list()?.bare() == listOf(own("x", on = false)) }
        // Back, the phone's older change gives way to the TV's.
        phone.link.up()
        waitFor { phone.list.items.value.bare() == listOf(own("x", on = false)) }
        runBlocking { delay(300) }
        assertEquals(listOf(own("x", on = false)), relay.list()?.bare())
        phone.stop(); tv.stop()
    }

    @Test fun aChangeMadeOfflineIsSaidOnceTheRelaysAreBack() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null }
        phone.link.down()
        phone.list.edit(listOf(own("x"), own("y")))
        runBlocking { delay(200) }
        phone.link.up()
        waitFor { relay.list()?.bare() == listOf(own("x"), own("y")) }
        phone.stop()
    }

    @Test fun aListLostInADeadSocketIsSentAgainAfterAReconnect() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null }
        relay.lose = 1
        phone.list.edit(listOf(own("x"), own("y")))
        runBlocking { delay(300) }
        assertEquals(listOf(own("x")), relay.list()?.bare())
        phone.link.down()
        runBlocking { delay(100) }
        phone.link.up()
        waitFor { relay.list()?.bare() == listOf(own("x"), own("y")) }
        phone.stop()
    }

    @Test fun aGroupListComingLateIsntOverwritten() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), admin("a")))
        waitFor { relay.kept != null }
        phone.stop()
        // A fresh TV, published add-ons only, on a relay slow with the kept list: it says its own
        // first, then the phone's turns up. The phone's add-on isn't lost.
        relay.lateMs = 400
        val tv = Device("tv", relay, listOf(admin("a")))
        waitFor { tv.list.items.value.bare() == listOf(own("x"), admin("a")) }
        waitFor { relay.list()?.bare() == listOf(own("x"), admin("a")) }
        tv.stop()
    }

    @Test fun aDeviceThatHearsNothingDoesntWipeTheOthersWhileTheyreOnline() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), admin("a")))
        waitFor { relay.kept != null && phone.store.settled }
        // A fresh TV with published add-ons only, that can't get the kept list in time (on a relay
        // it can't reach, say) while the phone is still online: it says nothing of its own.
        relay.lateMs = 5_000
        val said = relay.said
        val tv = Device("tv", relay, listOf(admin("a")))
        waitFor { tv.store.settled }
        runBlocking { delay(400) }
        assertEquals(said, relay.said)
        assertEquals(listOf(own("x"), admin("a")), phone.list.items.value.bare())
        // Once the phone says its list again (a change), the TV takes it.
        phone.list.edit(listOf(own("x"), own("y"), admin("a")))
        waitFor { tv.list.items.value.bare() == listOf(own("x"), own("y"), admin("a")) }
        phone.stop(); tv.stop()
    }

    @Test fun aGroupListComingLateIsAskedAboutWhenBothHaveTheirOwn() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null }
        phone.stop()
        relay.lateMs = 400
        val pc = Device("pc", relay, listOf(own("y")))
        waitFor { pc.sync.question.value != null }
        assertEquals(AddonSyncQuestion(theirs = 1, mine = 1), pc.sync.question.value)
        pc.sync.answer(AddonSyncChoice.BOTH)
        waitFor { relay.list()?.bare() == listOf(own("x"), own("y")) }
        pc.stop()
    }

    @Test fun aListNeverMergedIsntTakenOverTheGroupsOwn() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), admin("a")))
        waitFor { relay.kept != null && phone.store.settled }
        // A PC where the person added an add-on, turned on without hearing the group's list in time:
        // it says its own, newer by its edit, but never merged with the group's.
        relay.lateMs = 5_000
        val pcList = FakeList(emptyList(), ::tick).apply { edit(listOf(own("y"))) }
        val pc = Device("pc", relay, emptyList(), list = pcList)
        waitFor { relay.list()?.bare() == listOf(own("y")) }
        // The phone doesn't take it as an edit and drop x: it asks, its own list untouched.
        waitFor { phone.sync.question.value != null }
        assertEquals(listOf(own("x"), admin("a")), phone.list.items.value.bare())
        phone.sync.answer(AddonSyncChoice.BOTH)
        waitFor { pc.list.items.value.bare().map { it.ref }.containsAll(listOf(own("x").ref, own("y").ref)) }
        assertTrue(phone.list.items.value.bare().map { it.ref }.containsAll(listOf(own("x").ref, own("y").ref)))
        phone.stop(); pc.stop()
    }

    @Test fun aRemovalOnTheFirstDeviceIsTakenByOneThatJoinedWithTheSameList() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        // Another device joins with the same list and answers the phone's fresh one, but the answer is slow.
        relay.liveMs = 300
        val web = Device("web", relay, listOf(own("x"), own("y")))
        waitFor { web.store.settled }
        // The phone removes y before it hears the answer, then x: each is taken without asking.
        phone.list.edit(listOf(own("x")))
        waitFor { web.list.items.value.bare() == listOf(own("x")) }
        phone.list.edit(emptyList())
        waitFor { web.list.items.value.bare().isEmpty() }
        assertNull(web.sync.question.value)
        phone.stop(); web.stop()
    }

    @Test fun aRemovalBeforeTheAnswerKeepsWhatTheOtherDeviceAdded() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        // A PC with z besides combines the phone's fresh list; its answer is slow.
        relay.liveMs = 300
        val pc = Device("pc", relay, listOf(own("x"), own("y"), own("z")))
        waitFor { pc.store.settled }
        // The phone removes y before the answer comes: y goes on both, and z comes to the phone.
        phone.list.edit(listOf(own("x")))
        waitFor { phone.list.items.value.bare() == listOf(own("x"), own("z")) && pc.list.items.value.bare() == listOf(own("x"), own("z")) }
        runBlocking { delay(1000) }
        assertEquals(listOf(own("x"), own("z")), phone.list.items.value.bare())
        assertEquals(listOf(own("x"), own("z")), pc.list.items.value.bare())
        assertNull(pc.sync.question.value)
        assertNull(phone.sync.question.value)
        phone.stop(); pc.stop()
    }

    @Test fun aRemovalMadeBeforeADeviceSawAnyListFromItIsAskedAboutNotAppliedToItsOwnAddOn() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        // Nobody answered yet: the phone removes y, and its next fresh list says so.
        phone.list.edit(listOf(own("x")))
        waitFor { relay.list()?.bare() == listOf(own("x")) }
        assertEquals(listOf(AddonSyncRules.tagOf(own("y").ref)), relay.box()!!.gone)
        phone.stop()
        // A TV that has y itself and never saw the phone's first list: its own y isn't dropped on the phone's say-so.
        val tv = Device("tv", relay, listOf(own("x"), own("y")))
        waitFor { tv.sync.question.value != null }
        assertEquals(AddonSyncQuestion(theirs = 1, mine = 2, canCombine = true), tv.sync.question.value)
        runBlocking { delay(300) }
        assertEquals(listOf(own("x"), own("y")), tv.list.items.value.bare())
        tv.stop()
        // A PC with one more of its own is asked just the same, and the pick decides.
        val pc = Device("pc", relay, listOf(own("x"), own("y"), own("w")))
        waitFor { pc.sync.question.value != null }
        assertEquals(3, pc.sync.question.value!!.mine)
        pc.sync.answer(AddonSyncChoice.THEIRS)
        runBlocking { delay(800) }
        assertEquals(listOf(own("x")), pc.list.items.value.bare())
        pc.stop()
    }

    @Test fun aQuestionShownAndNotAnsweredIsAskedAgainAfterARestartNotDecidedByWhatTheListSaid() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        // The phone removes y before anyone answered, so its next fresh list says y is gone.
        phone.list.edit(listOf(own("x")))
        waitFor { relay.list()?.bare() == listOf(own("x")) }
        phone.stop()
        // A PC with x and y of its own is asked, and the phone is not yet counted as heard from.
        val store = Store()
        val pc = Device("pc", relay, listOf(own("x"), own("y")), store)
        waitFor { pc.sync.question.value != null }
        assertEquals(AddonSyncQuestion(theirs = 1, mine = 2, canCombine = true), pc.sync.question.value)
        assertTrue(store.freshSeen.isEmpty())
        pc.stop()
        // Restarted without an answer: the same question again, and y is still there.
        val again = Device("pc", relay, emptyList(), store, list = pc.list)
        waitFor { again.sync.question.value != null }
        runBlocking { delay(300) }
        assertEquals(AddonSyncQuestion(theirs = 1, mine = 2, canCombine = true), again.sync.question.value)
        assertEquals(listOf(own("x"), own("y")), again.list.items.value.bare())
        // Keeping its own is the answer: only then the phone's list counts as taken in.
        again.sync.answer(AddonSyncChoice.MINE)
        waitFor { store.freshSeen.keys == setOf("phone") }
        again.stop()
    }

    @Test fun aListIgnoredBecauseOfWhatWasTakenInIsAnsweredSoItsDeviceMerges() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        val web = Device("web", relay, listOf(own("x"), own("y")))
        waitFor { web.store.settled && !phone.store.alone }
        runBlocking { delay(300) }
        // Sync turned off and on again on the phone: its state is gone, the relays keep nothing, and its list's last
        // change is older than the fresh list the web took in. It has z besides.
        phone.stop()
        relay.kept = null
        val reset = Device("phone", relay, emptyList(), list = FakeList(listOf(own("x"), own("y"), own("z")), ::tick))
        // The web answers, and the phone, never merged, merges: both have all three, and nobody is asked.
        waitFor { web.list.items.value.bare() == listOf(own("x"), own("y"), own("z")) && reset.list.items.value.bare() == listOf(own("x"), own("y"), own("z")) }
        assertNull(web.sync.question.value)
        assertNull(reset.sync.question.value)
        waitFor { !reset.store.alone }
        reset.stop(); web.stop()
    }

    @Test fun aFreshListReplayedManyTimesIsAnsweredOnce() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null && phone.store.settled }
        val old = relay.kept!!
        val web = Device("web", relay, listOf())
        waitFor { web.list.items.value.bare() == listOf(own("x")) && !phone.store.alone }
        runBlocking { delay(300) }
        val said = relay.said
        repeat(5) { web.link.events.tryEmit(old) }
        runBlocking { delay(600) }
        // One answer at most, for the same list however often a relay sends it.
        assertTrue("said ${relay.said - said}", relay.said - said <= 2)
        phone.stop(); web.stop()
    }

    @Test fun whatAnEarlierBuildKeptAsAddressesIsNotKept() {
        val relay = Relay()
        val store = Store().apply { freshSaid = setOf("url:https://secret.example/?token=abc", AddonSyncRules.tagOf(own("x").ref)) }
        val phone = Device("phone", relay, listOf(own("x")), store)
        waitFor { relay.kept != null }
        assertEquals(setOf(AddonSyncRules.tagOf(own("x").ref)), store.freshSaid.filterTo(HashSet()) { !it.contains("example") })
        assertTrue(store.freshSaid.none { it.contains("example") })
        phone.stop()
    }

    @Test fun keepingMineWhenAskedKeepsWhatTheOtherDeviceRemoved() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        phone.list.edit(listOf(own("x")))
        waitFor { relay.box()?.gone == listOf(AddonSyncRules.tagOf(own("y").ref)) }
        phone.stop()
        // A browser with its own y and w is asked, about its list as it is, and keeps its own.
        val web = Device("web", relay, listOf(own("y"), own("w")))
        waitFor { web.sync.question.value != null }
        assertEquals(2, web.sync.question.value!!.mine)
        web.sync.answer(AddonSyncChoice.MINE)
        waitFor { web.store.settled }
        runBlocking { delay(300) }
        assertEquals(listOf(own("y"), own("w")), web.list.items.value.bare())
        web.stop()
    }

    @Test fun aDeviceWhoseOnlyAddOnWasRemovedElsewhereIsAskedNotDroppedSilently() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        phone.list.edit(listOf(own("x")))
        waitFor { relay.box()?.gone == listOf(AddonSyncRules.tagOf(own("y").ref)) }
        phone.stop()
        // A PC that has its own y, the only one it has: asked, and nothing is dropped before the person picks.
        val pc = Device("pc", relay, listOf(own("y")))
        waitFor { pc.sync.question.value != null }
        assertEquals(AddonSyncQuestion(theirs = 1, mine = 1, canCombine = true), pc.sync.question.value)
        runBlocking { delay(300) }
        assertEquals(listOf(own("y")), pc.list.items.value.bare())
        pc.stop()
    }

    @Test fun bothTogetherGivesWhatTheQuestionCounted() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        phone.list.edit(listOf(own("x")))
        waitFor { relay.box()?.gone == listOf(AddonSyncRules.tagOf(own("y").ref)) }
        phone.stop()
        val web = Device("web", relay, listOf(own("y"), own("w")))
        waitFor { web.sync.question.value != null }
        assertEquals(2, web.sync.question.value!!.mine)
        web.sync.answer(AddonSyncChoice.BOTH)
        // The group's list first, then this device's: nothing the question counted is left out.
        waitFor { web.list.items.value.bare() == listOf(own("x"), own("y"), own("w")) }
        web.stop()
    }

    @Test fun anOldFreshListReplayedAfterARestartDeletesNothing() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        phone.list.edit(listOf(own("x")))
        waitFor { relay.box()?.gone == listOf(AddonSyncRules.tagOf(own("y").ref)) }
        val old = relay.kept!!
        // The web joins with y, never having seen the phone's first list: asked, and takes the phone's list (y goes
        // there too); the phone is told it was seen.
        val webStore = Store()
        val web = Device("web", relay, listOf(own("x"), own("y")), webStore)
        waitFor { web.sync.question.value != null }
        web.sync.answer(AddonSyncChoice.THEIRS)
        waitFor { web.store.settled && web.list.items.value.bare() == listOf(own("x")) && !phone.store.alone }
        // y is added back on the phone, and the web is restarted (what it handled is gone from memory).
        phone.list.edit(listOf(own("x"), own("y")))
        waitFor { web.list.items.value.bare() == listOf(own("x"), own("y")) }
        val webList = web.list
        web.stop()
        val again = Device("web", relay, emptyList(), webStore, webList)
        // A relay that missed the later sends delivers the old fresh list (with y gone) again.
        runBlocking { delay(500) }
        again.link.events.tryEmit(old)
        runBlocking { delay(1000) }
        assertEquals(listOf(own("x"), own("y")), again.list.items.value.bare())
        assertEquals(listOf(own("x"), own("y")), phone.list.items.value.bare())
        assertNull(again.sync.question.value)
        phone.stop(); again.stop()
    }

    @Test fun theTagOfAnAddOnIsTheSameHereAsOnTheWeb() {
        // The web's test holds the same value (a short SHA-256 of the ref).
        assertEquals("0b2419bba366d62b", AddonSyncRules.tagOf("url:https://y.example/"))
    }

    @Test fun whatTheStateRemembersOfARemovedAddOnIsNotItsAddress() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        phone.list.edit(listOf(own("x")))
        waitFor { relay.box()?.gone != null }
        assertTrue(phone.store.freshSaid.none { it.contains("example") })
        assertEquals(setOf(AddonSyncRules.tagOf(own("x").ref), AddonSyncRules.tagOf(own("y").ref)), phone.store.freshSaid)
        phone.stop()
    }

    @Test fun aRemovalMadeOfflineSurvivesARestartBeforeTheAnswer() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        // The phone goes offline; the web answers its fresh list meanwhile.
        phone.link.down()
        val web = Device("web", relay, listOf(own("x"), own("y")))
        waitFor { web.store.settled && relay.box()?.over?.startsWith("phone@") == true }
        // Still offline, the person removes y; then the app is restarted (what it said is gone from memory).
        phone.list.edit(listOf(own("x")))
        runBlocking { delay(300) }
        phone.stop()
        val again = Device("phone", relay, emptyList(), phone.store, phone.list)
        waitFor { again.list.items.value.bare() == listOf(own("x")) && web.list.items.value.bare() == listOf(own("x")) }
        runBlocking { delay(1000) }
        assertEquals(listOf(own("x")), again.list.items.value.bare())
        assertEquals(listOf(own("x")), web.list.items.value.bare())
        again.stop(); web.stop()
    }

    @Test fun aDeviceResetWithAnotherListIsAskedAboutNotTakenAsAnEdit() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), own("y")))
        waitFor { relay.kept != null && phone.store.settled }
        val web = Device("web", relay, listOf(own("x"), own("y")))
        waitFor { web.store.settled }
        runBlocking { delay(300) }
        // Sync turned off and on again on the phone, with another list; the relays don't have the group's.
        phone.stop()
        relay.kept = null
        val reset = Device("phone", relay, emptyList(), list = FakeList(emptyList(), ::tick).apply { edit(listOf(own("z"))) })
        waitFor { web.sync.question.value != null }
        assertEquals(listOf(own("x"), own("y")), web.list.items.value.bare())
        reset.stop(); web.stop()
    }

    @Test fun aRemovalOnTheFirstDeviceIsntUndoneByOneThatCombined() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), admin("a")))
        waitFor { relay.kept != null && phone.store.settled }
        // A TV with only catalog add-ons combines and says the combined list as the newest.
        val tv = Device("tv", relay, listOf(admin("b")))
        waitFor { tv.store.settled && tv.list.items.value.bare().any { it.ref == own("x").ref } }
        waitFor { relay.list()?.any { it.ref == admin("b").ref } == true }
        runBlocking { delay(300) }
        // The phone removes x: the TV takes it, and x doesn't come back on the phone.
        phone.list.edit(phone.list.items.value.filter { it.ref != own("x").ref })
        waitFor { tv.list.items.value.bare().none { it.ref == own("x").ref } }
        runBlocking { delay(500) }
        assertTrue(phone.list.items.value.bare().none { it.ref == own("x").ref })
        assertNull(tv.sync.question.value)
        phone.stop(); tv.stop()
    }

    @Test fun aDeviceThatHasntMergedYetDoesntWipeTheOthersWithItsFirstChange() {
        // The phone shared {x} long ago and is off now; the relays this PC reaches don't keep the group's list.
        val phoneStore = Store().apply { settled = true; at = 1 }
        val relay = Relay()
        val pc = Device("pc", relay, listOf(own("y")))
        waitFor { relay.list()?.bare() == listOf(own("y")) }
        // A change on the PC before it ever heard the group's list: still fresh.
        pc.list.edit(listOf(own("y"), own("z")))
        waitFor { relay.list()?.bare() == listOf(own("y"), own("z")) }
        assertTrue(relay.box()!!.fresh)
        // The phone comes back: its x isn't dropped unasked.
        val phone = Device("phone", relay, listOf(own("x")), phoneStore)
        waitFor { phone.sync.question.value != null }
        assertEquals(listOf(own("x")), phone.list.items.value.bare())
        phone.sync.answer(AddonSyncChoice.BOTH)
        waitFor { pc.list.items.value.bare().toSet() == setOf(own("x"), own("y"), own("z")) }
        // Merged there, the PC's list is an edit like any from now on.
        waitFor { !pc.store.alone }
        pc.list.edit(listOf(own("x"), own("y")))
        waitFor { phone.list.items.value.bare() == listOf(own("x"), own("y")) }
        assertFalse(relay.box()!!.fresh)
        phone.stop(); pc.stop()
    }

    @Test fun aFreshListAlreadyHereIsAnsweredSoItStopsBeingFresh() {
        val relay = Relay()
        val pc = Device("pc", relay, listOf(own("y")))
        waitFor { relay.box()?.fresh == true }
        // The same list on the phone: nothing to ask, and the PC hears back from a list that isn't fresh.
        val phone = Device("phone", relay, listOf(own("y")), Store().apply { settled = true; at = 1 })
        waitFor { relay.box()?.by == "phone" && relay.box()?.fresh == false }
        waitFor { !pc.store.alone }
        assertNull(phone.sync.question.value)
        pc.list.edit(listOf(own("y"), own("w")))
        waitFor { phone.list.items.value.bare() == listOf(own("y"), own("w")) }
        phone.stop(); pc.stop()
    }

    @Test fun aListThePersonKeptTheirsOverIsntAskedAboutAgain() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null && phone.store.settled }
        val tv = Device("tv", relay, listOf())
        waitFor { !phone.store.alone }
        tv.stop()
        // Someone with the secret says a fresh list, again and again, each time as the newest.
        val mail = AddonMail(secret)
        val forged = AddonsBox(at = now + 60_000, by = "zz", sources = listOf(own("evil")), fresh = true)
        relay.Link().publish(mail.event(forged, now / 1000 + 1))
        waitFor { phone.sync.question.value != null }
        phone.sync.answer(AddonSyncChoice.MINE)
        waitFor { relay.box()?.by == "phone" }
        relay.Link().publish(mail.event(forged.copy(at = now + 120_000), now / 1000 + 5))
        runBlocking { delay(400) }
        assertNull(phone.sync.question.value)
        assertEquals(listOf(own("x")), phone.list.items.value.bare())
        phone.stop()
    }

    @Test fun aListFromFarAheadIsTakenAsFromALittleAhead() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null && phone.store.settled }
        // Another device takes the phone's list, and so the phone's is no longer fresh.
        val tv = Device("tv", relay, listOf())
        waitFor { tv.list.items.value.bare() == listOf(own("x")) && !phone.store.alone }
        tv.stop()
        // Someone with the secret (or a wrong clock) says a list from years ahead.
        val mail = AddonMail(secret)
        relay.Link().publish(mail.event(AddonsBox(at = now + 10L * 365 * 24 * 3600_000, by = "zz", sources = listOf(own("y"))), now / 1000 + 1))
        waitFor { phone.list.items.value.bare() == listOf(own("y")) }
        // A change made here a little later still wins.
        now += 11 * 60_000L
        phone.list.edit(listOf(own("z")))
        waitFor { relay.list()?.bare() == listOf(own("z")) }
        phone.stop()
    }

    @Test fun aGroupListComingLateAfterARestartIsAskedAbout() {
        val relay = Relay()
        // The PC's add-on, added before the phone's list was last changed.
        val pcList = FakeList(emptyList(), ::tick).apply { edit(listOf(own("y"))) }
        val phone = Device("phone", relay, listOf())
        waitFor { phone.store.settled }
        phone.list.edit(listOf(own("x")))
        waitFor { relay.list()?.bare() == listOf(own("x")) }
        phone.stop()
        // The PC settles without hearing it, and what it says never reaches the relay.
        relay.lateMs = 5_000
        relay.lose = 1
        val store = Store()
        val pc = Device("pc", relay, emptyList(), store, pcList)
        waitFor { store.settled && store.alone }
        runBlocking { delay(200) }
        pc.stop()
        // Restarted, it hears the phone's older list while catching up: asked about, y not dropped.
        relay.lateMs = 0
        val back = Device("pc", relay, emptyList(), store, pcList)
        waitFor { back.sync.question.value != null }
        assertEquals(listOf(own("y")), back.list.items.value.bare())
        back.stop()
    }

    @Test fun twoDifferentListsAskFirst() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x")))
        waitFor { relay.kept != null }
        val pc = Device("pc", relay, listOf(own("y")))
        waitFor { pc.sync.question.value != null }
        assertEquals(AddonSyncQuestion(theirs = 1, mine = 1), pc.sync.question.value)
        // Nothing taken or said while asking.
        runBlocking { delay(200) }
        assertEquals(listOf(own("y")), pc.list.items.value)

        pc.sync.answer(AddonSyncChoice.BOTH)
        waitFor { phone.list.items.value.bare() == listOf(own("x"), own("y")) }
        assertEquals(listOf(own("x"), own("y")), pc.list.items.value.bare())
        phone.stop(); pc.stop()
    }

    @Test fun bothTogetherIsntOfferedPastTwentyOwn() {
        val relay = Relay()
        val phone = Device("phone", relay, (1..15).map { own("p$it") })
        waitFor { relay.kept != null }
        val pc = Device("pc", relay, (1..10).map { own("c$it") })
        waitFor { pc.sync.question.value != null }
        assertFalse(pc.sync.question.value!!.canCombine)
        // Asked for anyway, nothing happens: none of the PC's add-ons is lost.
        pc.sync.answer(AddonSyncChoice.BOTH)
        runBlocking { delay(200) }
        assertEquals((1..10).map { own("c$it") }, pc.list.items.value)
        assertNotNull(pc.sync.question.value)
        pc.sync.answer(AddonSyncChoice.MINE)
        waitFor { phone.list.items.value.bare() == (1..10).map { own("c$it") } }
        phone.stop(); pc.stop()
    }

    @Test fun anAddOnADeviceCantTakeIsntRemovedThroughIt() {
        val relay = Relay()
        val phone = Device("phone", relay, listOf(own("x"), admin("only-phone"), own("y")))
        waitFor { relay.kept != null }
        val web = Device("web", relay, listOf(), list = FakeList(listOf(), ::tick).apply { refuse = setOf("admin:only-phone") })
        waitFor { web.list.items.value.bare() == listOf(own("x"), own("y")) }
        // A change on the web player says the list on with the add-on it couldn't take, in place.
        web.list.edit(listOf(own("x"), own("y", on = false)))
        waitFor { relay.list()?.bare() == listOf(own("x"), admin("only-phone"), own("y", on = false)) }
        waitFor { phone.list.items.value.bare() == listOf(own("x"), admin("only-phone"), own("y", on = false)) }
        phone.stop(); web.stop()
    }
}
