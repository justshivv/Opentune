package com.opentune.data.connect

import android.util.Log
import com.opentune.data.history.History
import com.opentune.data.history.PlayRecord
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** What a device remembers of the boxes it has said: each one's fingerprint, by day and part. */
internal interface PlaysStore {
    var said: Map<String, String>
    var lastFull: Long
}

/** Kept for one [group] at a time: another group has heard none of it, and is told every box again. */
internal class PrefsPlaysStore(private val prefs: android.content.SharedPreferences, private val group: String) : PlaysStore {
    private val same get() = prefs.getString("plays_said_to", null) == group
    override var said: Map<String, String>
        get() = if (!same) emptyMap() else prefs.getStringSet("plays_said", null).orEmpty().mapNotNull { e -> e.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        set(value) {
            val moved = !same
            prefs.edit().apply {
                if (moved) putString("plays_said_to", group).remove("plays_last_full")
                putStringSet("plays_said", value.map { "${it.key}=${it.value}" }.toSet())
            }.apply()
        }
    override var lastFull: Long
        get() = if (same) prefs.getLong("plays_last_full", 0L) else 0L
        set(value) { prefs.edit().putLong("plays_last_full", value).apply() }
}

/**
 * Plays shared between the person's devices while Connect runs (see [PlayMail]): this device
 * says its own plays, a box a day, again when a day's plays change, and takes in the boxes the
 * others say, so Replay and Wrapped count every device's listening.
 */
internal class PlaysSync(
    private val mail: PlayMail,
    private val myId: String,
    private val transport: RoomTransport,
    private val store: PlaysStore,
    private val scope: CoroutineScope,
    private val records: () -> List<PlayRecord> = { History.records.value },
    private val merge: (List<PlayRecord>) -> Int = History::mergeShared,
    private val clock: () -> Long = System::currentTimeMillis,
    /** Between two boxes said, so a relay doesn't take a year's worth at once for flooding. */
    private val pace: Long = 300,
) {
    private val lock = Mutex()
    private val jobs = mutableListOf<Job>()
    private var lastCreated = 0L
    /** Boxes heard and not merged yet: merged together, a moment after the last. */
    private val heard = mutableListOf<PlayRecord>()
    private var mergeJob: Job? = null

    @OptIn(FlowPreview::class)
    fun start() {
        jobs += scope.launch {
            var before = 0
            transport.connected.collect { n ->
                if (before == 0 && n > 0) sayChanged()
                before = n
            }
        }
        jobs += scope.launch {
            // A play recorded here: the day's box is said again once things settle.
            History.records.drop(1).debounce(SETTLE_MS).collect { if (transport.connected.value > 0) sayChanged() }
        }
        jobs += scope.launch {
            transport.events.collect { event ->
                if (event.kind != PlayMail.KIND || event.pubkey != mail.author) return@collect
                val box = mail.open(event) ?: return@collect
                if (box.device == myId) return@collect
                synchronized(heard) { heard += PlayMailRules.records(box) }
                mergeJob?.cancel()
                mergeJob = scope.launch {
                    delay(MERGE_AFTER_MS)
                    val batch = synchronized(heard) { heard.toList().also { heard.clear() } }
                    val added = merge(batch)
                    if (added > 0) Log.i(TAG, "took in $added plays from other devices")
                }
            }
        }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        mergeJob?.cancel()
    }

    /** Says the boxes whose plays changed since they were last said; every box, now and then. */
    internal suspend fun sayChanged() = lock.withLock {
        val now = clock()
        val full = now - store.lastFull > FULL_EVERY_MS
        val said = if (full) emptyMap() else store.said
        val boxes = PlayMailRules.boxes(myId, PlayMailRules.shareable(records(), now))
        val keys = boxes.mapTo(HashSet()) { "${it.day}/${it.part}" }
        // Days gone past the window are forgotten; a box not said yet keeps its old fingerprint.
        val next = HashMap(said.filterKeys { it in keys })
        var sent = 0
        var stopped = false
        // Newest days first: those Replay is most likely showing.
        for (box in boxes.sortedByDescending { it.day }) {
            val key = "${box.day}/${box.part}"
            val print = PlayMailRules.fingerprint(box)
            if (said[key] == print) continue
            // No relay: what's left is said once one is reached.
            if (!transport.publish(mail.event(box, created()))) { stopped = true; break }
            next[key] = print
            sent++
            if (pace > 0) delay(pace)
        }
        store.said = next
        if (full && !stopped) store.lastFull = now
        if (sent > 0) Log.i(TAG, "shared $sent boxes of plays")
    }

    /** Seconds, always after the last: a relay keeps the box with the later time. */
    private fun created(): Long {
        lastCreated = maxOf(clock() / 1000, lastCreated + 1)
        return lastCreated
    }

    private companion object {
        const val TAG = "PlaysSync"
        const val SETTLE_MS = 20_000L
        const val MERGE_AFTER_MS = 1_500L
        /** Relays forget: every box is said again this often, for a device that joins later. */
        const val FULL_EVERY_MS = 7L * 24 * 60 * 60 * 1000
    }
}
