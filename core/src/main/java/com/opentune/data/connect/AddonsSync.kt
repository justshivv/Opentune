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
    /**
     * The add-ons ([AddonSyncRules.tagOf] of their [SyncedAddon.ref]) this device said in its fresh lists since it
     * settled [alone], until one was merged: what it removed since is told from them ([AddonsBox.gone]). Kept over
     * a restart.
     */
    var freshSaid: Set<String>
    /**
     * For each device, the time of the newest fresh list of its this device took in (merged or asked about): an
     * older one or the same again, replayed by a relay that missed the newer, isn't taken in again. Kept over a
     * restart, and as long as the group is the same.
     */
    var freshSeen: Map<String, Long>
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
    /** Lists the person kept this device's own over (their add-ons, by address): not asked about again. */
    private val declined = HashSet<Set<String>>()
    /** Fresh lists ignored (not newer than one of their device taken in) that were answered, as "by@at": once each. */
    private val answeredStale = HashSet<String>()

    @OptIn(FlowPreview::class, ExperimentalCoroutinesApi::class)
    fun start() {
        // What an earlier build kept here as full addresses (which can carry tokens), not as short tags, isn't kept.
        store.freshSaid.filterTo(HashSet()) { TAG_FORM.matches(it) }.let { if (it.size != store.freshSaid.size) store.freshSaid = it }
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
                noteFresh(box)
                val over = answering(box)
                when (choice) {
                    AddonSyncChoice.THEIRS -> {
                        take(box)
                        // Not what the relays keep now (this device's own, said before the group's turned up), or a
                        // fresh list (its device is told it was seen): said as the newest.
                        if (latest != box || over != null) { store.at = after(box); say(over) }
                    }
                    AddonSyncChoice.MINE -> { declined += ownOf(AddonSyncRules.clean(box.sources)); store.at = after(box); say(over) }
                    // The lists as the question showed them: nothing is dropped from either.
                    AddonSyncChoice.BOTH -> combine(box)
                }
            }
        }
    }

    private suspend fun becameReady() {
        val box = latest
        if (store.settled) {
            // Another device's list where this one's was never merged with any (or a fresh one): merged or
            // asked about there ([toMerge]), as when it comes late in the same run.
            return reconcile(again = true)
        }
        if (box != null) return firstTime(box)
        // Nothing kept: this device's list is the group's. One with none of the person's own add-ons
        // (catalog ones only, as a fresh device has) waits for one that has: the group's may be on a
        // relay it can't reach, and saying its own would make the others drop theirs.
        settle()
        store.alone = true
        store.aloneAt = clock()
        store.freshSaid = emptySet()
        if (mine().any { it.url != null }) {
            // As old as its last change, not as new as now: a list changed later elsewhere still wins.
            store.at = maxOf(store.at, list.editedAt, 1L)
            say()
        }
    }

    private suspend fun consider(box: AddonsBox) {
        when {
            !store.settled -> firstTime(latest ?: box)
            // Not the newest perhaps (an older list, or one as old as this device's own), but one to merge.
            toMerge(box) && box.over?.startsWith("$myId@") != true -> reopen(box)
            // A fresh list not newer than one of its device taken in is ignored ([toMerge]), but that device may be
            // waiting for an answer that never came (its state was reset, or this device took in a time that its clock
            // didn't reach after it was put right): this device's list answers it once, and the device, never merged,
            // merges it. Without `over`: it must not take that for the answer to its own list.
            staleFresh(box) && answeredStale.add("${box.by}@${box.at}") -> { reconcile(); say() }
            else -> reconcile()
        }
    }

    /** [box] is another device's fresh list, no newer than one of its device taken in here. */
    private fun staleFresh(box: AddonsBox): Boolean =
        box.fresh && box.by != myId && box.at <= (store.freshSeen[box.by] ?: 0L)

    /**
     * Whether [box], another device's list, is to be merged here (or asked about) rather than taken or
     * outdone: this device's list was never merged with another's ([AddonSyncStore.alone]), so any other
     * one may lack what it has; or [box] is such a list itself ([AddonsBox.fresh]), newer than any fresh list of
     * its device taken in here ([AddonSyncStore.freshSeen]).
     */
    private fun toMerge(box: AddonsBox): Boolean =
        box.by != myId && (store.alone || (box.fresh && box.at > (store.freshSeen[box.by] ?: 0L)))

    /** Back to the first-time choice over [box]: this device's list and it are combined, or the person asked. */
    private suspend fun reopen(box: AddonsBox) {
        store.settled = false
        store.alone = false
        store.aloneAt = 0
        store.freshSaid = emptySet()
        firstTime(box)
    }

    /** This device's list and the group's newest made one: whichever was changed last. */
    private suspend fun reconcile(again: Boolean = false) {
        noteEdits()
        val box = latest
        // Another device merged this one's fresh list, or the person picked over it there: it was seen, so this
        // device's list is no longer fresh. As it is now: what comes back is an edit like any. An earlier version
        // (changed here meanwhile): the changes made here since go on top of what came back, and nothing that
        // came is dropped.
        if (box != null && store.alone && box.by != myId && box.over?.startsWith("$myId@") == true) {
            if (box.over == "$myId@${store.at}") { store.alone = false; store.freshSaid = emptySet() }
            else {
                // Not what this device removed since it said it: that came back only because the answer is to an older list.
                val here = mine().mapTo(HashSet()) { it.ref }
                val came = AddonSyncRules.clean(box.sources).filter { it.ref in here || AddonSyncRules.tagOf(it.ref) !in store.freshSaid }
                settle()
                adopt(AddonSyncRules.merged(mine(), came))
                store.at = after(box)
                return say()
            }
        }
        when {
            box == null -> if (store.at > 0) say() // The relays forgot it.
            // A list never merged with another's, here or there, isn't an edit to take or outdo, whatever the
            // times say: taken, one would drop what the other has and it lacks. Combined, or the person asked.
            toMerge(box) -> reopen(box)
            box.at > store.at -> take(box)
            box.at < store.at -> say()
            box.by == myId && again -> say()
        }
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
        // Decided on the lists as they are: this device's own add-ons count for what's to be asked, whatever the
        // other device removed from its earlier fresh list before any was merged. That ([AddonsBox.gone]) is
        // dropped here only where the lists come together by themselves (not asked), from the result.
        val all = mine()
        val theirs = AddonSyncRules.clean(box.sources)
        val named = goneOf(box, theirs)
        // Only a device whose earlier fresh list was taken in here is believed about what it removed from it: this one
        // then had that list, and the change is the sender's own. From one never heard before, a removal of what this
        // device has of its own is no answer to what this device has: asked.
        val known = box.by in store.freshSeen
        val gone = if (known) named else emptySet()
        val unsure = !known && all.any { it.url != null && AddonSyncRules.tagOf(it.ref) in named }
        // Counted as taken in only where it settles, or once the person has answered: a question shown and not
        // answered (a restart, "not now") must be asked again from the same list, not decided by what it said.
        when {
            AddonSyncRules.same(theirs, all) -> {
                settle()
                noteFresh(box)
                store.at = maxOf(box.at, latest?.at ?: 0L)
                // A fresh list here already: its device is told, by a list that isn't fresh, so it stops saying it is.
                answering(box)?.let { store.at = after(box); say(it) }
            }
            // Only one side has add-ons of the person's own, or either already has all of the other's:
            // nothing to choose, both are kept.
            !unsure && (all.none { it.url != null } || theirs.none { it.url != null } ||
                all.filter { it.url != null }.all { m -> theirs.any { it.ref == m.ref } } ||
                theirs.filter { it.url != null }.all { t -> all.any { it.ref == t.ref } }) -> {
                settle()
                noteFresh(box)
                all.filter { AddonSyncRules.tagOf(it.ref) !in gone }.let { if (it.size != all.size) adopt(it) }
                combine(box)
            }
            // A list the person already kept this device's own over (the same one again, or a forged one
            // sent again): kept so, unasked.
            ownOf(theirs) in declined -> { settle(); noteFresh(box); store.at = after(box); say(answering(box)) }
            else -> {
                askedAbout = box
                _question.value = AddonSyncQuestion(theirs.size, all.size, AddonSyncRules.canCombine(theirs, all))
            }
        }
    }

    /**
     * What [box]'s device removed from its earlier fresh list before any was merged ([AddonsBox.gone]), as
     * [AddonSyncRules.tagOf]; nothing for any other list, for an older fresh list than one of the device's taken in
     * (it lacks what the newer said, and may name what was added back since), or for what [theirs] has itself.
     * At most as many as a list holds: more is no list's.
     */
    private fun goneOf(box: AddonsBox, theirs: List<SyncedAddon>): Set<String> {
        if (!box.fresh || box.by == myId || box.at < (store.freshSeen[box.by] ?: 0L)) return emptySet()
        return box.gone.orEmpty().take(MAX_GONE).toSet() - theirs.mapTo(HashSet()) { AddonSyncRules.tagOf(it.ref) }
    }

    /** [box], another device's fresh list, is taken in: the next one of its device has to be newer. */
    private fun noteFresh(box: AddonsBox) {
        if (!box.fresh || box.by == myId || box.at <= (store.freshSeen[box.by] ?: 0L)) return
        store.freshSeen = (store.freshSeen + (box.by to box.at)).entries.sortedByDescending { it.value }.take(MAX_SEEN).associate { it.key to it.value }
    }

    private fun settle() {
        store.settled = true
        store.alone = false
        store.aloneAt = 0
        store.freshSaid = emptySet()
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
        // A fresh list is always answered (with one that isn't), so its device stops saying it is.
        val over = answering(box)
        if (AddonSyncRules.same(mine(), theirs) && latest == box && over == null) {
            store.at = box.at
        } else {
            // More than the group's list, or not what the relays keep now (this device's own,
            // said before the group's turned up): said as the newest.
            store.at = after(box)
            say(over)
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

    /** The person's own add-ons in [list], by address: what tells two lists apart for [declined]. */
    private fun ownOf(list: List<SyncedAddon>): Set<String> = list.mapNotNullTo(HashSet()) { it.url }

    /** The list this device says: its own (the ones added here named as from here) and what it kept aside. */
    private fun mine(): List<SyncedAddon> {
        val name = myName().take(60).ifBlank { null }
        val here = list.shared().map { if (it.url != null && it.from == null && name != null) it.copy(from = name) else it }
        return AddonSyncRules.withKept(here, store.kept)
    }

    /** [box]'s key when it's another device's fresh list: the answer names it ([AddonsBox.over]). */
    private fun answering(box: AddonsBox): String? = if (box.fresh && box.by != myId) "${box.by}@${box.at}" else null

    private fun say(over: String? = null) {
        val sources = mine()
        // A list never merged with another device's (none heard yet), changed here since or not: the others
        // combine it, not take it, and answer with theirs. Once one is merged here, it's an edit like any.
        val fresh = store.alone
        val tags = sources.map { AddonSyncRules.tagOf(it.ref) }
        val gone = if (fresh) (store.freshSaid - tags.toSet()).toList().takeLast(MAX_GONE).takeIf { it.isNotEmpty() } else null
        val box = AddonsBox(at = store.at, by = myId, sources = sources, fresh = fresh, over = over, gone = gone)
        val created = maxOf(clock() / 1000, latestCreated + 1)
        // Not sent (no relay open): said once they're back and through what they keep.
        if (!transport.publish(mail.event(box, created))) return
        if (fresh) store.freshSaid = store.freshSaid + tags
        latest = box
        latestCreated = created
        Log.i(TAG, "shared the add-on list (${sources.size})")
    }

    private fun hostOf(url: String): String = runCatching { java.net.URI(url).host }.getOrNull() ?: url

    private companion object {
        const val TAG = "AddonsSync"
        /** How far ahead of this device's clock a list's time is believed. */
        const val AHEAD_MS = 10 * 60_000L
        /** How many removed add-ons a fresh list names at most ([AddonsBox.gone]), and are heeded. */
        const val MAX_GONE = 64
        /** How many devices' newest fresh lists are remembered ([AddonSyncStore.freshSeen]). */
        const val MAX_SEEN = 16
        /** What [AddonSyncRules.tagOf] gives: 16 hex characters. */
        val TAG_FORM = Regex("[0-9a-f]{16}")
    }
}
