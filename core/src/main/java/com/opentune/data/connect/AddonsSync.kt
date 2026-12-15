package com.opentune.data.connect

import android.util.Log
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A device's own add-on list, as [AddonsSync] reads and changes it. */
interface SyncedAddonList {
    /** The list as it's shared: in order, without the add-ons on this device or its network. */
    fun shared(): List<SyncedAddon>

    /**
     * When the listener last changed the list here (added, removed, switched or moved an
     * add-on), by this device's clock; 0 for never. Kept across runs, so a change made while
     * the devices weren't reached still counts from when it was made.
     */
    val editedAt: Long

    /** Fires when the listener changes the list here, not when it's taken from another device. */
    val changes: Flow<Unit>

    /** Makes the list here what [incoming] says (see [AddonSyncRules.apply]). */
    suspend fun take(incoming: List<SyncedAddon>)
}

/**
 * The lists to choose between the first time a device shares: how many add-ons each has, and
 * whether both together fit ([AddonSyncRules.canCombine]).
 */
data class AddonSyncQuestion(val theirs: Int, val mine: Int, val canCombine: Boolean = true)

/** The person's pick: the group's list, this device's, or both together. */
enum class AddonSyncChoice { THEIRS, MINE, BOTH }

/** One of the person's own add-ons, new here from another device: [from] is where it was added. */
data class AddonArrival(val name: String, val from: String?)

/** What a device remembers between runs about the list it shares. */
interface AddonSyncStore {
    /**
     * When the list this device has was made: the time of the listener's last change here, or
     * the [AddonsBox.at] of the group's list it took. 0 for none. A list is only ever said with
     * this time, never the time it's sent, so an old one sent again stays old.
     */
    var at: Long
    /** The [SyncedAddonList.editedAt] already counted in [at]. */
    var seenEdit: Long
    /** Whether this device has settled with the group's list since sharing was turned on here. */
    var settled: Boolean
    /**
     * Settled without finding a group list (none was kept, or it came too late). A group list
     * older than this device's turning up afterwards is the person's choice again, not dropped.
     */
    var alone: Boolean
    /** When this device settled [alone] (its clock); 0 for none. Kept over a restart, as [alone] is. */
    var aloneAt: Long
    /** The group's add-ons this device can't take, said on as they are. */
    var kept: List<KeptAddon>
}

/**
 * The add-on list shared between the person's devices while Connect runs, when turned on (see
 * [AddonMail]). The newest list is the one: its time is when it was changed, wherever that was,
 * not when it was sent. A change here is said a moment later; a newer one from another device
 * is taken. Nothing is said before the relays have told what they keep, after every reconnect.
 *
 * The first time a device shares, its list and the group's may differ: then nothing happens
 * until the person picks ([question], [answer]).
 */
