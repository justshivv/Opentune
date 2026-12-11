package com.opentune.data.connect

import android.util.Log
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** A device's own add-on list, as [AddonsSync] reads and changes it. */
interface SyncedAddonList {
    /** The list as it's shared: in order, without the add-ons that live on this device itself. */
    fun shared(): List<SyncedAddon>

    /** Fires when the listener changes the list here. */
    val changes: Flow<Unit>

    /** Makes the list here what [incoming] says (see [AddonSyncRules.apply]). */
    suspend fun take(incoming: List<SyncedAddon>)
}

/** The lists to choose between the first time a device shares: how many add-ons each has. */
data class AddonSyncQuestion(val theirs: Int, val mine: Int)

/** The person's pick: the group's list, this device's, or both together. */
enum class AddonSyncChoice { THEIRS, MINE, BOTH }

/** What a device remembers between runs about the list it shares. */
interface AddonSyncStore {
    /** [AddonsBox.at] of the box last taken or said here; 0 for none. */
    var takenAt: Long
    /** [AddonSyncRules.fingerprint] of this device's list when it last matched the group's. */
    var said: String
    /** Whether this device has settled with the group's list since sharing was turned on here. */
    var settled: Boolean
}

/**
 * The add-on list shared between the person's devices while Connect runs, when turned on (see
 * [AddonMail]). The newest list any device saved is the one: a change here is said a moment
 * later, a newer one from another device is taken. Nothing is said before the relays have
 * told what they keep, so a device coming back with an old list never overwrites a newer one.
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
    private val settleMs: Long = 2_000,
    /** How long to wait for the relays to say what they keep before going on without. */
    private val storedWaitMs: Long = 8_000,
) {
    private val _question = MutableStateFlow<AddonSyncQuestion?>(null)
    val question: StateFlow<AddonSyncQuestion?> = _question.asStateFlow()

    private val lock = Mutex()
    private val jobs = mutableListOf<Job>()
    @Volatile private var ready = false
    private var latest: AddonsBox? = null
    private var latestCreated = 0L

    @OptIn(FlowPreview::class)
    fun start() {
        jobs += scope.launch {
            transport.events.collect { event ->
                val box = mail.open(event) ?: return@collect
                lock.withLock {
                    latestCreated = maxOf(latestCreated, event.createdAt)
                    if (latest.let { it == null || box.at > it.at }) latest = box
                    if (ready) consider(box)
                }
            }
        }
        jobs += scope.launch {
            transport.connected.first { it > 0 }
            // The first relay done with what it keeps; the others' copies come a moment after.
            withTimeoutOrNull(storedWaitMs) { transport.caughtUp.first(); delay(GRACE_MS) }
            lock.withLock {
                ready = true
                val box = latest
                when {
                    box != null -> {
                        consider(box)
                        // A change made here before the relays answered is said now.
                        if (store.settled) sayIfChanged()
                    }
                    // Nothing kept: this device's list is the group's (one with nothing to share
                    // waits for one that has), or the relays forgot the list it last said.
                    list.shared().isNotEmpty() || store.takenAt > 0 -> { store.settled = true; say() }
                    else -> store.settled = true
                }
            }
        }
        jobs += scope.launch {
            list.changes.debounce(settleMs).collect { lock.withLock { if (ready && store.settled) sayIfChanged() } }
        }
        jobs += scope.launch {
            // Said while no relay was reached: said again once one is.
            var before = transport.connected.value
            transport.connected.collect { n ->
                if (before == 0 && n > 0) lock.withLock { if (ready && store.settled) sayIfChanged() }
                before = n
            }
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
                val box = latest ?: return@withLock
                _question.value = null
                store.settled = true
                when (choice) {
                    AddonSyncChoice.THEIRS -> take(box)
                    AddonSyncChoice.MINE -> say()
                    AddonSyncChoice.BOTH -> combine(box)
                }
            }
        }
    }

    private suspend fun consider(box: AddonsBox) {
        if (!store.settled) {
            val mine = list.shared()
            val theirs = AddonSyncRules.clean(box.sources)
            when {
                AddonSyncRules.same(theirs, mine) -> {
                    store.settled = true
                    store.takenAt = box.at
                    store.said = AddonSyncRules.fingerprint(mine)
                }
                // Only one side has add-ons of the person's own: nothing to choose, both are kept.
                mine.none { it.url != null } || theirs.none { it.url != null } -> { store.settled = true; combine(box) }
                else -> _question.value = AddonSyncQuestion(theirs.size, mine.size)
            }
            return
        }
        if (box.at <= store.takenAt) return
        take(box)
    }

    private suspend fun take(box: AddonsBox) {
        list.take(box.sources)
        store.takenAt = box.at
        // What this device made of it, so taking it isn't said back as a change.
        store.said = AddonSyncRules.fingerprint(list.shared())
        Log.i(TAG, "took the add-on list from another device")
    }

    /** The group's list with this device's add-ons it lacks after it; said when that's more than the group's. */
    private suspend fun combine(box: AddonsBox) {
        val theirs = AddonSyncRules.clean(box.sources)
        list.take(AddonSyncRules.merged(theirs, list.shared()))
        val now = list.shared()
        if (AddonSyncRules.same(now, theirs)) {
            store.takenAt = box.at
            store.said = AddonSyncRules.fingerprint(now)
        } else {
            say()
        }
    }

    private fun sayIfChanged() {
        if (AddonSyncRules.fingerprint(list.shared()) != store.said) say()
    }

    private fun say() {
        val sources = list.shared()
        // After the newest box seen, whatever this device's clock says: the change made here is the last.
        val box = AddonsBox(at = maxOf(clock(), (latest?.at ?: 0L) + 1), by = myId, sources = sources)
        val created = maxOf(clock() / 1000, latestCreated + 1)
        if (!transport.publish(mail.event(box, created))) return
        latest = box
        latestCreated = created
        store.takenAt = box.at
        store.said = AddonSyncRules.fingerprint(sources)
        Log.i(TAG, "shared the add-on list (${sources.size})")
    }

    private companion object {
        const val TAG = "AddonsSync"
        const val GRACE_MS = 1_500L
    }
}
