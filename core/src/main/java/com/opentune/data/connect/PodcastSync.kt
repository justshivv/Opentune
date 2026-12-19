package com.opentune.data.connect

import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Shares a snapshot on connection, then only changed parts. Local files are the offline queue. */
internal class PodcastSync(
    private val mail: PodcastMail,
    private val myId: String,
    private val transport: RoomTransport,
    private val changes: StateFlow<Long> = Podcasts.changes,
    private val snapshot: () -> PodcastBackup = Podcasts::snapshot,
    private val merge: (PodcastBackup) -> Unit = Podcasts::mergeShared,
    private val interval: Long = 5_000L,
    private val pace: Long = 250L,
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val jobs = mutableListOf<Job>()
    private var lastCreated = 0L
    /**
     * This device's parts the relays hold (seen replayed), by index. One past the parts there are
     * now (the list shrank, here or before a restart) is replaced with an empty part: it may hold
     * a removed show's private feed address.
     */
    private val stored = MutableStateFlow<Set<Int>>(emptySet())

    fun start(scope: CoroutineScope) {
        // Listen before the pool starts so an immediate replay cannot be missed.
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.events.collect { event ->
                val part = mail.open(event) ?: return@collect
                currentCoroutineContext().ensureActive()
                if (part.device != myId) merge(part.data)
                else if (part.data == PodcastBackup()) stored.update { it - part.index }
                else stored.update { it + part.index }
            }
        }
        jobs += scope.launch {
            transport.connected.map { it > 0 }.distinctUntilChanged().collectLatest { connected ->
                if (connected) share()
            }
        }
    }

    fun stop() = jobs.forEach { it.cancel() }

    private suspend fun share() {
        val sent = mutableMapOf<Int, PodcastBackup>()
        val day = 24 * 60 * 60_000L
        var refreshAt = elapsedMs() + day
        while (true) {
            currentCoroutineContext().ensureActive()
            // Position changes can arrive every few seconds. They must not keep
            // postponing the refresh of unchanged subscriptions and removals.
            val now = elapsedMs()
            if (now >= refreshAt) {
                sent.clear()
                refreshAt = now + day
            }
            val revision = changes.value
            val current = PodcastMail.parts(myId, snapshot())
            val known = stored.value
            val stale = (known + sent.keys).filter { it >= current.size }.sorted()
            val parts = current + stale.map { PodcastPart(myId, it, PodcastBackup()) }
            var failed = false
            // Use the same timestamp for different tags. Only replacements need a later second.
            val created = maxOf(System.currentTimeMillis() / 1000, lastCreated + 1)
            for (part in parts) {
                if (sent[part.index] == part.data) continue
                val event = mail.event(part, created)
                currentCoroutineContext().ensureActive()
                if (!transport.publish(event)) {
                    failed = true
                    break
                }
                lastCreated = created
                sent[part.index] = part.data
                delay(pace)
            }
            // Throttle continuous playback without waiting for it to stop. Retry a refused
            // part even if the library doesn't change. Refresh stored events daily.
            delay(interval)
            if (!failed) withTimeoutOrNull(refreshAt - elapsedMs()) {
                // A change here, or a part of ours replayed that may now be past the end.
                kotlinx.coroutines.flow.merge(changes.filter { it != revision }, stored.filter { it != known }).first()
            }
        }
    }
}
