package com.opentune.data.connect

import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.Refusal
import com.opentune.data.together.RelayLink
import com.opentune.data.together.RoomTransport
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps this device's podcasts on each relay, in parts, and merges the other devices' in. Each
 * relay has a sender of its own, so one that's slow or silent holds up no other, and is sent only
 * the parts it doesn't hold already, going by what it replays when it connects. Local files are
 * the offline queue.
 */
internal class PodcastSync(
    private val mail: PodcastMail,
    private val myId: String,
    private val transport: RoomTransport,
    private val changes: StateFlow<Long> = Podcasts.changes,
    private val snapshot: () -> PodcastBackup = Podcasts::snapshot,
    private val merge: (PodcastBackup) -> Unit = Podcasts::mergeShared,
    private val interval: Long = 5_000L,
    private val pace: Long = 250L,
    /** How often a position saved as an episode plays is shared, and how often on a metered network. */
    private val playingInterval: Long = 60_000L,
    private val meteredInterval: Long = 5 * 60_000L,
    private val metered: () -> Boolean = { false },
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** Positions saved as an episode plays (see [Podcasts.playingChanges]). */
    private val playing: StateFlow<Long> = Podcasts.playingChanges,
    private val cleanup: PodcastCleanup? = null,
    private val receiptTimeoutMs: Long = 10_000L,
    /** How long a relay may send nothing while it replays what it holds, before it's sent to regardless. */
    private val replayWaitMs: Long = 10_000L,
    /** Whether a relay may hold parts of this device's, from before too. */
    private val heldAt: (String) -> Boolean = { cleanup?.holds(it) == true },
    /**
     * Returns once the library has been read. What arrives before then waits, and nothing is sent:
     * a library not read yet looks empty, and would empty this device's parts on every relay.
     */
    private val ready: suspend () -> Unit = {},
) {
    private val jobs = mutableListOf<Job>()

    /** One of this device's parts as a relay holds it: accepted, or replayed by it. */
    private data class Copy(val data: PodcastBackup, val created: Long)

    /** A connection to a relay: [caught] once it has replayed all it holds. A new one starts afresh. */
    private data class Link(val epoch: Long, val caught: Boolean, val parts: Map<Int, Copy> = emptyMap())
    private val links = MutableStateFlow<Map<String, Link>>(emptyMap())
    private val epochs = AtomicLong(0L)

    /**
     * Indices of this device's parts that may hold something on the relays: sent with data since
     * this sync started, or replayed with data (from before a restart). One past the parts there
     * are now (the list shrank) is sent as an empty part, as it may hold a removed show's private
     * feed address.
     */
    private val published = MutableStateFlow(cleanup?.knownIndices().orEmpty())

    /** Other devices' parts, merged off the pool's event buffer (a full one drops events for every listener). */
    private val incoming = Channel<Incoming>(Channel.UNLIMITED)
    /** [own]: this device's, from before. */
    private data class Incoming(val data: PodcastBackup, val own: Boolean)
    private val received = AtomicLong(0L)
    /** How many stored events each relay has sent on this connection. */
    private val replays = ConcurrentHashMap<String, Long>()
    private val merged = MutableStateFlow(0L)
    /** Goes up when a merge changed what this device should have on the relays, with no change made here to say so. */
    private val remade = MutableStateFlow(0L)
    /**
     * The library had nothing to share as this sync started, not even an unfollow: a new device,
     * or one whose library was lost. What the relays have yet to send back may be all that's left of it.
     */
    @Volatile private var lost = false
    /** Relays that have sent back all they held since, or had nothing of this device's. */
    private val recovered = ConcurrentHashMap.newKeySet<String>()

    private fun receive(part: PodcastPart) {
        // Empty replacement parts clear relay storage, never the listener's library.
        if (part.data == PodcastBackup()) return
        received.incrementAndGet()
        incoming.trySend(Incoming(part.data.checkedShared(), part.device == myId))
    }

    private suspend fun mergeAll() {
        for ((data, own) in incoming) {
            val before = snapshot()
            merge(data)
            val after = snapshot()
            // Back from the relays after the library here was lost, or a show another device
            // unfollowed, whose address may be private (its episodes hold it too, followed here or
            // not): the parts on the relays follow.
            if (after != before && (own || (lost && before.nothingShared()) || after.lacksSharedOf(before))) remade.update { it + 1 }
            merged.update { it + 1 }
        }
    }

    private fun PodcastBackup.nothingShared() = shows.isEmpty() && removedAt.isEmpty() && sharedProgress().isEmpty()

    /** Whether a show [before] had, or an episode it shared, is one of an unfollow now. Rows past the cap on history don't count. */
    private fun PodcastBackup.lacksSharedOf(before: PodcastBackup): Boolean {
        val shows = shows.mapTo(HashSet()) { it.browseId }
        if (before.shows.any { it.browseId !in shows }) return true
        if (removedAt == before.removedAt) return false
        val left = copy(progress = before.progress).sharedProgress()
        return left.size < before.sharedProgress().size
    }

    fun start(scope: CoroutineScope) {
        val known = transport.links
        // Listen before the pool starts so an immediate replay cannot be missed.
        if (known == null) jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.events.collect { event ->
                // This device's own parts as they were sent: even one that wouldn't check out
                // now (dated ahead) may hold a private feed address.
                val part = mail.open(event, checked = false) ?: return@collect
                currentCoroutineContext().ensureActive()
                if (part.device != myId) {
                    receive(part)
                } else {
                    // From one of the relays, it can't be said which: none is taken to hold more than this.
                    replayed(null, part, event)
                }
            }
        }
        if (known != null) jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            // Every relay sends its own copy of each part, opened and merged once. Read here rather
            // than from [RoomTransport.events], where one lost in a busy replay is lost from them all.
            val opened = object : LinkedHashMap<String, PodcastPart?>() {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PodcastPart?>?) = size > 512
            }
            known.collect { link ->
                when (link) {
                    is RelayLink.Opened -> {
                        replays.remove(link.url)
                        links.update { it + (link.url to Link(epochs.incrementAndGet(), caught = false)) }
                    }
                    is RelayLink.Stored -> {
                        replays.merge(link.url, 1L, Long::plus)
                        val id = link.event.id
                        val own = if (id in opened) opened[id] else mail.open(link.event, checked = false).let { part ->
                            currentCoroutineContext().ensureActive()
                            // This device's own too: merged by date they change nothing, unless the library
                            // here was lost.
                            part?.let(::receive)
                            part?.takeIf { it.device == myId }.also { opened[id] = it }
                        }
                        currentCoroutineContext().ensureActive()
                        if (own != null) replayed(link.url, own, link.event)
                    }
                    is RelayLink.CaughtUp -> links.update { all -> all[link.url]?.let { all + (link.url to it.copy(caught = true)) } ?: all }
                    is RelayLink.Closed -> links.update { it - link.url }
                }
            }
        }
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var before = 0
            transport.connected.collect { count ->
                val open = (transport.hearing() + transport.reachable()).toSet()
                val local = open.isEmpty() && transport.receipts == null
                val now = if (!local) open else if (count > 0) setOf(LOCAL) else emptySet()
                links.update { old ->
                    // A transport that reports each relay is believed; this only makes up for a report lost.
                    val kept = if (known == null) old.filterKeys { it in now } else old
                    kept + now.filter { it !in kept || (local && count > before) }
                        .associateWith { Link(epochs.incrementAndGet(), caught = known == null) }
                }
                before = count
            }
        }
        jobs += scope.launch {
            ready()
            // Parts noted while the library was read (see [ready]) count too.
            published.update { it + cleanup?.knownIndices().orEmpty() }
            lost = snapshot().nothingShared()
            launch { mergeAll() }
            serveAll()
        }
    }

    // Stop and the socket write plus its cleanup record must not pass each other.
    @Synchronized fun stop() = jobs.forEach { it.cancel() }

    /** [url] (null: a relay unknown) sent [event], this device's own [part]. */
    private suspend fun replayed(url: String?, part: PodcastPart, event: NostrEvent) {
        // Not past a moment from now: relays refuse events dated ahead, and one kept
        // while the clock ran fast mustn't date every later part ahead too.
        val created = minOf(event.createdAt, nowSeconds() + AHEAD_S)
        lastCreated.accumulateAndGet(created) { a, b -> maxOf(a, b) }
        if (part.data != PodcastBackup()) {
            // Not known of here: from before this app was set up again, or laid out otherwise.
            val context = currentCoroutineContext()
            synchronized(this) {
                context.ensureActive()
                if (url != null) cleanup?.remember(url, part.index, created)
                published.update { it + part.index }
            }
        }
        links.update { all ->
            all.mapValues { (at, link) ->
                val have = link.parts[part.index]
                when {
                    url != null && at != url -> link
                    // The copy just accepted there is newer than one it sends back late.
                    url != null && have != null && created < have.created -> link
                    else -> link.copy(parts = link.parts + (part.index to Copy(part.data, created)))
                }
            }
        }
    }

    // ---- What is shared ----------------------------------------------------

    private class Packet(val index: Int, val data: PodcastBackup, val created: Long, sign: () -> NostrEvent) {
        /** Made once, whichever relays it goes to. */
        val event by lazy(sign)
    }

    private class Base(val data: PodcastBackup, val parts: List<PodcastPart>, val at: Long)

    private val building = Mutex()
    private var base: Base? = null
    private var recent: PodcastPart? = null
    private var builtFor: Triple<Long, Long, Long>? = null
    private val packets = HashMap<Int, Packet>()

    /**
     * The parts as they should be on every relay. A few positions that moved since the parts were
     * made go in a small part of their own ([RECENT]): otherwise each minute of listening would
     * send a whole part, some twenty episodes. Merged by date, the newer row wins there.
     * Everything is made again if the last was before [notBefore].
     */
    private suspend fun partsFor(revision: Long, tick: Long, made: Long, notBefore: Long): List<Packet> = building.withLock {
        val stale = base?.let { it.at < notBefore } != false
        if (stale || builtFor != Triple(revision, tick, made)) {
            val data = snapshot()
            val moved = base?.takeUnless { stale }?.let { movedSince(it.data, data) }
            if (moved == null) {
                base = Base(data, PodcastMail.parts(myId, data), elapsedMs())
                recent = null
            } else recent = moved.data.takeIf { it != PodcastBackup() }?.let { moved }
            builtFor = Triple(revision, tick, made)
        }
        val parts = listOfNotNull(recent) + base!!.parts
        val there = parts.mapTo(HashSet()) { it.index }
        val all = parts + published.value.filter { it !in there }.sorted().map { PodcastPart(myId, it, PodcastBackup()) }
        // Later than everything of this device's seen or sent: relays keep the newest of a part.
        val date by lazy { nextDate(cleanup?.lastDate ?: 0L).also { d -> lastCreated.accumulateAndGet(d) { a, b -> maxOf(a, b) } } }
        val now = nowSeconds()
        all.map { part ->
            val other = links.value.values.mapNotNull { it.parts[part.index] }.filter { it.data != part.data }.maxOfOrNull { it.created } ?: 0L
            packets[part.index]?.takeIf { it.data == part.data && it.created > other && now - it.created < REUSE_S }
                ?: date.let { d -> Packet(part.index, part.data, d) { mail.event(part, d) } }.also { packets[part.index] = it }
        }
    }

    /** The positions that differ between [then] and [now] as one small part (empty if none do); null if more than that changed. */
    private fun movedSince(then: PodcastBackup, now: PodcastBackup): PodcastPart? {
        if (then.shows != now.shows || then.followedAt != now.followedAt || then.removedAt != now.removedAt) return null
        val before = then.sharedProgress().associateBy { it.episode.videoId }
        val rows = now.sharedProgress()
        if (before.keys.any { id -> rows.none { it.episode.videoId == id } }) return null
        val moved = rows.filter { before[it.episode.videoId] != it }
        if (moved.isEmpty()) return PodcastPart(myId, RECENT, PodcastBackup())
        if (moved.size > RECENT_ROWS) return null
        return PodcastMail.parts(myId, PodcastBackup(progress = moved)).singleOrNull()?.copy(index = RECENT)
    }

    // ---- Each relay --------------------------------------------------------

    /** A part a relay didn't take, waiting to be tried again. [unanswered]: it never said, so a new connection tries at once. */
    private data class Retry(val data: PodcastBackup, val after: Long, val waitMs: Long, val unanswered: Boolean)
    private val retries = ConcurrentHashMap<String, MutableMap<Int, Retry>>()

    private suspend fun serveAll(): Unit = coroutineScope {
        val serving = HashMap<String, Pair<Long, Job>>()
        links.collect { now ->
            for (url in serving.keys - now.keys) serving.remove(url)?.second?.cancelAndJoin()
            for ((url, link) in now) {
                if (serving[url]?.first == link.epoch) continue
                serving[url]?.second?.cancelAndJoin()
                serving[url] = link.epoch to launch { serve(url) }
            }
        }
    }

    /** Returns once [url] has replayed all it holds, and that is merged. */
    private suspend fun caughtUp(url: String) {
        links.first { it[url]?.caught == true }
        val all = received.get()
        merged.first { it >= all }
    }

    /** Keeps the relay [url] up to date for as long as this connection to it lasts. */
    private suspend fun serve(url: String) {
        val recovering = lost && url !in recovered
        // As long as it's still sending, what it holds isn't known, and all of that would go to it again.
        var had = -1L
        for (round in 1..REPLAY_ROUNDS) {
            if (withTimeoutOrNull(replayWaitMs) { caughtUp(url) } != null) break
            val sent = replays[url] ?: 0L
            if (sent == had || sent == 0L) break
            had = sent
        }
        // Sent before a slow relay is done, a lost library's parts would replace the good ones there,
        // maybe the last: however long that takes. Known from before, or by what it has sent back so far.
        if (recovering && heldAt(url)) caughtUp(url)
        if (recovering) {
            // Another device's copy may have come first, and left this one's own nothing to change:
            // the parts made while there was none are no good now.
            remade.update { it + 1 }
            recovered += url
        }
        val waits = retries.getOrPut(url) { ConcurrentHashMap() }
        waits.values.removeAll { it.unanswered }
        var refreshed = Long.MIN_VALUE
        var refreshAt = elapsedMs() + DAY_MS
        while (true) {
            currentCoroutineContext().ensureActive()
            val passAt = elapsedMs()
            if (passAt >= refreshAt) {
                // Once a day everything goes again: a relay may have dropped it, and a position
                // saved every few seconds mustn't keep putting that off.
                refreshed = passAt
                refreshAt = passAt + DAY_MS
                links.update { all -> all[url]?.let { all + (url to it.copy(parts = emptyMap())) } ?: all }
            }
            val revision = changes.value
            val tick = playing.value
            val made = remade.value
            val parts = partsFor(revision, tick, made, refreshed)
            // A changed part (above all an empty replacement) can go at once.
            waits.entries.removeAll { (index, wait) -> parts.none { it.index == index && it.data == wait.data } }
            val open = url == LOCAL || url in transport.reachable()
            var paused = false
            if (open) for (part in parts) {
                if (links.value[url]?.parts?.get(part.index)?.data == part.data) {
                    // Taken after all (sent again once logged in, or answered late).
                    waits.remove(part.index)
                    continue
                }
                if ((waits[part.index]?.after ?: Long.MIN_VALUE) > elapsedMs()) continue
                paused = !send(url, part, waits)
                if (paused) break
                delay(pace)
            }
            delay(interval)
            if (paused) continue
            val every = if (metered()) meteredInterval else playingInterval
            val until = minOf(refreshAt, waits.values.minOfOrNull { it.after } ?: Long.MAX_VALUE) - elapsedMs()
            // One refusing for a while says nothing when it's over: looked at again now and then.
            withTimeoutOrNull(if (open) until else minOf(until, playingInterval)) {
                merge(
                    changes.filter { it != revision },
                    remade.filter { it != made },
                    // It replayed another copy than the one it should hold, or a part from before to empty.
                    if (!open) emptyFlow() else links.filter { all ->
                        val held = all[url]?.parts
                        held != null && (parts.any { it.index !in waits && held[it.index]?.data != it.data } ||
                            held.any { (index, copy) -> copy.data != PodcastBackup() && index !in waits && parts.none { it.index == index } })
                    },
                    // A position saved as an episode plays: shared with the next pass at the latest,
                    // and with a few relays, which every device hears. The rest get it with the next
                    // real change, as the episode stops at the latest.
                    playing.filter { it != tick }.map { delay(passAt + every - elapsedMs()) }
                        .filter { takesPositions(url) },
                ).first()
            }
        }
    }

    /** Whether [url] is one of the few a position goes to while its episode plays: the best of those that keep this device's parts. */
    private fun takesPositions(url: String): Boolean = url == LOCAL || url in transport.reachable()
        .filter { retries[it]?.containsKey(RECENT) != true && links.value[it]?.parts?.isNotEmpty() == true }.take(PLAYING_RELAYS)

    /** Sends [part] to [url]; false if nothing more should go there for now. */
    private suspend fun send(url: String, part: Packet, waits: MutableMap<Int, Retry>): Boolean {
        if (url == LOCAL) {
            if (!transport.publish(part.event)) return false
            if (part.data != PodcastBackup()) published.update { it + part.index }
            holds(url, part)
            return true
        }
        var noted = false
        val receipt = transport.sendPodcastPart(part.event, url, receiptTimeoutMs, this) {
            if (part.data != PodcastBackup()) {
                noted = cleanup?.remember(url, part.index, part.created) == true
                published.update { it + part.index }
            }
        }
        if (receipt != null && receipt.refusal == null) {
            waits.remove(part.index)
            cleanup?.accepted(url)
            holds(url, part)
            return true
        }
        val refusal = receipt?.refusal
        // Turned away, it isn't kept there, and needn't be erased later. Unless the answer was to
        // log in: the pool does, and sends it again.
        if (noted && refusal != null && refusal != Refusal.AuthRequired) cleanup?.unstored(url, part.index)
        // Dated afresh next time: the relay may hold a newer one.
        if (refusal != null) building.withLock { if (packets[part.index] === part) packets.remove(part.index) }
        // RelayHealth has the whole connection wait.
        if (refusal == Refusal.RateLimited) return false
        val wait = minOf(MAX_WAIT_MS, (waits[part.index]?.waitMs ?: (FIRST_WAIT_MS / 2)) * 2)
        waits[part.index] = Retry(part.data, elapsedMs() + wait, wait, unanswered = receipt == null)
        return true
    }

    private fun holds(url: String, part: Packet) = links.update { all ->
        all[url]?.let { all + (url to it.copy(parts = it.parts + (part.index to Copy(part.data, part.created)))) } ?: all
    }

    internal companion object {
        /** A transport without relays of its own (a test's, a local one). */
        private const val LOCAL = ""
        private const val DAY_MS = 24 * 60 * 60_000L
        private const val FIRST_WAIT_MS = 30_000L
        private const val MAX_WAIT_MS = 3_600_000L
        /** A part made longer ago than this is dated and signed again before it goes to another relay. */
        private const val REUSE_S = 600L

        /** The most waits for a relay that keeps sending: about five minutes. */
        private const val REPLAY_ROUNDS = 30
        /** How many relays a position goes to while its episode plays. */
        private const val PLAYING_RELAYS = 3

        /** The part of positions changed since the others were made: past any index those reach (see [PodcastMail.parts]). */
        const val RECENT = 1 shl 20
        private const val RECENT_ROWS = 10

        /** How far ahead of the clock an event may be dated: relays refuse ones further ahead. */
        const val AHEAD_S = 60L

        fun nowSeconds() = System.currentTimeMillis() / 1000

        /**
         * The newest created_at this app sent or saw of its own parts: a replacement must be later,
         * as relays keep the newest, and on a tie the lower id. Shared by each session's sync, as a
         * new one can start within the same second; a replay raises it after a clock went back.
         */
        val lastCreated = AtomicLong(0L)

        fun nextDate(previous: Long = 0L): Long = nowSeconds().let {
            maxOf(it, minOf(maxOf(previous, lastCreated.get()) + 1, it + AHEAD_S))
        }
    }
}
