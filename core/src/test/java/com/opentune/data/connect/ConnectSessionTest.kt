package com.opentune.data.connect

import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Two (or three) of a person's devices, each with a pretend player, talking
 * through an in-memory relay in real time, with every interval shortened.
 */
class ConnectSessionTest {
    private val thread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob() + thread)
    private val group = ConnectGroup.generate()
    private val fast = Timings(presenceMs = 200, goneMs = 700, stateMs = 100, commandMs = 400, transferMs = 400, tickMs = 20)
    private val hub = Hub()

    @After fun tearDown() {
        scope.cancel()
        thread.close()
    }

    private inner class Hub {
        val flow = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 1024)
        /** Devices that stopped hearing anything, without saying goodbye. */
        val deaf = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        /**
         * How the relays treat each message: the delays its copies arrive after. Empty drops
         * it, two copies duplicate it, a longer delay than the next message's reorders them.
         */
        @Volatile var rule: (ConnectMsg) -> List<Long> = { listOf(0L) }
        fun deliver(event: NostrEvent): Boolean {
            val msg = group.open(event.content)?.let(ConnectMsg::decode) ?: return flow.tryEmit(event)
            for (d in rule(msg)) {
                if (d == 0L) flow.tryEmit(event)
                else kotlinx.coroutines.GlobalScope.launch { kotlinx.coroutines.delay(d); flow.emit(event) }
            }
            return true
        }
        fun filed(e: NostrEvent, tags: Set<String>?) = tags == null || e.tags.any { it.size > 1 && it[0] == "t" && it[1] in tags }
        /** The relays each device hears on and can send to, by id; a device not here has no say (one before relays were told). */
        val relaysOf = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
        /** Where each device sent what, as it went: the relays named, or null for all of them. */
        // Outboxes append on worker threads while the test iterates over a snapshot.
        val routes = java.util.concurrent.CopyOnWriteArrayList<Triple<String, ConnectMsg, List<String>?>>()
        /** What each device filed each message under (its "t" tags). */
        val filedAs = java.util.Collections.synchronizedList(mutableListOf<Triple<String, ConnectMsg, List<String>>>())
        private fun note(id: String, event: NostrEvent, relays: List<String>?) {
            group.open(event.content)?.let(ConnectMsg::decode)?.let {
                routes += Triple(id, it, relays)
                filedAs += Triple(id, it, event.tags.filter { t -> t.firstOrNull() == "t" }.map { t -> t[1] })
            }
        }
        /**
         * Like real relays, nothing goes out until the transport has connected, [connectMs] after it
         * starts, and only events filed under one of [tags] come in (null: all of them).
         */
        fun transport(id: String, connectMs: Long = 0, tags: Set<String>? = null) = object : RoomTransport {
            override fun hearing() = relaysOf[id].orEmpty()
            override fun reachable() = relaysOf[id].orEmpty()
            override fun publish(event: NostrEvent, relays: Collection<String>): Boolean {
                if (connected.value == 0) return false
                note(id, event, relays.toList())
                return deliver(event)
            }
            override val events: SharedFlow<NostrEvent> = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 1024).also { mine ->
                kotlinx.coroutines.GlobalScope.launch { flow.collect { if (id !in deaf && filed(it, tags)) mine.emit(it) } }
            }
            override val connected = MutableStateFlow(if (connectMs == 0L) 1 else 0)
            override fun start() {
                if (connectMs > 0) kotlinx.coroutines.GlobalScope.launch { kotlinx.coroutines.delay(connectMs); connected.value = 1 }
            }
            override fun publish(event: NostrEvent): Boolean {
                if (connected.value == 0) return false
                note(id, event, null)
                return deliver(event)
            }
            override fun close() = Unit
        }
    }

    private fun track(id: Char) = CTrack(id.toString().repeat(11), "Song $id", "Artist")

    private class FakePlayer(var playable: Boolean = true) : ConnectPlayer {
        var track: CTrack? = null
        var queue: List<CTrack> = emptyList()
        var playing = false
        /** Meant to play, but stalled to load: not moving. */
        var stalled = false
        var pos = 0L
        var vol = 1f
        val calls = mutableListOf<String>()
        override fun snapshot() = track?.let { Snapshot(it, false, playing && !stalled, pos, queue, vol, false, "off", wants = playing, autoplay = true) }
        override fun play() { calls += "play"; playing = true }
        override fun pause() { calls += "pause"; playing = false }
        override fun next() { calls += "next"; track = queue.firstOrNull(); queue = queue.drop(1); pos = 0 }
        override fun previous() { calls += "previous" }
        override fun seekTo(ms: Long) { calls += "seek $ms"; pos = ms }
        override fun setVolume(v: Float) { calls += "volume $v"; vol = v }
        override fun setShuffle(on: Boolean, smart: Boolean) { calls += if (smart) "shuffle $on smart" else "shuffle $on" }
        override fun setAutoplay(on: Boolean) { calls += "autoplay $on" }
        override fun setRepeat(mode: String) { calls += "repeat $mode" }
        override fun playTrack(t: CTrack) { calls += "playTrack ${t.id}"; track = t; playing = true }
        override fun addToQueue(ts: List<CTrack>) { calls += "add ${ts.size}"; queue = queue + ts }
        override fun playNext(ts: List<CTrack>) { calls += "playNext ${ts.size}"; queue = ts + queue }
        private fun at(at: Int, id: String): Int? = at.takeIf { queue.getOrNull(it)?.id == id } ?: queue.indexOfFirst { it.id == id }.takeIf { it >= 0 }
        override fun playQueued(at: Int, id: String): Boolean {
            val i = at(at, id) ?: return false
            calls += "jump $i"
            track = queue[i]; queue = queue.drop(i + 1)
            return true
        }
        override fun removeQueued(at: Int, id: String): Boolean {
            val i = at(at, id) ?: return false
            calls += "remove $i"
            queue = queue.filterIndexed { j, _ -> j != i }
            return true
        }
        override fun moveQueued(from: Int, to: Int, id: String): Boolean {
            val i = at(from, id) ?: return false
            if (to !in queue.indices) return false
            calls += "move $i $to"
            queue = queue.toMutableList().apply { add(to, removeAt(i)) }
            return true
        }
        override fun load(queue: List<CTrack>, index: Int, pos: Long, playing: Boolean): Boolean {
            calls += "load ${queue.size} $index $pos $playing"
            if (!playable) return false
            track = queue[index]; this.queue = queue.drop(index + 1); this.pos = pos; this.playing = playing
            return true
        }
    }

    private inner class Dev(
        val id: String,
        val name: String,
        val player: FakePlayer = FakePlayer(),
        val timings: Timings = fast,
        val connectMs: Long = 0,
        val g: ConnectGroup = group,
        val former: List<ConnectGroup> = emptyList(),
        /** How far this device's clock is off the real time (and so the others'). */
        val skew: Long = 0,
        /** What it does with remote-control input; null for a device that takes none (not a TV). */
        val remote: ((String, String) -> Boolean)? = null,
        /** What it does with settings offered to it; null for a device that takes none (a phone). */
        val offers: ((ConnectMsg.Settings, String) -> Unit)? = null,
        val metered: Boolean = false,
        /** Groups it knows were left because their secret got out: added to as others name them. */
        val left: MutableSet<String> = mutableSetOf(),
        /** Whether its former groups' devices are to be brought along (it just paired). */
        val bring: Boolean = false,
    ) {
        val view = MutableStateFlow(ConnectView(id, name))
        val notices = mutableListOf<String>()
        val movedTo = mutableListOf<String>()
        lateinit var session: ConnectSession
        lateinit var link: RoomTransport
        /** The inbox of its current session: a new one each start. */
        lateinit var inbox: String
        val clock = { System.currentTimeMillis() + skew }
        fun start(took: Long = 0): Dev {
            inbox = ConnectSession.newInbox()
            link = hub.transport(id, connectMs, ConnectSession.listenTags(g, inbox, former).toSet())
            session = ConnectSession(g, id, name, "phone", player, link, view, { t, n -> notices += t.replace("{0}", n) }, scope, timings, clock, moved = { movedTo += it }, former = former, took = took, remoteInput = remote ?: { _, _ -> false }, settingsOffered = offers, metered = { metered }, inbox = inbox, left = { left.toList() }, heardLeft = { left += it }, bring = bring)
            onLoop { session.start() }
            return this
        }
        /** Connect starting over here (the app's screen made again, a setting changed), the player left as it is. */
        fun restart(): Dev {
            val took = onLoop { session.tookAt }
            onLoop { session.stop() }
            return start(took)
        }
        fun others() = view.value.devices.map { it.id }.toSet()
        /**
         * Told to come over to [to], and nowhere else. Brought along, a device still speaking in its old
         * group is told again a moment after the first time (joining the group it's in does nothing).
         */
        fun toldOnly(to: ConnectGroup) = movedTo.isNotEmpty() && movedTo.all { it == to.encoded }
        /** Only from the session's thread (inside [eventually]). */
        fun hearsOf(other: String) = session.heardOn(other)
    }

    private fun <T> onLoop(f: () -> T): T = runBlocking { withContext(thread) { f() } }

    private fun eventually(what: String, ms: Long = 3_000, check: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < until) {
            if (onLoop(check)) return
            Thread.sleep(10)
        }
        throw AssertionError("never: $what")
    }

    /** The states [from] sends from now on, as they go out. */
    private fun statesFrom(from: String): MutableList<ConnectMsg.State> {
        val got = java.util.concurrent.CopyOnWriteArrayList<ConnectMsg.State>()
        val before = hub.rule
        hub.rule = { m -> if (m is ConnectMsg.State && m.from == from) got += m; before(m) }
        return got
    }

    /**
     * A device from before [ConnectMsg.Presence.lite]: says it's here, and nothing else; again every
     * [Timings.presenceMs], as a real one does, so a slow machine doesn't see it go between tests' steps.
     */
    private fun oldDevice(id: String) {
        val key = com.opentune.data.together.Schnorr.newPrivateKey()
        scope.launch {
            var seq = 0L
            while (true) {
                val hello = ConnectMsg.Presence(id, ++seq, System.currentTimeMillis(), name = "Old", form = "web")
                hub.deliver(NostrEvent.signed(key, ConnectSession.KIND, listOf(listOf("t", group.tag)), ConnectMsg.fit(hello, group)))
                delay(fast.presenceMs)
            }
        }
    }

    private val r = (1..8).map { "wss://r$it" }

    @Test fun aStateGoesToTwoRelaysEachDeviceHearsOn() {
        assertEquals(r.take(2), ConnectSession.route(r, listOf(r, r)))
        // Those that suit both best: heard by both, near the top of both lists.
        assertEquals(listOf(r[2], r[3]), ConnectSession.route(r, listOf(listOf(r[2], r[3], r[5]), listOf(r[0], r[2], r[3]))))
    }

    @Test fun fourDevicesWithNoTwoRelaysInCommonEachGetTwo() {
        val hears = listOf(listOf(r[0], r[1]), listOf(r[2], r[3]), listOf(r[4], r[5]), listOf(r[6], r[7]))
        assertEquals(r, ConnectSession.route(r, hears))
        // One relay shared by all and one more each: the shared one, and one more for each.
        val shared = listOf(listOf(r[7], r[0]), listOf(r[7], r[1]), listOf(r[7], r[2]), listOf(r[7], r[3]))
        val route = ConnectSession.route(r, shared)!!
        assertTrue(r[7] in route)
        shared.forEach { h -> assertEquals(2, route.count { it in h }) }
        assertEquals(5, route.size)
    }

    @Test fun aDeviceHeardOnOneReachableRelayGetsThatOne() {
        assertEquals(listOf(r[0], r[5]), ConnectSession.route(listOf(r[0], r[5]), listOf(listOf(r[5], r[6]), r)))
    }

    @Test fun theRelaysPickedAreTheOnesThatSuitEveryDevice() {
        // This device ranks r0 first, but the two others don't hear on it; they rank r5 and r6 first
        // and r2 third, which this one ranks high: r2 suits all three, r5 next.
        val route = ConnectSession.route(r, listOf(listOf(r[5], r[6], r[2]), listOf(r[6], r[5], r[2])))!!
        assertEquals(listOf(r[2], r[5]), route)
    }

    @Test fun everyRelayWhenADeviceCantBeReachedOrHasntSaid() {
        // Hears only on relays this device can't send to (banned here, down from here).
        assertEquals(null, ConnectSession.route(r.take(4), listOf(r, listOf(r[6], r[7]))))
        // A device too old to say where it hears.
        assertEquals(null, ConnectSession.route(r, listOf(r, null)))
        assertEquals(null, ConnectSession.route(emptyList(), listOf(r)))
    }

    @Test fun theStateGoesWhereTheOthersHearAndEverywhereForAnOldDevice() {
        hub.relaysOf["a"] = r; hub.relaysOf["b"] = listOf(r[3], r[4], r[5])
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("routed states") { hub.routes.count { it.first == "a" && it.second is ConnectMsg.State && it.third != null } >= 2 }
        val routed = hub.routes.filter { it.first == "a" && it.second is ConnectMsg.State }.mapNotNull { it.third }.last()
        assertEquals(listOf(r[3], r[4]), routed)
        // Only states without the queue go to a few relays: one with it goes everywhere, in case a
        // relay picked stopped passing things on.
        val states = hub.routes.filter { it.first == "a" && it.second is ConnectMsg.State }
        assertTrue(states.filter { it.third != null }.all { (it.second as ConnectMsg.State).kept })
        assertTrue(states.any { it.third == null })
        // A pause is a change: everywhere, as a paused device says nothing after it.
        val paused = hub.routes.size
        onLoop { a.player.playing = false; a.session.localChanged() }
        eventually("the pause went out") { hub.routes.toList().drop(paused).any { it.first == "a" && (it.second as? ConnectMsg.State)?.playing == false } }
        val pause = hub.routes.toList().drop(paused).first { it.first == "a" && (it.second as? ConnectMsg.State)?.playing == false }
        assertTrue("kept, but a change", (pause.second as ConnectMsg.State).kept)
        assertEquals(null, pause.third)
        onLoop { a.player.playing = true; a.session.localChanged() }
        // A presence with something to tell goes everywhere, one that only says "still here" where the
        // others hear, and everywhere again now and then.
        fun presences() = hub.routes.filter { it.first == "a" && it.second is ConnectMsg.Presence }.map { it.third }
        assertEquals(null, presences().first())
        eventually("a routine presence goes where b hears") { listOf(r[3], r[4]) in presences() }
        eventually("and everywhere again") { presences().let { null in it.drop(it.indexOf(listOf(r[3], r[4]))) } }
        eventually("b follows a") { b.view.value.controlling?.state?.track == track('x') }
        oldDevice("old")
        eventually("a hears the old device") { a.others() == setOf("b", "old") }
        val before = hub.routes.size
        eventually("a state to every relay") { hub.routes.toList().drop(before).any { it.first == "a" && it.second is ConnectMsg.State && it.third == null } }
    }

    @Test fun aNewInboxIsANewDeviceSoAPausedOneIsHeardAfterARestartWithoutAGoodbye() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('y'), track('z')); a.player.playing = false; a.session.localChanged() }
        eventually("b sees a") { b.view.value.devices.firstOrNull()?.state?.queue?.size == 2 }
        // b's process dies: no goodbye. a is paused, so it says nothing more on its own.
        hub.rule = { m -> if (m is ConnectMsg.Leave && m.from == "b") emptyList() else listOf(0L) }
        onLoop { b.session.stop() }
        val again = Dev("b", "Chrome").start()
        eventually("the new b is told about a at once", ms = 1_000) {
            again.view.value.devices.firstOrNull()?.state?.let { it.track == track('x') && it.queue == listOf(track('y'), track('z')) } == true
        }
    }

    @Test fun aDeviceDroppedAfterASilenceStillGetsTheStatesAWhile() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        val c = Dev("c", "TV").start()
        eventually("connected") { a.others() == setOf("b", "c") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        // c's network goes quiet: a hears nothing from it and drops it.
        hub.rule = { m -> if (m.from == "c") emptyList() else listOf(0L) }
        eventually("a drops c") { a.others() == setOf("b") }
        val before = hub.filedAs.size
        eventually("a state still to c's inbox") { hub.filedAs.toList().drop(before).any { it.first == "a" && it.second is ConnectMsg.State && c.inbox in it.third } }
    }

    @Test fun aStateGoesToTheOthersInboxesSoItDoesNotComeBack() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        val c = Dev("c", "TV").start()
        eventually("connected") { a.others() == setOf("b", "c") && b.others() == setOf("a", "c") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b and c follow a") { listOf(b, c).all { it.view.value.controlling?.state?.track == track('x') } }
        fun filed(type: Class<*>) = hub.filedAs.toList().filter { it.first == "a" && type.isInstance(it.second) }
        // The state: under b's and c's inboxes only, not the group's tag that a listens under too.
        eventually("a state to the inboxes") { filed(ConnectMsg.State::class.java).isNotEmpty() }
        assertTrue(filed(ConnectMsg.State::class.java).any { it.third.toSet() == setOf(b.inbox, c.inbox) })
        // Presence goes to everyone, under the group's tag.
        assertTrue(filed(ConnectMsg.Presence::class.java).all { it.third == listOf(group.tag) })
        // A command for a goes to a's inbox, and a acts on it.
        eventually("b controls a") { b.view.value.controlling?.id == "a" }
        assertTrue(onLoop { b.session.intercept("pause") })
        eventually("a paused") { "pause" in a.player.calls }
        eventually("answered") { b.view.value.pending.isEmpty() }
        assertTrue(hub.filedAs.toList().any { it.first == "b" && it.second is ConnectMsg.Command && it.third == listOf(a.inbox) })
        assertTrue(hub.filedAs.toList().any { it.first == "a" && it.second is ConnectMsg.Ack && it.third == listOf(b.inbox) })
    }

    @Test fun aRestartedDeviceHasANewInboxAndTheOthersSendThere() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b follows a") { b.view.value.controlling?.state?.track == track('x') }
        val old = b.inbox
        b.restart()
        assertTrue(b.inbox != old)
        val before = hub.filedAs.size
        onLoop { a.player.track = track('y'); a.session.localChanged() }
        eventually("a state to b's new inbox") { hub.filedAs.toList().drop(before).any { it.first == "a" && it.second is ConnectMsg.State && it.third == listOf(b.inbox) } }
        eventually("b follows a") { b.view.value.controlling?.state?.track == track('y') }
        // Nothing for b goes to the inbox of its last session any more.
        val after = hub.filedAs.size
        Thread.sleep(300)
        assertTrue(hub.filedAs.toList().drop(after).none { old in it.third })
    }

    @Test fun withAnOldDeviceInTheGroupEverythingGoesUnderTheGroupsTag() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        oldDevice("old")
        eventually("a hears the old device") { a.others() == setOf("b", "old") }
        val before = hub.filedAs.size
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("a state") { hub.filedAs.toList().drop(before).any { it.first == "a" && it.second is ConnectMsg.State } }
        val states = hub.filedAs.toList().drop(before).filter { it.first == "a" && it.second is ConnectMsg.State }
        assertTrue(states.all { it.third == listOf(group.tag) })
        // A message for the old device alone goes under the group's tag too: it has no inbox.
        eventually("a pings the old device") { hub.filedAs.toList().any { it.first == "a" && (it.second as? ConnectMsg.Ping)?.to == "old" } }
        assertTrue(hub.filedAs.toList().filter { it.first == "a" && (it.second as? ConnectMsg.Ping)?.to == "old" }.all { it.third == listOf(group.tag) })
        eventually("b still follows a") { b.view.value.controlling?.state?.track == track('x') }
    }

    @Test fun aRelayLostIsToldAtOnceAndOneFoundWaitsForThePresence() {
        val slow = fast.copy(presenceMs = 60_000, goneMs = 180_000, hearsMs = 50)
        hub.relaysOf["a"] = r; hub.relaysOf["b"] = listOf(r[3], r[4], r[5])
        val a = Dev("a", "Phone", timings = slow).start()
        val b = Dev("b", "Chrome", timings = slow).start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        fun presences() = hub.routes.count { it.first == "b" && it.second is ConnectMsg.Presence }
        Thread.sleep(300)
        val n = presences()
        // Found: no presence for it (a relay coming and going would have one out every few seconds).
        hub.relaysOf["b"] = listOf(r[3], r[4], r[5], r[6])
        Thread.sleep(400)
        assertEquals(n, presences())
        // Lost: told at once, so that a stops sending where b no longer hears.
        hub.relaysOf["b"] = listOf(r[3], r[6])
        eventually("b says where it hears now") { presences() > n }
        eventually("a knows") { a.hearsOf("b") == listOf(r[3], r[6]) }
    }

    @Test fun onMobileDataTheStateGoesOutLessOften() {
        val slow = fast.copy(stateMs = 100, meteredStateMs = 600)
        val a = Dev("a", "Phone", timings = slow, metered = true).start()
        val b = Dev("b", "Chrome", timings = slow).start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        val sent = statesFrom("a")
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        Thread.sleep(1_300)
        assertTrue("the change and about one every 600 ms: ${sent.size}", sent.size in 2..4)
        // A change still goes at once.
        val n = sent.size
        onLoop { a.player.playing = false; a.session.localChanged() }
        eventually("the pause goes out", ms = 300) { sent.size > n }
    }

    @Test fun aDevicePlayingAloneDoesNotKeepSayingWhereItIs() {
        val a = Dev("a", "Phone").start()
        val sent = statesFrom("a")
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('y')); a.player.playing = true; a.session.localChanged() }
        Thread.sleep(fast.stateMs * 8)
        assertTrue("alone, only the change itself goes out: ${sent.size}", sent.size <= 1)
        val b = Dev("b", "Chrome").start()
        eventually("b is told at once") { b.view.value.controlling?.state?.track == track('x') }
        val heard = sent.size
        Thread.sleep(fast.stateMs * 5)
        assertTrue("with b there, the place goes out again", sent.size > heard)
    }

    @Test fun aQueueAlreadySentIsLeftOutUntilItChanges() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        val sent = statesFrom("a")
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('y'), track('z')); a.player.playing = true; a.session.localChanged() }
        eventually("a state without its queue") { sent.any { it.kept } }
        val light = sent.first { it.kept }
        assertTrue(light.queue.isEmpty())
        Thread.sleep(fast.stateMs * 3)
        assertEquals("b keeps the queue it was sent", listOf(track('y'), track('z')), onLoop { b.view.value.controlling?.state?.queue })
        onLoop { a.player.queue = a.player.queue + track('w'); a.session.localChanged() }
        eventually("the new queue reaches b") { b.view.value.controlling?.state?.queue?.size == 3 }
        assertTrue("the change went out whole", sent.any { !it.kept && it.queue.size == 3 })
    }

    @Test fun aDeviceRestartedWithoutAGoodbyeGetsTheQueueAtOnce() {
        // The queue goes whole again only every minute: the new b mustn't wait for that.
        val slow = fast.copy(queueMs = 60_000)
        val a = Dev("a", "Phone", timings = slow).start()
        val b = Dev("b", "Chrome", timings = slow).start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('y'), track('z')); a.player.playing = true; a.session.localChanged() }
        eventually("b sees a's queue") { b.view.value.controlling?.state?.queue?.size == 2 }
        // b's process dies: no goodbye, and a still knows it, so it sends no state whole.
        hub.rule = { m -> if (m is ConnectMsg.Leave && m.from == "b") emptyList() else listOf(0L) }
        onLoop { b.session.stop() }
        val again = Dev("b", "Chrome", timings = slow).start()
        eventually("the new b shows a's queue", ms = 1_500) { again.view.value.controlling?.state?.queue == listOf(track('y'), track('z')) }
    }

    @Test fun aQueueCutToFitIsNamedAsItWentSoItIsntAskedForAgain() {
        val slow = fast.copy(queueMs = 60_000, goneMs = 60_000)
        val a = Dev("a", "Phone", timings = slow).start()
        val b = Dev("b", "Chrome", timings = slow).start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        // Seeing each other precedes the initial request for a whole state. Its delayed
        // reply would legitimately repeat the queue. Finish that exchange with a still empty.
        eventually("a answered b's initial full ping") {
            val ping = hub.routes.mapNotNull { it.second as? ConnectMsg.Ping }
                .firstOrNull { it.from == "b" && it.to == "a" && it.full }
            ping != null && hub.routes.any {
                val pong = it.second as? ConnectMsg.Pong
                pong != null && pong.from == "a" && pong.to == "b" && pong.c == ping.c
            }
        }
        val before = hub.routes.size
        // A hundred long-titled songs: more than fits under the relays' limit, so fit() cuts the queue.
        val long = (0 until ConnectMsg.MAX_QUEUE).map { CTrack("%011d".format(it), "Song $it " + "x".repeat(900), "Artist") }
        onLoop { a.player.track = track('x'); a.player.queue = long; a.player.playing = true; a.session.localChanged() }
        eventually("b has the queue, cut") { (b.view.value.controlling?.state?.queue?.size ?: 0) in 1 until long.size }
        eventually("several periodic states without the queue") {
            hub.routes.toList().drop(before).count { it.first == "a" && (it.second as? ConnectMsg.State)?.kept == true } >= 5
        }
        val later = hub.routes.toList().drop(before)
        val states = later.mapNotNull { it.second as? ConnectMsg.State }.filter { it.from == "a" }
        val whole = states.first { !it.kept && it.queue.isNotEmpty() }
        assertTrue("each update names the queue as received", states.filter { it.kept }.all {
            it.qid == ConnectMsg.queueId(whole.queue)
        })
        assertTrue("b never asked for it whole", later.none { it.first == "b" && (it.second as? ConnectMsg.Ping)?.full == true })
        assertTrue("a didn't send it whole again", states.count { !it.kept && it.queue.isNotEmpty() } == 1)
    }

    @Test fun aDeviceHeardAgainIsAskedForItsStateWhole() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        // a is paused: it says nothing unasked. b goes deaf long enough to drop it, then hears again.
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('y')); a.player.playing = false; a.session.localChanged() }
        eventually("b sees a") { b.view.value.controlling?.state?.track == track('x') || b.view.value.devices.any { it.id == "a" && it.state?.track == track('x') } }
        hub.deaf += "b"
        eventually("b drops a") { b.others().isEmpty() }
        hub.deaf -= "b"
        val before = hub.routes.size
        eventually("b asks a for its state whole") { hub.routes.toList().drop(before).any { it.first == "b" && (it.second as? ConnectMsg.Ping)?.let { p -> p.to == "a" && p.full } == true } }
        eventually("and has it again") { b.view.value.devices.any { it.id == "a" && it.state?.track == track('x') } }
    }

    @Test fun aGoodbyeEndsTheStatesToADroppedInbox() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        // b goes silent: a drops it, and keeps sending to its inbox a while.
        hub.rule = { m -> if (m.from == "b" && m !is ConnectMsg.Leave) emptyList() else listOf(0L) }
        eventually("a drops b", ms = 5_000) { a.others().isEmpty() }
        val box = b.inbox
        eventually("states still go to b's inbox") { hub.filedAs.toList().any { it.first == "a" && it.second is ConnectMsg.State && box in it.third } }
        // Then b says goodbye: nothing more for it.
        onLoop { b.session.stop() }
        eventually("a heard the goodbye") { hub.routes.toList().any { it.first == "b" && it.second is ConnectMsg.Leave } }
        Thread.sleep(200)
        val after = hub.filedAs.size
        Thread.sleep(fast.stateMs * 5)
        assertTrue(hub.filedAs.toList().drop(after).none { it.first == "a" && box in it.third })
    }

    @Test fun aRemoveThatFailsThereBringsTheQueueBack() {
        val slow = fast.copy(queueMs = 60_000)
        val a = Dev("a", "Phone", timings = slow).start()
        val b = Dev("b", "Chrome", timings = slow).start()
        eventually("connected") { a.others() == setOf("b") && b.others() == setOf("a") }
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('p'), track('q'), track('r')); a.player.playing = true; a.session.localChanged() }
        eventually("b sees a's queue") { b.view.value.controlling?.state?.queue?.size == 3 }
        // Taken out on b at once; a has no such song, so it refuses.
        onLoop { b.session.removeOn("a", 0, track('n')) }
        eventually("the queue a said comes back on b") { b.view.value.controlling?.state?.queue?.map { it.id.first() } == listOf('p', 'q', 'r') }
        Thread.sleep(slow.stateMs * 4)
        assertEquals("states without the queue keep it", listOf('p', 'q', 'r'), onLoop { b.view.value.controlling?.state?.queue?.map { it.id.first() } })
        assertEquals(listOf('p', 'q', 'r'), a.player.queue.map { it.id.first() })
    }

    @Test fun aDeviceTooOldToTakeAStateWithoutItsQueueGetsItEveryTime() {
        val a = Dev("a", "Phone").start()
        oldDevice("old")
        eventually("a hears the old device") { a.others() == setOf("old") }
        val sent = statesFrom("a")
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('y')); a.player.playing = true; a.session.localChanged() }
        eventually("a few states out") { sent.size >= 4 }
        assertTrue(sent.none { it.kept })
        assertTrue(sent.all { it.queue == listOf(track('y')) })
    }

    @Test fun devicesFindEachOtherAndForgetOnesThatGo() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("each sees the other") { a.others() == setOf("b") && b.others() == setOf("a") }
        assertEquals("Chrome", a.view.value.devices.single().name)
        onLoop { b.session.stop() }
        eventually("a forgets b") { a.others().isEmpty() }
    }

    @Test fun aDeviceSaysItIsHereOnceARelayConnects() {
        val slow = fast.copy(presenceMs = 60_000)
        val a = Dev("a", "Phone", timings = slow, connectMs = 50).start()
        val b = Dev("b", "Chrome", timings = slow, connectMs = 50).start()
        eventually("each sees the other", ms = 1_000) { a.others() == setOf("b") && b.others() == setOf("a") }
    }

    @Test fun aRestartedDeviceIsHeardAgain() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        // b has said a lot before it goes, more than a new b could catch up with by counting from 0.
        onLoop { ConnectSession::class.java.getDeclaredField("seq").apply { isAccessible = true }.setLong(b.session, 1_000_000_000L) }
        eventually("each sees the other") { a.others() == setOf("b") }
        Thread.sleep(300)
        onLoop { b.session.stop() }
        eventually("a forgets b") { a.others().isEmpty() }
        Thread.sleep(20)
        Dev("b", "Chrome").start()
        eventually("a sees the new b") { a.others() == setOf("b") }
    }

    @Test fun aDeviceJoiningAnotherGroupTakesTheOthersAlong() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("each sees the other") { a.others() == setOf("b") && b.others() == setOf("a") }
        onLoop { b.session.stop(next = "the-new-secret") }
        eventually("a follows b") { a.movedTo == listOf("the-new-secret") && a.others().isEmpty() }
        onLoop { a.session.stop() }
        Thread.sleep(200)
        assertEquals(emptyList<String>(), b.movedTo)
    }

    @Test fun theDevicePlayingIsTheOneShownElsewhere() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b shows a") { b.view.value.activeId == "a" && b.view.value.controlling?.state?.track == track('x') }
        assertEquals("a", a.view.value.activeId)
    }

    @Test fun aDeviceThatLostItsRelaysStillShowsTheOnePlayingWhenTheyComeBack() {
        val a = Dev("a", "Phone").start()
        val w = Dev("w", "Watch").start()
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("w controls a") { w.view.value.controlling?.id == "a" }
        // The watch's connections drop (its Wi-Fi taken for a download): it hears nothing for longer than a device lasts.
        val relays = w.link.connected as MutableStateFlow<Int>
        hub.deaf += "w"
        relays.value = 0
        Thread.sleep(fast.goneMs + 400)
        assertEquals("a isn't counted gone while w hears nothing at all", "a", onLoop { w.view.value.controlling?.id })
        // Back: a still there, and given time to speak again before it counts as gone.
        relays.value = 1
        Thread.sleep(fast.goneMs / 2)
        assertEquals("a", onLoop { w.view.value.controlling?.id })
        hub.deaf -= "w"
        eventually("a heard again") { w.view.value.controlling?.state?.track == track('x') }
        assertFalse(w.player.calls.contains("play"))
    }

    @Test fun aPhoneSendsRemoteKeysAndTextToATvFromAnywhere() {
        val got = java.util.Collections.synchronizedList(mutableListOf<String>())
        val tv = Dev("tv", "TV", remote = { action, word -> got += "$action $word"; true }).start()
        val phone = Dev("p", "Phone").start()
        pair(tv, phone)
        onLoop { phone.session.remoteTo("tv", ConnectSession.REMOTE_KEY, "DOWN") }
        onLoop { phone.session.remoteTo("tv", ConnectSession.REMOTE_TEXT, "daft punk") }
        eventually("both reached the TV") { got.toList() == listOf("remoteKey DOWN", "remoteText daft punk") }
        // Not waited on, so nothing is said if a press goes unanswered.
        assertTrue(phone.notices.isEmpty())
        // A device that isn't here isn't sent anything.
        onLoop { phone.session.remoteTo("nobody", ConnectSession.REMOTE_KEY, "OK") }
    }

    @Test fun aButtonPressedHereActsOnTheDevicePlaying() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b controls a") { b.view.value.controlling?.id == "a" }
        assertTrue(onLoop { b.session.intercept("pause") })
        assertFalse("shown paused at once", b.view.value.controlling!!.state!!.playing)
        eventually("a paused") { "pause" in a.player.calls }
        eventually("answered") { b.view.value.pending.isEmpty() }
        assertTrue(b.notices.isEmpty())
        assertTrue(onLoop { b.session.intercept("seek", pos = 42_000) })
        eventually("a seeked") { "seek 42000" in a.player.calls }
        // Nothing else playing: a's own buttons are its own.
        assertFalse(onLoop { a.session.intercept("pause") })
    }

    @Test fun previousPastTheFirstSecondsShowsTheSongFromTheStartAtOnce() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Watch").start()
        onLoop { a.player.track = track('x'); a.player.playing = true; a.player.pos = 60_000; a.session.localChanged() }
        eventually("b controls a") { b.view.value.controlling?.state?.pos == 60_000L }
        assertTrue(onLoop { b.session.intercept("previous") })
        assertTrue("shown from the start at once", b.view.value.controlling!!.positionAt(System.currentTimeMillis()) < 1_000)
        eventually("a went back") { "previous" in a.player.calls }
    }

    @Test fun aDeviceThatDoesntAnswerIsNamed() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b controls a") { b.view.value.controlling?.id == "a" }
        // a goes quiet without saying goodbye.
        hub.deaf += "a"
        Thread.sleep(50)
        onLoop { b.session.intercept("next") }
        eventually("notice") { b.notices.contains("Phone isn't answering") }
        assertTrue(b.view.value.pending.isEmpty())
    }

    @Test fun playbackMovesWithItsQueueAndPosition() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('y')); a.player.playing = true; a.player.pos = 60_000; a.session.localChanged() }
        eventually("b sees a") { b.view.value.activeId == "a" }
        onLoop { a.session.transferTo("b") }
        eventually("b plays") { b.player.playing && b.player.track == track('x') }
        assertEquals(listOf(track('y')), b.player.queue)
        assertTrue(b.player.pos in 60_000..61_000)
        eventually("a stops") { !a.player.playing }
        eventually("both show b") { a.view.value.activeId == "b" && b.view.value.activeId == "b" }
    }

    @Test fun theSourcePausesAsItHandsOverNotWhenTheAnswerComes() {
        // A watch through its phone's Bluetooth can answer after the wait is over: both mustn't play then.
        val a = Dev("a", "Watch", timings = fast.copy(transferMs = 1)).start()
        val b = Dev("b", "Phone").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("a is active") { a.view.value.activeId == "a" }
        onLoop { a.session.transferTo("b") }
        assertTrue(onLoop { !a.player.playing })
        eventually("b plays") { b.player.playing }
        Thread.sleep(200)
        assertTrue(onLoop { !a.player.playing })
    }

    @Test fun pausedMusicMovesAndStaysWhereItWasMoved() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b sees a") { b.view.value.activeId == "a" }
        onLoop { a.player.playing = false; a.session.localChanged() }
        Thread.sleep(50)
        onLoop { b.session.transferTo("b") }
        eventually("b has it") { b.player.track == track('x') && !b.player.playing }
        // a, told to pause (it already is), says so again: that doesn't take the music back.
        Thread.sleep(100)
        onLoop { a.session.localChanged() }
        Thread.sleep(200)
        eventually("both show b") { a.view.value.activeId == "b" && b.view.value.activeId == "b" }
    }

    @Test fun pausingTheDevicePlayingFromOneThatStartedLaterKeepsControllingIt() {
        val a = Dev("a", "Phone").start()
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        Thread.sleep(50)
        // The watch's Connect starts (again) while the phone plays, its own last song still loaded and paused.
        val b = Dev("b", "Watch")
        b.player.track = track('w')
        b.start()
        eventually("b controls a") { b.view.value.controlling?.id == "a" }
        assertTrue(onLoop { b.session.intercept("pause") })
        eventually("a paused") { "pause" in a.player.calls }
        Thread.sleep(300) // a's reports of being paused come in
        assertEquals("a", onLoop { b.view.value.activeId })
        // So Play goes back to the phone rather than starting the watch's own song.
        assertTrue(onLoop { b.session.intercept("play") })
        eventually("a plays again") { a.player.calls.count { it == "play" } == 1 }
        assertFalse(b.player.calls.contains("play"))
    }

    @Test fun aReportFromBeforeAPauseDoesNotUndoItOnScreen() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b controls a") { b.view.value.controlling?.state?.playing == true }
        onLoop {
            b.session.intercept("pause")
            // a's report, sent before the pause reached it.
            b.session.handle(ConnectMsg.State("a", Long.MAX_VALUE - 1, System.currentTimeMillis(), track = track('x'), playing = true))
        }
        assertEquals(false, onLoop { b.view.value.controlling?.state?.playing })
    }

    @Test fun shuffleAndRepeatActOnTheDevicePlaying() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b controls a") { b.view.value.activeId == "a" }
        onLoop { b.session.intercept("repeat", mode = "all"); b.session.intercept("shuffle", value = 1f) }
        eventually("a set") { a.player.calls.containsAll(listOf("repeat all", "shuffle true")) }
        onLoop { b.session.intercept("shuffle", value = 1f, mode = "smart"); b.session.intercept("autoplay", value = 0f) }
        eventually("a set again") { a.player.calls.containsAll(listOf("shuffle true smart", "autoplay false")) }
    }

    @Test fun aDeviceThatMissedAMergeIsToldWhereTheOthersWent() {
        val merged = ConnectGroup.generate()
        // a moved from [group] to [merged] while c was off; c comes back still in [group].
        val a = Dev("a", "Phone", g = merged, former = listOf(group)).start()
        val c = Dev("c", "Laptop").start()
        // Nothing goes to the old group before another device of the new one is heard (it may know the old
        // one was left because its secret got out).
        Thread.sleep(500)
        assertEquals(emptyList<String>(), c.movedTo)
        // Someone in the new group isn't told anything.
        val b = Dev("b", "Chrome", g = merged).start()
        eventually("c is told", 6_000) { c.movedTo == listOf(merged.encoded) }
        eventually("a and b meet") { a.others() == setOf("b") }
        assertEquals(emptyList<String>(), b.movedTo)
    }

    @Test fun aPairedDeviceBringsItsOldGroupAlongOnceItHearsTheNewOne() {
        val merged = ConnectGroup.generate()
        val c = Dev("c", "Laptop").start()
        // a just paired into [merged], from [group], where c is.
        val a = Dev("a", "Phone", g = merged, former = listOf(group), bring = true).start()
        Thread.sleep(300)
        assertEquals(emptyList<String>(), c.movedTo)
        Dev("b", "Chrome", g = merged).start()
        eventually("c follows", 6_000) { c.toldOnly(merged) }
        // Still speaking there every 200 ms, it's told once more at most, not each time.
        Thread.sleep(1_000)
        assertTrue(onLoop { c.toldOnly(merged) && c.movedTo.size <= 2 })
        assertTrue(a.left.isEmpty())
    }

    @Test fun aGroupLeftBecauseItsSecretGotOutIsNeverToldWhereTheOthersWent() {
        val merged = ConnectGroup.generate()
        // b changed the secret (or followed through the account): it knows [group] was left.
        val b = Dev("b", "Chrome", g = merged, left = mutableSetOf(group.tag)).start()
        // c is still in [group]; a desktop is added again by a link, from [group], and means to bring it along.
        val c = Dev("c", "Laptop").start()
        val a = Dev("a", "Desktop", g = merged, former = listOf(group), bring = true).start()
        eventually("a hears that the old group was left") { group.tag in a.left }
        eventually("a and b meet") { a.others() == setOf("b") }
        // c keeps speaking in [group] all along: neither the bring nor a forward tells it anything.
        Thread.sleep(1_000)
        assertEquals(emptyList<String>(), c.movedTo)
        // A group's own tag named as left by another device isn't taken.
        onLoop { a.session.handle(ConnectMsg.Presence("x", Long.MAX_VALUE - 1, System.currentTimeMillis(), name = "X", form = "web", left = listOf(merged.tag, "not a tag"))) }
        assertFalse(merged.tag in a.left)
        assertFalse("not a tag" in a.left)
    }

    @Test fun anOlderDeviceHeardFirstDoesntLetTheOldGroupBeToldBeforeOneThatKnows() {
        val merged = ConnectGroup.generate()
        // c is still in [group], left because its secret got out; a joined [merged] by a link and means to bring it.
        val c = Dev("c", "Laptop").start()
        val a = Dev("a", "Phone", g = merged, former = listOf(group), bring = true).start()
        // An older device of [merged] answers first: it says nothing of left groups.
        onLoop { a.session.handle(ConnectMsg.Presence("o", 1, System.currentTimeMillis(), name = "Old", form = "web")) }
        Thread.sleep(2_500)
        assertEquals(emptyList<String>(), c.movedTo)
        // The device that knows answers late (a slow relay, a phone put away after letting a in).
        onLoop { a.session.handle(ConnectMsg.Presence("k", 1, System.currentTimeMillis(), name = "Knows", form = "phone", doors = ConnectSession.DOORS, left = listOf(group.tag))) }
        Thread.sleep(2_500)
        assertEquals(emptyList<String>(), c.movedTo)
    }

    @Test fun whereOnlyOlderDevicesAnswerTheOldGroupIsBroughtAfterAWhile() {
        val merged = ConnectGroup.generate()
        val c = Dev("c", "Laptop").start()
        Dev("a", "Phone", g = merged, former = listOf(group), bring = true).start().also { a ->
            onLoop { a.session.handle(ConnectMsg.Presence("o", 1, System.currentTimeMillis(), name = "Old", form = "web")) }
        }
        Thread.sleep(3_000)
        assertEquals(emptyList<String>(), c.movedTo)
        eventually("c follows", 30_000) { c.toldOnly(merged) }
    }

    @Test fun shuffleAndRepeatPressedHereArentUndoneByAReportFromBefore() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b controls a") { b.view.value.activeId == "a" }
        onLoop {
            b.session.intercept("shuffle", value = 1f)
            b.session.intercept("repeat", mode = "all")
            b.session.intercept("autoplay", value = 0f)
            // a's report, sent before the presses reached it.
            b.session.handle(ConnectMsg.State("a", Long.MAX_VALUE - 1, System.currentTimeMillis(), track = track('x'), playing = true, autoplay = true))
        }
        assertEquals(true, onLoop { b.view.value.controlling?.state?.shuffle })
        assertEquals("all", onLoop { b.view.value.controlling?.state?.repeat })
        assertEquals(false, onLoop { b.view.value.controlling?.state?.autoplay })
    }

    @Test fun musicStartedHereWhileAnotherPlaysGoesThere() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b controls a") { b.view.value.controlling?.id == "a" }
        onLoop { b.session.playOn("a", listOf(track('p'), track('q'), track('r')), 1) }
        // Shown on b at once, and played on a.
        assertEquals('q', onLoop { b.view.value.controlling?.state?.track?.id?.first() })
        eventually("a plays q") { a.player.track?.id?.first() == 'q' && a.player.queue.map { it.id.first() } == listOf('r') }
        assertEquals(null, b.player.track)
        onLoop { b.session.playNextOn("a", listOf(track('n'))) }
        eventually("n next on a") { a.player.queue.firstOrNull()?.id?.first() == 'n' }
    }

    @Test fun aLongListStartedForAnotherDeviceGoesAsAHandOverDoes() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b controls a") { b.view.value.controlling?.id == "a" }
        val list = (0 until 500).map { CTrack("s" + it.toString().padStart(10, '0'), "Song $it", "Artist") }
        onLoop { b.session.playOn("a", list, 250) }
        eventually("a plays 250") { a.player.track?.id == list[250].id }
        // From the song started, at most MAX_QUEUE in all.
        assertEquals(list.subList(251, 250 + ConnectMsg.MAX_QUEUE).map { it.id }, onLoop { a.player.queue.map { it.id } })
        assertEquals(ConnectMsg.MAX_QUEUE - 1, onLoop { b.view.value.controlling?.state?.queue?.size })
    }

    @Test fun upNextIsChangedFromAnotherDevice() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('p'), track('q'), track('r')); a.player.playing = true; a.session.localChanged() }
        eventually("b sees a's queue") { b.view.value.controlling?.state?.queue?.size == 3 }
        onLoop { b.session.removeOn("a", 0, track('p')) }
        eventually("p gone") { a.player.queue.map { it.id.first() } == listOf('q', 'r') }
        // Taken out on b at once too: r is entry 1 there.
        onLoop { b.session.moveOn("a", 1, 0, track('r')) }
        // Shown on b at once, and moved on a.
        assertEquals(listOf('r', 'q'), onLoop { b.view.value.controlling?.state?.queue?.map { it.id.first() } })
        eventually("r first on a") { a.player.queue.map { it.id.first() } == listOf('r', 'q') }
        onLoop { b.session.jumpOn("a", 0, track('r')) }
        eventually("r plays") { a.player.track?.id?.first() == 'r' }
    }

    @Test fun upNextIsReorderedFromAnotherDevice() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.queue = listOf(track('p'), track('q'), track('r')); a.player.playing = true; a.session.localChanged() }
        eventually("b sees a's queue") { b.view.value.controlling?.state?.queue?.size == 3 }
        onLoop { b.session.moveOn("a", 0, 2, track('p')) }
        eventually("p moved to the end") { a.player.queue.map { it.id.first() } == listOf('q', 'r', 'p') }
    }

    @Test fun aControllerMovesPlaybackBetweenTwoOthersOrToItself() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        val c = Dev("c", "Laptop").start()
        eventually("all connected") { c.others() == setOf("a", "b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("c sees a") { c.view.value.activeId == "a" }
        onLoop { c.session.transferTo("b") }
        eventually("b plays, a stops") { b.player.playing && !a.player.playing }
        eventually("c sees b") { c.view.value.activeId == "b" }
        onLoop { c.session.transferTo("c") }
        eventually("c plays, b stops") { c.player.playing && !b.player.playing }
    }

    @Test fun aDeviceThatCantPlayItLeavesPlaybackWhereItWas() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome", FakePlayer(playable = false)).start()
        eventually("connected") { a.others() == setOf("b") }
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        onLoop { a.session.transferTo("b") }
        eventually("told") { a.notices.contains("Can't play this on Chrome") }
        assertTrue(a.player.playing)
    }

    @Test fun startingSomethingHereQuietsTheOtherDevice() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        onLoop { a.player.track = track('x'); a.player.playing = true; a.session.localChanged() }
        eventually("b sees a playing") { b.view.value.controlling?.state?.playing == true }
        onLoop { b.player.track = track('z'); b.player.playing = true; b.session.localChanged() }
        eventually("a paused") { !a.player.playing }
        eventually("both show b") { a.view.value.activeId == "b" && b.view.value.activeId == "b" }
    }

    @Test fun oldAndOwnMessagesAreIgnored() {
        val a = Dev("a", "Phone").start()
        onLoop {
            a.session.handle(ConnectMsg.Presence("b", 5, 0, "New", "web"))
            a.session.handle(ConnectMsg.Presence("b", 4, 0, "Old", "web"))
            a.session.handle(ConnectMsg.Presence("a", 99, 0, "Me", "web"))
        }
        assertEquals(listOf("New"), a.view.value.devices.map { it.name })
    }

    // ---- Handovers over relays that delay, reorder, duplicate and drop -------------------------

    private val x get() = track('x')
    private val y get() = track('y')

    private fun Dev.plays(t: CTrack, pos: Long = 0, queue: List<CTrack> = emptyList()) = onLoop {
        player.track = t; player.queue = queue; player.pos = pos; player.playing = true; session.localChanged()
    }

    private fun pair(a: Dev, b: Dev) = eventually("connected") { a.others() == setOf(b.id) && b.others() == setOf(a.id) }

    @Test fun anAnswerOvertakenByALaterReportStillLands() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        a.plays(x, 60_000)
        eventually("b sees a") { b.view.value.activeId == "a" }
        // b's answer to the handover takes a slow relay; what b says after it gets there first.
        hub.rule = { m -> if (m is ConnectMsg.Ack) listOf(150L) else listOf(0L) }
        onLoop { a.session.transferTo("b") }
        eventually("b plays") { b.player.playing }
        eventually("a stops") { !a.player.playing }
        Thread.sleep(fast.transferMs + 200)
        assertEquals(emptyList<String>(), a.notices)
    }

    @Test fun aRepeatedOrLateHandoverIsNotAppliedAgain() {
        val b = Dev("b", "Chrome").start()
        val now = System.currentTimeMillis()
        onLoop {
            val t = ConnectMsg.Transfer("a", 10, now, to = "b", id = "t1", queue = listOf(x), pos = 1_000)
            b.session.handle(t)
            b.session.handle(t) // a second relay's copy
            b.session.handle(ConnectMsg.Command("a", 12, now, to = "b", id = "c1", action = "pause"))
            // An older handover, held up on its way, arriving after the pause that followed it.
            b.session.handle(ConnectMsg.Transfer("a", 11, now, to = "b", id = "t0", queue = listOf(y), pos = 5_000))
        }
        assertEquals(1, b.player.calls.count { it.startsWith("load") })
        assertEquals(x, b.player.track)
        assertFalse(b.player.playing)
    }

    @Test fun aHandoverStartsWhereItWasWhateverTheClocksSay() {
        val a = Dev("a", "Phone").start()
        // The browser's clock runs 20 s ahead of the phone's.
        val b = Dev("b", "Chrome", skew = 20_000).start()
        pair(a, b)
        a.plays(x, 60_000)
        eventually("b sees a") { b.view.value.activeId == "a" }
        onLoop { a.session.transferTo("b") }
        eventually("b plays") { b.player.playing && b.player.track == x }
        assertTrue("started at ${b.player.pos}", b.player.pos in 60_000..61_000)
    }

    @Test fun theOtherDevicesClockIsLearnedOverTheRelays() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome", skew = 20_000).start()
        // Every message takes 100 ms to arrive.
        hub.rule = { listOf(100L) }
        pair(a, b)
        eventually("b knows a's clock") { b.session.clockOffset("a") != null }
        val offset = onLoop { b.session.clockOffset("a")!! }
        assertTrue("offset $offset", offset in -20_100L..-19_900L)
        a.plays(x, 60_000)
        eventually("b sees a") { b.view.value.activeId == "a" }
        onLoop { a.session.transferTo("b") }
        eventually("b plays") { b.player.playing && b.player.track == x }
        // Started on from where a was when it said so, the relay's 100 ms included.
        assertTrue("started at ${b.player.pos}", b.player.pos in 60_030..60_300)
    }

    @Test fun pausedMusicHandedOverKeepsItsPlace() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome", skew = 5_000).start()
        pair(a, b)
        a.plays(x, 30_000)
        eventually("b sees a") { b.view.value.activeId == "a" }
        onLoop { a.player.playing = false; a.session.localChanged() }
        Thread.sleep(50)
        onLoop { a.session.transferTo("b") }
        eventually("b has it") { b.player.track == x }
        assertEquals(30_000L, b.player.pos)
        assertFalse(b.player.playing)
    }

    @Test fun whoTookTheMusicLastIsJudgedOnEachDevicesOwnClock() {
        // The phone's clock runs a minute ahead.
        val a = Dev("a", "Phone", skew = 60_000).start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        a.plays(x)
        eventually("b sees a") { b.view.value.activeId == "a" }
        onLoop { a.player.playing = false; a.session.localChanged() }
        Thread.sleep(50)
        onLoop { b.session.transferTo("b") }
        eventually("b has it") { b.player.track == x }
        eventually("both show b") { a.view.value.activeId == "b" && b.view.value.activeId == "b" }
    }

    @Test fun aDeviceStalledToLoadIsStillTheOnePlaying() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        a.plays(x)
        eventually("b sees a") { b.view.value.activeId == "a" }
        Thread.sleep(30)
        // b has a song of its own loaded, paused; then a stalls to load.
        onLoop { b.player.track = y; b.session.localChanged() }
        onLoop { a.player.stalled = true; a.session.localChanged() }
        Thread.sleep(200)
        assertEquals("a", onLoop { a.view.value.activeId })
        assertEquals("a", onLoop { b.view.value.activeId })
        assertEquals(true, onLoop { b.view.value.controlling?.state?.meant })
        assertEquals(false, onLoop { b.view.value.controlling?.state?.playing })
    }

    @Test fun aPausedDeviceStartingConnectAgainDoesntTakeTheMusicBack() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        onLoop { a.player.track = x; a.session.localChanged() }
        Thread.sleep(30)
        b.plays(y)
        eventually("a shows b") { a.view.value.activeId == "b" }
        onLoop { b.player.playing = false; b.session.localChanged() }
        Thread.sleep(50)
        a.restart()
        Thread.sleep(300)
        pair(a, b)
        // Seeing b again comes before hearing what b plays: wait for that, then it has to stay with b.
        eventually("a hears b's state again") { a.view.value.activeId == "b" }
        Thread.sleep(300)
        assertEquals("b", onLoop { b.view.value.activeId })
        assertEquals("b", onLoop { a.view.value.activeId })
        assertFalse(onLoop { a.player.playing })
    }

    @Test fun aRestartsHelloOvertakingItsGoodbyeStillHearsAPausedDevice() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        b.plays(y)
        eventually("a shows b") { a.view.value.activeId == "b" }
        onLoop { b.player.playing = false; b.session.localChanged() }
        Thread.sleep(50)
        // a's goodbye takes a slow relay: its new hello gets to b first, so b still knows a.
        hub.rule = { m -> if (m is ConnectMsg.Leave) listOf(200L) else listOf(0L) }
        a.restart()
        // b is paused, so it says its state again only when told someone new is listening.
        eventually("a hears b's state again") { a.view.value.activeId == "b" }
    }

    @Test fun bothDontKeepPlayingWhenTheAnswerAndThePauseAreLost() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        a.plays(x)
        eventually("b sees a") { b.view.value.activeId == "a" }
        // Nothing b sends to a in particular gets through: only what b says it plays.
        hub.rule = { m -> if (m.from == "b" && (m is ConnectMsg.Ack || m is ConnectMsg.Command)) emptyList() else listOf(0L) }
        onLoop { a.session.transferTo("b") }
        eventually("b plays") { b.player.playing }
        eventually("a stops") { !a.player.playing }
        eventually("both show b") { a.view.value.activeId == "b" && b.view.value.activeId == "b" }
        // b did take it: a doesn't say it couldn't.
        Thread.sleep(fast.transferMs + 100)
        assertFalse(a.notices.any { it.startsWith("Can't play") })
    }

    @Test fun aDuplicatingReorderingRelayLeavesOneDevicePlaying() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        a.plays(x, 60_000)
        eventually("b sees a") { b.view.value.activeId == "a" }
        // Every message twice, the second copy late; answers, commands and handovers slower than reports.
        hub.rule = { m -> if (m is ConnectMsg.Ack || m is ConnectMsg.Command || m is ConnectMsg.Transfer) listOf(60L, 250L) else listOf(0L, 200L) }
        onLoop { a.session.transferTo("b") }
        eventually("b plays, a stops") { b.player.playing && !a.player.playing }
        Thread.sleep(600)
        assertTrue(b.player.playing)
        assertFalse(a.player.playing)
        assertEquals(1, b.player.calls.count { it.startsWith("load") })
        assertFalse("play" in a.player.calls)
        assertEquals("b", onLoop { a.view.value.activeId })
        assertEquals("b", onLoop { b.view.value.activeId })
    }

    @Test fun aReportFromBeforeASeekDoesNotUndoIt() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        a.plays(x, 10_000)
        eventually("b controls a") { b.view.value.controlling?.id == "a" }
        onLoop {
            b.session.intercept("seek", pos = 42_000)
            // a's report, sent before the seek reached it.
            b.session.handle(ConnectMsg.State("a", Long.MAX_VALUE - 1, a.clock(), track = x, playing = true, pos = 10_000))
        }
        val shown = onLoop { b.view.value.controlling!!.positionAt(System.currentTimeMillis()) }
        assertTrue("shown at $shown", shown in 42_000..43_000)
        eventually("a seeked") { "seek 42000" in a.player.calls }
    }

    @Test fun theNextSongShowsFromItsStartAtOnce() {
        val a = Dev("a", "Phone").start()
        val b = Dev("b", "Chrome").start()
        pair(a, b)
        a.plays(x, 100_000, queue = listOf(y))
        eventually("b controls a") { b.view.value.controlling?.state?.track == x }
        onLoop { b.session.intercept("next") }
        fun shown() = onLoop { b.view.value.controlling!!.let { it.state!!.track to it.positionAt(System.currentTimeMillis()) } }
        assertEquals(y, shown().first)
        assertTrue("at ${shown().second}", shown().second < 1_000)
        // a's report from before the skip landed: neither the old song nor its place come back.
        onLoop { b.session.handle(ConnectMsg.State("a", Long.MAX_VALUE - 1, a.clock(), track = x, playing = true, pos = 100_000, queue = listOf(y))) }
        assertEquals(y, shown().first)
        assertTrue("at ${shown().second}", shown().second < 1_000)
        eventually("a skipped") { a.player.track == y }
    }

    @Test fun settingsGoToTheOneDeviceTheyAreForAndAreAnswered() {
        val offered = java.util.Collections.synchronizedList(mutableListOf<Pair<String, String>>())
        val elsewhere = java.util.Collections.synchronizedList(mutableListOf<String>())
        val phone = Dev("p", "Pixel").start()
        val desk = Dev("d", "Desk", offers = { m, name -> offered += m.id to name }).start()
        val web = Dev("w", "Chrome", offers = { m, _ -> elsewhere += m.id }).start()
        eventually("all here") { phone.others() == setOf("d", "w") && desk.others() == setOf("p", "w") }
        val answers = java.util.Collections.synchronizedList(mutableListOf<ConnectMsg.Ack>())
        val doc = SharedSettings.document(com.opentune.data.settings.SettingsState())
        onLoop { phone.session.sendSettings("d", doc) { answers += it } }
        eventually("offered on the desk") { offered.size == 1 }
        assertEquals("Pixel", offered.single().second)
        val id = offered.single().first
        onLoop { desk.session.answer("p", id, ok = false, reason = ConnectSession.DECLINED) }
        eventually("answered") { answers.size == 1 }
        assertEquals(ConnectSession.DECLINED, answers.single().reason)
        assertFalse(answers.single().ok)
        assertTrue("only the device it's for is asked", elsewhere.isEmpty())
        assertTrue(phone.view.value.pending.isEmpty())

        // A copy, or one older than one already offered, isn't offered again.
        val again = ConnectMsg.Settings("p", 9_000_000_000_000, 0, to = "d", id = "again", settings = doc)
        onLoop { desk.session.handle(again); desk.session.handle(again) }
        onLoop { desk.session.handle(again.copy(seq = again.seq - 1, id = "older")) }
        assertEquals(listOf(id, "again"), offered.map { it.first })
        // Its own name, trimmed, or the one its presence gave when it has none.
        onLoop { desk.session.handle(again.copy(seq = again.seq + 1, id = "named", name = "  Phone 2  ")) }
        assertEquals("Phone 2", offered.last().second)
    }

    @Test fun aDeviceThatTakesNoSettingsSaysSo() {
        val offered = java.util.Collections.synchronizedList(mutableListOf<String>())
        val desk = Dev("d", "Desk", offers = { m, _ -> offered += m.id }).start()
        val phone = Dev("p", "Pixel").start()
        pair(desk, phone)
        val answers = java.util.Collections.synchronizedList(mutableListOf<ConnectMsg.Ack>())
        // A phone takes none.
        onLoop { desk.session.sendSettings("p", kotlinx.serialization.json.JsonObject(emptyMap())) { answers += it } }
        eventually("answered") { answers.size == 1 }
        assertEquals(ConnectSession.UNSUPPORTED, answers.single().reason)
        // Nor does anything that isn't a settings document: answered so, never offered.
        val heard = java.util.Collections.synchronizedList(mutableListOf<ConnectMsg.Ack>())
        hub.rule = { m -> if (m is ConnectMsg.Ack) heard += m; listOf(0L) }
        onLoop { desk.session.handle(ConnectMsg.Settings("p", 9_000_000_000_000, 0, to = "d", id = "bad", settings = kotlinx.serialization.json.JsonPrimitive("x"))) }
        eventually("answered") { heard.any { it.id == "bad" && it.to == "p" && !it.ok && it.reason == ConnectSession.UNSUPPORTED } }
        assertTrue(offered.isEmpty())
    }

    @Test fun settingsNobodyAnswersEndQuietly() {
        val desk = Dev("d", "Desk", offers = { _, _ -> }).start()
        val phone = Dev("p", "Pixel", timings = fast.copy(settingsMs = 300)).start()
        pair(desk, phone)
        val answers = java.util.Collections.synchronizedList(mutableListOf<ConnectMsg.Ack>())
        onLoop { phone.session.sendSettings("d", kotlinx.serialization.json.JsonObject(emptyMap())) { answers += it } }
        eventually("given up") { answers.size == 1 }
        assertEquals(ConnectSession.TIMEOUT, answers.single().reason)
        assertTrue("no \"isn't answering\": that's the sender's to say", phone.notices.isEmpty())
    }
}
