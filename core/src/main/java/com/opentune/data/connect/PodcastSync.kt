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
    /**
     * Indices of this device's parts that may hold something on the relays: sent with data since
     * this sync started, or replayed with data (from before a restart). One past the parts there
     * are now (the list shrank) is sent as an empty part, as it may hold a removed show's private
     * feed address, and again with every part when a relay connects or at the daily refresh.
     */
    private val published = MutableStateFlow<Set<Int>>(emptySet())

    fun start(scope: CoroutineScope) {
        // Listen before the pool starts so an immediate replay cannot be missed.
        jobs += scope.launch(start = CoroutineStart.UNDISPATCHED) {
            transport.events.collect { event ->
                // This device's own parts as they were sent: even one that wouldn't check out
                // now (dated ahead) may hold a private feed address.
                val part = mail.open(event, checked = false) ?: return@collect
                currentCoroutineContext().ensureActive()
                if (part.device != myId) merge(part.data.checked())
                else {
                    // Not past a moment from now: relays refuse events dated ahead, and one kept
                    // while the clock ran fast mustn't date every later part ahead too.
                    val latest = System.currentTimeMillis() / 1000 + 60
                    lastCreated.accumulateAndGet(minOf(event.createdAt, latest)) { a, b -> maxOf(a, b) }
                    if (part.data != PodcastBackup()) published.update { it + part.index }
                }
            }
        }
        jobs += scope.launch {
            transport.connected.map { it > 0 }.distinctUntilChanged().collectLatest { connected ->
                if (connected) share()
            }
        }
    }

    fun stop() = jobs.forEach { it.cancel() }

    private companion object {
        /**
         * The newest created_at this app sent or saw of its own parts: a replacement must be later,
         * as relays keep the newest, and on a tie the lower id. Shared by each session's sync, as a
         * new one can start within the same second; a replay raises it after a clock went back.
         */
        val lastCreated = java.util.concurrent.atomic.AtomicLong(0L)
    }

    private suspend fun share() {
        val sent = mutableMapOf<Int, PodcastBackup>()
        val day = 24 * 60 * 60_000L
        var refreshAt = elapsedMs() + day
        var relays = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            // Position changes can arrive every few seconds. They must not keep
            // postponing the refresh of unchanged subscriptions and removals.
            val now = elapsedMs()
            if (now >= refreshAt) {
                sent.clear()
                refreshAt = now + day
            }
            // A relay connected since (late, or back after a drop) has had none of what was sent:
            // the pool sends only to relays open at the time, and passes each event on once.
            val open = transport.connected.value
            if (open > relays) sent.clear()
            relays = open
            val revision = changes.value
            val current = PodcastMail.parts(myId, snapshot())
            val known = published.value
            val parts = current + known.filter { it >= current.size }.sorted().map { PodcastPart(myId, it, PodcastBackup()) }
            var failed = false
            // Use the same timestamp for different tags. Only replacements need a later second.
            val created = maxOf(System.currentTimeMillis() / 1000, lastCreated.get() + 1)
            for (part in parts) {
                if (sent[part.index] == part.data) continue
                val event = mail.event(part, created)
                currentCoroutineContext().ensureActive()
                if (!transport.publish(event)) {
                    failed = true
                    break
                }
                lastCreated.accumulateAndGet(created) { a, b -> maxOf(a, b) }
                sent[part.index] = part.data
                if (part.data != PodcastBackup()) published.update { it + part.index }
                delay(pace)
            }
            // Throttle continuous playback without waiting for it to stop. Retry a refused
            // part even if the library doesn't change. Refresh stored events daily.
            delay(interval)
            if (failed) continue
            withTimeoutOrNull(refreshAt - elapsedMs()) {
                // A change here, a part of ours replayed since, or another relay connected.
                kotlinx.coroutines.flow.merge(
                    changes.filter { it != revision },
                    published.filter { it != known }.map { },
                    transport.connected.filter { it > relays }.map { },
                ).first()
            }
        }
    }
}