internal class AddonsSync(
    private val mail: AddonMail,
    private val myId: String,
    private val transport: RoomTransport,
    private val list: SyncedAddonList,
    private val store: AddonSyncStore,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    /** This device's name, shown on the add-ons added here where they arrive. */
    private val myName: () -> String = { "" },
    private val settleMs: Long = 2_000,
    /**
     * How long to wait for relays that haven't said what they keep while others have. Until
     * every open relay has, or this passes, nothing is said.
     */
    private val storedWaitMs: Long = 8_000,
    private val graceMs: Long = 500,
) {
    private val _question = MutableStateFlow<AddonSyncQuestion?>(null)
    val question: StateFlow<AddonSyncQuestion?> = _question.asStateFlow()

    private val _arrivals = MutableSharedFlow<AddonArrival>(extraBufferCapacity = 16)
    /** The person's own add-ons that came here from another device, to tell the listener. */
    val arrivals: SharedFlow<AddonArrival> = _arrivals.asSharedFlow()

    private val lock = Mutex()
    private val jobs = mutableListOf<Job>()
    private var ready = false
    private var latest: AddonsBox? = null
    private var latestCreated = 0L
    /** The group's list [question] is about. */
    private var askedAbout: AddonsBox? = null

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    fun start() {
        jobs += scope.launch {
            transport.events.collect { event ->
                val opened = mail.open(event) ?: return@collect
                // A list from far ahead of this clock (a wrong clock, or a forged one) is taken as from a
                // little ahead: it can't outrank every change made here for good.
                val box = opened.at.coerceAtMost(clock() + AHEAD_MS).let { if (it == opened.at) opened else opened.copy(at = it) }
                lock.withLock {
                    latestCreated = maxOf(latestCreated, event.createdAt)
                    if (latest.let { it == null || box.at > it.at || (box.at == it.at && box.by > it.by) }) latest = box
                    if (ready) consider(box)
                }
            }
        }
        jobs += scope.launch {
            transport.catchUp.collectLatest { c ->
                if (c.open == 0) {
                    lock.withLock { ready = false }
                    return@collectLatest
                }
                when {
                    c.all -> delay(graceMs)
                    // No relay through yet: wait for one.
                    c.done == 0 -> return@collectLatest
                    // One that never finishes isn't waited for for ever.
                    else -> delay(storedWaitMs)
                }
                lock.withLock {
                    if (!ready) {
                        ready = true
                        becameReady()
                    } else {
                        // Back after a reconnect: said again if this device has the newest, in
                        // case what it sent before never reached a relay.
                        reconcile(again = true)
                    }
                }
            }
        }
        jobs += scope.launch {
            list.changes.debounce(settleMs).collect { lock.withLock { if (ready && store.settled) reconcile() } }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs.clear()
        _question.value = null
    }

    /** The person's pick when asked: the group's list, this device's, or both together. */
    fun answer(choice: AddonSyncChoice) {
        scope.launch {
            lock.withLock {
                val box = askedAbout ?: latest ?: return@withLock
                val asked = _question.value ?: return@withLock
                if (choice == AddonSyncChoice.BOTH && !asked.canCombine) return@withLock
                settle()
                when (choice) {
                    AddonSyncChoice.THEIRS -> {
                        take(box)
                        // Not what the relays keep now (this device's own, said before the group's turned up): said as the newest.
                        if (latest != box) { store.at = after(box); say() }
                    }
                    AddonSyncChoice.MINE -> { store.at = after(box); say() }
                    AddonSyncChoice.BOTH -> combine(box)
                }
            }
        }
    }

    private suspend fun becameReady() {
        val box = latest
        if (store.settled) {
            // The group's list, older than when this device settled without it, kept on a relay this run
            // reaches: asked about, as when it comes late in the same run.
            if (box != null && cameLate(box)) return reopen(box)
            return reconcile(again = true)
        }
        if (box != null) return firstTime(box)
        // Nothing kept: this device's list is the group's. One with none of the person's own add-ons
        // (catalog ones only, as a fresh device has) waits for one that has: the group's may be on a
        // relay it can't reach, and saying its own would make the others drop theirs.
        settle()
        store.alone = true
        store.aloneAt = clock()
        if (mine().any { it.url != null }) {
            // As old as its last change, not as new as now: a list changed later elsewhere still wins.
            store.at = maxOf(store.at, list.editedAt, 1L)
            say()
        }
    }

    private suspend fun consider(box: AddonsBox) {
        when {
            !store.settled -> firstTime(latest ?: box)
            cameLate(box) -> reopen(box)
            else -> reconcile()
        }
    }

    /**
     * Whether [box] is the group's list, made before this device settled without it: the person picks.
     * Measured against when it settled, not its list's time, which is that of its last change: the
     * group's may be newer and would drop this device's own unasked.
     */
    private fun cameLate(box: AddonsBox): Boolean =
        box.by != myId && store.alone && box.at < (store.aloneAt.takeIf { it > 0 } ?: store.at)

    /** Back to the first-time choice over [box]: this device's list and it are combined, or the person asked. */
    private suspend fun reopen(box: AddonsBox) {
        store.settled = false
        store.alone = false
        store.aloneAt = 0
        firstTime(box)
    }

    /** This device's list and the group's newest made one: whichever was changed last. */
    private suspend fun reconcile(again: Boolean = false) {
        noteEdits()
        val box = latest
        when {
            box == null -> if (store.at > 0) say() // The relays forgot it.
            // A newer list that was never merged with the group's (its device heard none) isn't an edit:
            // taken, it would drop what this device has and it lacks. Combined, or the person asked.
            box.at > store.at && box.fresh && box.by != myId -> reopen(box)
            box.at > store.at -> take(box)
            box.at < store.at -> say()
            box.by == myId && again -> say()
        }
        if (box != null && box.by != myId) store.alone = false
    }

    /** The listener's change made here since last counted: this device's list is from then. */
    private fun noteEdits() {
        val edited = list.editedAt
        if (edited <= store.seenEdit) return
        store.seenEdit = edited
        // Not before the list it changed, whatever the clocks say.
        store.at = maxOf(edited, store.at + 1)
    }

    private suspend fun firstTime(box: AddonsBox) {
        val mine = mine()
        val theirs = AddonSyncRules.clean(box.sources)
        when {
            AddonSyncRules.same(theirs, mine) -> {
                settle()
                store.at = maxOf(box.at, latest?.at ?: 0L)
            }
            // Only one side has add-ons of the person's own, or the group's already has all of this
            // device's: nothing to choose, both are kept.
            mine.none { it.url != null } || theirs.none { it.url != null } ||
                mine.filter { it.url != null }.all { m -> theirs.any { it.ref == m.ref } } -> { settle(); combine(box) }
            else -> {
                askedAbout = box
                _question.value = AddonSyncQuestion(theirs.size, mine.size, AddonSyncRules.canCombine(theirs, mine))
            }
        }
    }

    private fun settle() {
        store.settled = true
        store.alone = false
        store.aloneAt = 0
        store.seenEdit = list.editedAt
        askedAbout = null
        _question.value = null
    }

    private suspend fun take(box: AddonsBox) {
        adopt(AddonSyncRules.clean(box.sources))
        store.at = box.at
        Log.i(TAG, "took the add-on list from another device")
    }

    /** The group's list with this device's add-ons it lacks after it; said when that's more than the group's. */
    private suspend fun combine(box: AddonsBox) {
        val theirs = AddonSyncRules.clean(box.sources)
        adopt(AddonSyncRules.merged(theirs, mine()))
        if (AddonSyncRules.same(mine(), theirs) && latest == box) {
            store.at = box.at
        } else {
            // More than the group's list, or not what the relays keep now (this device's own,
            // said before the group's turned up): said as the newest.
            store.at = after(box)
            say()
        }
    }

    /** A time after [box] and anything newer seen, whatever this device's clock says. */
    private fun after(box: AddonsBox): Long = maxOf(clock(), box.at + 1, (latest?.at ?: 0L) + 1, store.at + 1)

    /** Makes the list here [incoming], keeping aside what can't be taken and telling what's new. */
    private suspend fun adopt(incoming: List<SyncedAddon>) {
        val before = list.shared().mapNotNullTo(HashSet()) { it.url }
        list.take(incoming)
        val here = list.shared()
        store.kept = AddonSyncRules.keptOf(incoming, here)
        for (s in here) {
            if (s.url == null || s.url in before) continue
            _arrivals.tryEmit(AddonArrival(s.name?.ifBlank { null } ?: hostOf(s.url), s.from?.ifBlank { null }))
        }
    }

    /** The list this device says: its own (the ones added here named as from here) and what it kept aside. */
    private fun mine(): List<SyncedAddon> {
        val name = myName().take(60).ifBlank { null }
        val here = list.shared().map { if (it.url != null && it.from == null && name != null) it.copy(from = name) else it }
        return AddonSyncRules.withKept(here, store.kept)
    }

    private fun say() {
        val sources = mine()
        // The list this device settled alone with, unchanged since and never merged with the group's
        // (none heard yet): the others combine it, not take it. A change made since is an edit like any.
        val fresh = store.alone && store.aloneAt > 0 && store.at <= store.aloneAt
        val box = AddonsBox(at = store.at, by = myId, sources = sources, fresh = fresh)
        val created = maxOf(clock() / 1000, latestCreated + 1)
        // Not sent (no relay open): said once they're back and through what they keep.
        if (!transport.publish(mail.event(box, created))) return
        latest = box
        latestCreated = created
        Log.i(TAG, "shared the add-on list (${sources.size})")
    }

    private fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull() ?: url

    private companion object {
        const val TAG = "AddonsSync"
        /** How far ahead of this device's clock a list's time is believed. */
        const val AHEAD_MS = 10 * 60_000L
    }
}
