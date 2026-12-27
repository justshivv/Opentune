package com.opentune.data.connect

import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.Refusal
import com.opentune.data.together.RelayLink
import com.opentune.data.together.RelayReceipt
import com.opentune.data.together.RoomTransport
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PodcastSyncTest {
    private val show = PodcastShow(PodcastFeeds.showId("https://example.org/private.xml"), "Private show")
    private val followed = PodcastBackup().subscription(show, true, 100)
    private val episode = PodcastEpisode("episode", "Story", show.title)
    private val played = Podcasts.Progress(episode, 55_000, 60_000, 101, finished = true)
    private val mail = PodcastMail(ConnectGroup.generate().secret)

    @Test fun removalSurvivesStaleSnapshotsAndAllowsRefollow() {
        val removed = followed.subscription(show, false, 102)
        val legacy = PodcastBackup(shows = listOf(show))
        for (old in listOf(legacy, followed, followed.subscription(show, true, 102))) {
            assertEquals(removed, old.mergedWith(removed))
            assertEquals(removed, removed.mergedWith(old))
        }
        assertFalse(removed.toString().contains(show.browseId))
        val again = removed.subscription(show, true, 101)
        assertEquals(again, again.mergedWith(removed))
        assertEquals(again, removed.mergedWith(again))
    }

    @Test fun aRefollowUpdatesOldMetadataAndProgressKeepsTheNewestRewind() {
        val renamed = show.copy(title = "New title")
        val original = followed.copy(progress = listOf(played))
        val rewind = played.copy(positionMs = 33_000, finished = false, updatedAt = 200)
        val newer = followed.subscription(renamed, true, 120).copy(progress = listOf(rewind))
        assertEquals(newer, newer.mergedWith(original))
        assertEquals(newer, original.mergedWith(newer))
    }

    @Test fun independentEditsAndExplicitResetConvergeEvenWithReorderedParts() {
        val another = PodcastShow("MPSP1", "More")
        val a = followed.copy(progress = listOf(played))
        val reset = played.copy(finished = false, positionMs = 0, markedUnplayed = true)
        val b = followed.subscription(show, false, 103).subscription(another, true, 104).copy(progress = listOf(reset))
        assertEquals(b, a.mergedWith(b))
        assertEquals(b, b.mergedWith(a))
        val restored = PodcastMail.parts("phone", b).reversed().fold(a) { state, part ->
            state.mergedWith(mail.open(mail.event(part, 1))!!.data)
        }
        assertEquals(b, restored.mergedWith(a))
    }

    @Test fun privateLinksAreSealedAndBoundToTheirPartAndGroup() {
        val part = PodcastMail.parts("phone", followed).single()
        val event = mail.event(part, 100)
        assertEquals(part, mail.open(event))
        assertFalse(event.toJson().toString().contains(show.browseId))
        assertFalse(event.toJson().toString().contains(show.title))
        assertNull(PodcastMail(ConnectGroup.generate().secret).open(event))
        assertNull(mail.open(event.copy(tags = mail.event(part.copy(device = "other"), 101).tags)))
        assertNull(mail.open(event.copy(content = "bad")))
        assertNull(mail.open(event.copy(kind = 1)))
        assertNull(mail.open(event.copy(content = "x".repeat(65000))))
    }

    // One row or date that doesn't check out is left out; the rest of its part still merges.
    @Test fun aPartKeepsWhatChecksOutAndLeavesOutTheRest() {
        val far = System.currentTimeMillis() + 2 * 24 * 60 * 60_000L
        val other = played.copy(episode = episode.copy(videoId = "other"))
        val odd = followed.copy(
            followedAt = followed.followedAt + ("unknown" to 1L),
            progress = listOf(played, other.copy(positionMs = -1), played.copy(episode = episode.copy(videoId = "later"), updatedAt = far)),
        )
        val opened = mail.open(mail.event(PodcastPart("phone", 0, odd), 102))!!.data
        assertEquals(followed.copy(progress = listOf(played)), opened)
        // Followed on a clock running fast: kept without its date, a removal from there (as far
        // ahead, so left out too) could never take it off again.
        val ahead = followed.copy(followedAt = followed.followedAt.mapValues { far })
        assertEquals(PodcastBackup(), mail.open(mail.event(PodcastPart("phone", 1, ahead), 103))!!.data)
    }

    // Peers' rows up to a day ahead are newer than one saved here now: it isn't pushed out.
    @Test fun theRowJustSavedStaysWhenEveryOtherIsNewer() {
        val ahead = (1..Podcasts.MAX_PROGRESS).map { played.copy(episode = episode.copy(videoId = "ahead$it"), updatedAt = 1_000L + it) }
        val saved = played.copy(updatedAt = 500)
        val kept = PodcastBackup.retainedProgress(ahead + saved, keep = saved.episode.videoId)
        assertEquals(Podcasts.MAX_PROGRESS, kept.size)
        assertTrue(saved in kept)
        assertFalse(saved in PodcastBackup.retainedProgress(ahead + saved))
    }

    // A part past the end of the list (it shrank, maybe before a restart) may hold a removed
    // private feed: it's replaced with an empty one, even dated so far ahead it wouldn't check out.
    @Test fun partsPastTheEndAreEmptiedEvenAfterARestart() = runBlocking {
        val sent = Channel<PodcastPart>(Channel.UNLIMITED)
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(1)
            override val events = MutableSharedFlow<NostrEvent>(replay = 1)
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent) = sent.trySend(checkNotNull(mail.open(event))).isSuccess
        }
        // Stored before the restart: a second part, with the show since removed.
        val far = System.currentTimeMillis() + 2 * 24 * 60 * 60_000L
        pool.events.emit(mail.event(PodcastPart("phone", SHOWS, PodcastBackup().subscription(show, true, far)), NOW + 50))
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { PodcastBackup(progress = listOf(played)) }, {}, interval = 1, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                val got = listOf(sent.receive(), sent.receive()).sortedBy { it.index }
                assertEquals(listOf(PodcastPart("phone", SHOWS, PodcastBackup()), PodcastPart("phone", PROGRESS, PodcastBackup(progress = listOf(played)))), got)
            }
        } finally {
            sync.stop()
        }
    }

    @Test fun longRowsSplitWithoutSharingInterestsOrQueuedEpisodes() {
        val shows = (1..81).map { PodcastShow("MPSP$it", "長".repeat(850)) }
        val queued = Podcasts.Progress(episode.copy(videoId = "queued"), 0, 0, 999)
        val data = PodcastBackup(shows, listOf(queued, played), mapOf("News" to 9))
        val parts = PodcastMail.parts("device", data)
        assertTrue(parts.size > 4)
        assertEquals(parts.size, parts.map { it.index }.toSet().size)
        assertEquals(shows.toSet(), parts.flatMap { it.data.shows }.toSet())
        assertEquals(listOf(played), parts.flatMap { it.data.progress })
        assertTrue(parts.all { it.data.topics.isEmpty() && mail.event(it, 1).content.length < 64000 })
    }

    @Test fun aFullQueueCannotDisplaceHistoryOrReplaceAnExplicitReset() {
        val reset = played.copy(positionMs = 0, durationMs = 0, finished = false, markedUnplayed = true)
        val queued = (0..PodcastFeeds.MAX_EPISODES).map {
            Podcasts.Progress(episode.copy(videoId = "queued$it"), 0, 0, 200L + it)
        } + Podcasts.Progress(episode, 0, 0, 3000)
        val saved = PodcastBackup(progress = listOf(reset))
        val merged = saved.mergedWith(PodcastBackup(progress = queued))
        assertEquals(PodcastFeeds.MAX_EPISODES + 1, merged.progress.size)
        assertEquals(reset, merged.progress.single { it.hasProgress })
        assertFalse(merged.progress.any { it.episode.videoId == "queued0" })
        assertEquals(saved, PodcastMail.parts("phone", merged).single().data)
    }

    @Test fun regularProgressUpdatesDoNotPostponeTheDailySubscriptionRefresh() = runBlocking {
        val sent = Channel<PodcastPart>(Channel.UNLIMITED)
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(1)
            override val events = MutableSharedFlow<NostrEvent>()
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent) = sent.trySend(checkNotNull(mail.open(event))).isSuccess
        }
        val revision = MutableStateFlow(0L)
        var elapsed = 0L
        var local = followed.copy(progress = listOf(played))
        val sync = PodcastSync(mail, "phone", pool, revision, { local }, {}, interval = 1, pace = 0, elapsedMs = { elapsed })
        sync.start(this)
        try {
            withTimeout(5000) {
                assertEquals(followed, sent.receive().data)
                assertEquals(listOf(played), sent.receive().data.progress)
                elapsed = 12 * 60 * 60_000L
                val rewind = played.copy(updatedAt = 120, positionMs = 10_000, finished = false)
                local = followed.copy(progress = listOf(rewind))
                revision.value++
                assertEquals(listOf(rewind), sent.receive().data.progress)
                elapsed *= 2
                local = followed.copy(progress = listOf(played.copy(updatedAt = 130)))
                revision.value++
                assertEquals(followed, sent.receive().data)
                assertEquals(local.progress, sent.receive().data.progress)
            }
        } finally {
            sync.stop()
        }
    }

    @Test fun twoPhonesConvergeAfterAnOfflineRemovalAndRewind() = runBlocking {
        val secret = ConnectGroup.generate().secret
        val relay = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 16)
        class Phone(id: String, initial: PodcastBackup) : RoomTransport {
            val library = MutableStateFlow(initial)
            val revision = MutableStateFlow(0L)
            override val connected = MutableStateFlow(1)
            override val events = relay
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent) = connected.value > 0 && relay.tryEmit(event)
            val sync = PodcastSync(
                PodcastMail(secret), id, this, revision, { library.value },
                { library.value = library.value.mergedWith(it) }, interval = 5, pace = 0,
            )
        }

        val original = followed.copy(progress = listOf(played))
        val a = Phone("a", original)
        var b = Phone("b", PodcastBackup())
        a.sync.start(this)
        b.sync.start(this)
        try {
            withTimeout(5000) {
                b.library.first { it == original }
                b.sync.stop()
                val rewind = played.copy(positionMs = 12_000, updatedAt = 120, finished = false)
                val edited = original.subscription(show, false, 121).copy(progress = listOf(rewind))
                // A cold start after offline edits has no outstanding change notification.
                b = Phone("b", edited)
                b.sync.start(this@runBlocking)
                a.library.first { it == edited }
                val refollowed = edited.subscription(show, true, 122)
                a.library.value = refollowed
                a.revision.value++
                b.library.first { it == refollowed }
                assertEquals(a.library.value, b.library.value)
            }
        } finally {
            a.sync.stop()
            b.sync.stop()
        }
    }

    // The pool sends only to relays open at the time and passes each event on once: a relay
    // that connects later gets every part again, and after a drop, a part past the end is emptied.
    @Test fun aRelayConnectingLaterGetsEveryPartAndADropDoesntForgetOldParts() = runBlocking {
        val sent = Channel<PodcastPart>(Channel.UNLIMITED)
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(1)
            override val events = MutableSharedFlow<NostrEvent>()
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent) = sent.trySend(checkNotNull(mail.open(event))).isSuccess
        }
        var local = followed.copy(progress = listOf(played))
        val revision = MutableStateFlow(0L)
        val sync = PodcastSync(mail, "phone", pool, revision, { local }, {}, interval = 1, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                assertEquals(listOf(followed, PodcastBackup(progress = listOf(played))), listOf(sent.receive().data, sent.receive().data))
                pool.connected.value = 2
                assertEquals(listOf(followed, PodcastBackup(progress = listOf(played))), listOf(sent.receive().data, sent.receive().data))
                pool.connected.value = 0
                // Seen as a drop (not folded into the next count), as a real one is.
                delay(50)
                local = followed
                revision.value++
                pool.connected.value = 1
                assertEquals(listOf(PodcastPart("phone", SHOWS, followed), PodcastPart("phone", PROGRESS, PodcastBackup())), listOf(sent.receive(), sent.receive()))
                delay(50)
                assertTrue(sent.tryReceive().isFailure)
            }
        } finally {
            sync.stop()
        }
    }

    @Test fun onlyTheNewRelayReceivesUnchangedPartsAndEmptyPartsNeverRemoveShows() = runBlocking {
        val sent = Channel<List<String>>(Channel.UNLIMITED)
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(1)
            override val events = MutableSharedFlow<NostrEvent>()
            override fun reachable() = listOf("first", "second").take(connected.value)
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent) = sent.trySend(reachable()).isSuccess
            override fun publish(event: NostrEvent, relays: Collection<String>) = sent.trySend(relays.toList()).isSuccess
        }
        val received = Channel<PodcastBackup>(Channel.UNLIMITED)
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { followed },
            { received.trySend(it) }, interval = 1, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                assertEquals(listOf("first"), sent.receive())
                pool.connected.value = 2
                assertEquals(listOf("second"), sent.receive())
                pool.events.emit(mail.event(PodcastPart("other", 0, PodcastBackup()), NOW + 11))
                pool.events.emit(mail.event(PodcastPart("other", 0, followed), NOW + 12))
                assertEquals(followed, received.receive())
            }
        } finally {
            sync.stop()
        }
    }

    // A relay holding another copy than the one sent (from before a restart) gets it again.
    @Test fun anotherCopyReplayedIsSentAgain() = runBlocking {
        val sent = Channel<PodcastPart>(Channel.UNLIMITED)
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(1)
            override val events = MutableSharedFlow<NostrEvent>()
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent) = sent.trySend(checkNotNull(mail.open(event))).isSuccess
        }
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { followed }, {}, interval = 1, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                assertEquals(followed, sent.receive().data)
                pool.events.emit(mail.event(PodcastPart("phone", SHOWS, PodcastBackup()), NOW + 10))
                assertEquals(followed, sent.receive().data)
                // The copy sent, replayed, changes nothing.
                pool.events.emit(mail.event(PodcastPart("phone", SHOWS, followed), NOW + 11))
                delay(50)
                assertTrue(sent.tryReceive().isFailure)
            }
        } finally {
            sync.stop()
        }
    }

    // Positions saved as an episode plays (every 15 s) are shared now and then, not each time.
    @Test fun positionsSavedWhilePlayingAreSharedNowAndThen() = runBlocking {
        val sent = Channel<PodcastPart>(Channel.UNLIMITED)
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(1)
            override val events = MutableSharedFlow<NostrEvent>()
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent) = sent.trySend(checkNotNull(mail.open(event))).isSuccess
        }
        val revision = MutableStateFlow(0L)
        val playing = MutableStateFlow(0L)
        var local = followed
        val sync = PodcastSync(mail, "phone", pool, revision, { local }, {}, interval = 1, pace = 0, playing = playing, playingInterval = 2_000)
        sync.start(this)
        try {
            withTimeout(5000) {
                assertEquals(followed, sent.receive().data)
                local = followed.copy(progress = listOf(played))
                playing.value++
                delay(100)
                assertTrue(sent.tryReceive().isFailure)
                assertEquals(listOf(played), sent.receive().data.progress)
                // Stopped: shared at once.
                local = followed.copy(progress = listOf(played.copy(updatedAt = 300)))
                revision.value++
                assertEquals(local.progress, withTimeout(200) { sent.receive() }.data.progress)
            }
        } finally {
            sync.stop()
        }
    }

    @Test fun offlineChangesRetryAndIncomingEventsStopWithSession() = runBlocking {
        val sent = Channel<NostrEvent>(Channel.UNLIMITED)
        val received = Channel<PodcastBackup>(Channel.UNLIMITED)
        val pool = object : RoomTransport {
            override val connected = MutableStateFlow(0)
            override val events = MutableSharedFlow<NostrEvent>()
            var attempts = 0
            override fun start() {}
            override fun close() {}
            override fun publish(event: NostrEvent) = ++attempts > 1 && sent.trySend(event).isSuccess
        }
        val revision = MutableStateFlow(0L)
        var local = followed
        val sync = PodcastSync(mail, "a", pool, revision, { local }, { received.trySend(it) }, interval = 10, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                local = followed.subscription(show, false, 200)
                revision.value++
                pool.connected.value = 1
                val own = sent.receive()
                assertEquals(2, pool.attempts)
                assertEquals(local, mail.open(own)!!.data)
                pool.events.emit(own)
                val remote = mail.event(PodcastPart("b", 0, followed), NOW + 10)
                pool.events.emit(remote)
                assertEquals(followed, received.receive())
                local = followed.subscription(show, true, 201)
                revision.value++
                assertEquals(local, mail.open(sent.receive())!!.data)
                // The unfollow's own part has nothing left in it.
                assertEquals(PodcastBackup(), mail.open(sent.receive())!!.data)
            }
        } finally {
            sync.stop()
        }
        assertTrue(received.tryReceive().isFailure)
        assertTrue(sent.tryReceive().isFailure)
    }

    private inner class PairOfRelays : RoomTransport {
        val sent = Channel<Pair<String, Int>>(Channel.UNLIMITED)
        var pauseSecond = false
        var paused = false
        override val connected = MutableStateFlow(1)
        override val events = MutableSharedFlow<NostrEvent>()
        override val receipts = MutableSharedFlow<RelayReceipt>(extraBufferCapacity = 8)
        override fun hearing() = listOf("a", "b").take(connected.value)
        override fun reachable() = hearing().filterNot { it == "b" && paused }
        override fun start() {}
        override fun close() {}
        override fun publish(event: NostrEvent): Boolean = error("Unexpected broadcast")
        override fun publish(event: NostrEvent, relays: Collection<String>): Boolean {
            val url = relays.single()
            val index = checkNotNull(mail.open(event)).index
            val refusal = if (pauseSecond && url == "b" && index == PROGRESS) {
                pauseSecond = false
                paused = true
                Refusal.RateLimited
            } else null
            sent.trySend(url to index)
            return receipts.tryEmit(RelayReceipt(url, event.id, refusal))
        }
    }

    @Test fun rateLimitedRelayContinuesWithTheFirstMissingPart() = runBlocking {
        val pool = PairOfRelays().apply { connected.value = 2; pauseSecond = true }
        val revision = MutableStateFlow(0L)
        val sync = PodcastSync(mail, "phone", pool, revision, { followed.copy(progress = listOf(played)) },
            {}, interval = 5, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                val first = List(4) { pool.sent.receive() }
                assertEquals(listOf(SHOWS, PROGRESS), first.filter { it.first == "a" }.map { it.second })
                assertEquals(listOf(SHOWS, PROGRESS), first.filter { it.first == "b" }.map { it.second })
                delay(30)
                pool.paused = false
                revision.value++
                assertEquals("b" to PROGRESS, pool.sent.receive())
            }
        } finally {
            sync.stop()
        }
    }

    @Test fun staleReplayAndNewConnectionInOnePassRepairBothRelays() = runBlocking {
        val pool = PairOfRelays()
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { followed }, {}, interval = 100, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                assertEquals("a" to SHOWS, pool.sent.receive())
                // Accepted there first: a relay never sends an older copy than the one it just took.
                delay(20)
                pool.connected.value = 2
                pool.events.emit(mail.event(PodcastPart("phone", SHOWS, PodcastBackup()), NOW + 10))
                assertEquals(setOf("a" to SHOWS, "b" to SHOWS), List(2) { pool.sent.receive() }.toSet())
            }
        } finally {
            sync.stop()
        }
    }

    /** Relays that say what they do on their connections, as the app's pool does. */
    private inner class Relays(vararg urls: String, val answer: (String, Int) -> Refusal? = { _, _ -> null }) : RoomTransport {
        val open = urls.toMutableList()
        val sent = Channel<Triple<String, Int, PodcastBackup>>(Channel.UNLIMITED)
        val silent = mutableSetOf<String>()
        override val connected = MutableStateFlow(0)
        override val events = MutableSharedFlow<NostrEvent>(extraBufferCapacity = 64)
        override val links = MutableSharedFlow<RelayLink>(extraBufferCapacity = 64)
        override val receipts = MutableSharedFlow<RelayReceipt>(extraBufferCapacity = 64)
        override fun hearing() = open.take(connected.value)
        override fun reachable() = hearing()
        override fun start() {}
        override fun close() {}
        override fun publish(event: NostrEvent): Boolean = error("Unexpected broadcast")
        override fun publish(event: NostrEvent, relays: Collection<String>): Boolean {
            val url = relays.single()
            val part = checkNotNull(mail.open(event))
            sent.trySend(Triple(url, part.index, part.data))
            if (url !in silent) receipts.tryEmit(RelayReceipt(url, event.id, answer(url, part.index)))
            return true
        }
        suspend fun connect(vararg holds: Pair<String, PodcastPart>) {
            connected.value = open.size
            for (url in open) {
                links.emit(RelayLink.Opened(url))
                holds.filter { it.first == url }.forEach { links.emit(RelayLink.Stored(url, mail.event(it.second, NOW + 50))) }
                links.emit(RelayLink.CaughtUp(url))
            }
        }
        suspend fun quiet(ms: Long = 60) {
            delay(ms)
            assertTrue(sent.tryReceive().isFailure)
        }
    }

    @Test fun refusedAndUnansweredPartsBackOffWithoutBlockingLaterParts() = runBlocking {
        for (kind in listOf("silent", "invalid")) {
            var clock = 0L
            val revision = MutableStateFlow(0L)
            val pool = Relays(kind) { _, index -> if (index == SHOWS) Refusal.Invalid else null }
            if (kind == "silent") pool.silent += kind
            val sync = PodcastSync(mail, "phone", pool, revision, { followed.copy(progress = listOf(played)) }, {},
                interval = 5, pace = 0, elapsedMs = { clock }, receiptTimeoutMs = 30)
            sync.start(this)
            try {
                withTimeout(5000) {
                    pool.connect()
                    assertEquals(listOf(SHOWS, PROGRESS), List(2) { pool.sent.receive().second })
                    val again = if (kind == "silent") listOf(SHOWS, PROGRESS) else listOf(SHOWS)
                    // 30 seconds, then a minute.
                    for (due in listOf(30_000L, 90_000L)) {
                        delay(100)
                        clock = due - 1
                        revision.value++
                        pool.quiet()
                        clock = due
                        revision.value++
                        assertEquals(again, List(again.size) { pool.sent.receive().second })
                    }
                }
            } finally {
                sync.stop()
            }
        }
    }

    // One relay that never answers takes its full wait for every part; the others don't wait with it.
    @Test fun aSilentRelayDoesNotSlowTheOthers() = runBlocking {
        val shows = PodcastBackup((1..400).map { PodcastShow("MPSP$it", "Show $it") })
        val parts = PodcastMail.parts("phone", shows).map { it.index }
        assertTrue(parts.size > 1)
        val pool = Relays("silent", "well").apply { silent += "silent" }
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { shows }, {},
            interval = 5, pace = 0, receiptTimeoutMs = 60_000)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                val got = List(parts.size + 1) { pool.sent.receive() }
                assertEquals(parts, got.filter { it.first == "well" }.map { it.second })
                assertEquals(1, got.count { it.first == "silent" })
            }
        } finally {
            sync.stop()
        }
    }

    // A connection lost mid-send mustn't keep the part from the relay once it's back; a refusal stands.
    @Test fun aNewConnectionTriesUnansweredPartsAtOnceButNotRefusedOnes() = runBlocking {
        val pool = Relays("lost", "refuses") { url, _ -> if (url == "refuses") Refusal.Invalid else null }.apply { silent += "lost" }
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { followed }, {},
            interval = 5, pace = 0, elapsedMs = { 0L }, receiptTimeoutMs = 30)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                assertEquals(setOf("lost", "refuses"), List(2) { pool.sent.receive().first }.toSet())
                pool.quiet(100)
                pool.silent.clear()
                for (url in pool.open) pool.links.emit(RelayLink.Closed(url))
                pool.connect()
                assertEquals("lost", pool.sent.receive().first)
                pool.quiet()
            }
        } finally {
            sync.stop()
        }
    }

    // Refused until logged in, then taken and echoed: nothing waits to be tried again, and a
    // position saved while playing still goes at its own pace.
    @Test fun aPartTakenAfterAllIsNotTriedAgain() = runBlocking {
        var clock = 0L
        var library = followed
        val playing = MutableStateFlow(0L)
        val pool = Relays("a") { _, _ -> Refusal.AuthRequired }
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library }, {}, interval = 5, pace = 0,
            playing = playing, playingInterval = 60_000, elapsedMs = { clock })
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                pool.sent.receive()
                pool.links.emit(RelayLink.Stored("a", mail.event(PodcastPart("phone", SHOWS, followed), PodcastSync.nowSeconds() + 30)))
                delay(30)
                clock = 31_000
                playing.value++
                delay(30)
                library = followed.copy(progress = listOf(played))
                playing.value++
                pool.quiet(150)
            }
        } finally {
            sync.stop()
        }
    }

    // The library here was lost: what a relay sends back is merged before anything goes to it.
    @Test fun aLostLibraryComesBackBeforeItsPartsAreReplaced() = runBlocking {
        val library = MutableStateFlow(PodcastBackup())
        val whole = followed.copy(progress = listOf(played))
        val parts = PodcastMail.parts("phone", whole)
        val pool = Relays("a", "b")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library.value },
            { Thread.sleep(20); library.value = library.value.mergedWith(it) }, interval = 5, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect("a" to parts[0], "a" to parts[1])
                assertEquals(parts.map { Triple("b", it.index, it.data) }.toSet(), List(2) { pool.sent.receive() }.toSet())
                pool.quiet()
                assertEquals(whole, library.value)
            }
        } finally {
            sync.stop()
        }
    }

    // Unfollowed on the other phone: this one's own part held the show, and its address, too.
    @Test fun aShowUnfollowedElsewhereGoesFromThisDevicesPartsToo() = runBlocking {
        val library = MutableStateFlow(followed)
        val pool = Relays("a")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library.value },
            { library.value = library.value.mergedWith(it) }, interval = 5, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                assertEquals(followed, pool.sent.receive().third)
                val left = followed.subscription(show, false, 500)
                pool.links.emit(RelayLink.Stored("a", mail.event(PodcastPart("other", 0, left), NOW + 60)))
                assertEquals(left, pool.sent.receive().third)
                assertEquals(SHOWS to PodcastBackup(), pool.sent.receive().let { it.second to it.third })
                pool.quiet()
            }
        } finally {
            sync.stop()
        }
    }

    // Played here but never followed: its episode holds the private address all the same.
    @Test fun anEpisodeOfAFeedUnfollowedElsewhereGoesFromThisDevicesPartsToo() = runBlocking {
        val fromFeed = played.copy(episode = PodcastEpisode(PodcastFeeds.episodeId("https://example.org/a.mp3"), "Paid", show.title, showBrowseId = show.browseId))
        val library = MutableStateFlow(PodcastBackup(progress = listOf(fromFeed)))
        val pool = Relays("a")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library.value },
            { library.value = library.value.mergedWith(it) }, interval = 5, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                assertEquals(listOf(fromFeed), pool.sent.receive().third.progress)
                val left = followed.subscription(show, false, 500)
                pool.links.emit(RelayLink.Stored("a", mail.event(PodcastPart("other", 0, left), NOW + 60)))
                assertEquals(emptyList<Podcasts.Progress>(), pool.sent.receive().third.progress)
            }
        } finally {
            sync.stop()
        }
    }

    // The library here was lost, and a relay takes its time: nothing goes over the parts it has yet
    // to send back, whatever came first or was followed here meanwhile.
    @Test fun aSlowRelaysPartsAreNotReplacedByALostLibrary() = runBlocking {
        val library = MutableStateFlow(PodcastBackup())
        val changes = MutableStateFlow(0L)
        val whole = followed.copy(progress = listOf(played))
        val parts = PodcastMail.parts("phone", whole)
        val held = mutableSetOf<String>()
        val pool = Relays("slow")
        val sync = PodcastSync(mail, "phone", pool, changes, { library.value },
            { library.value = library.value.mergedWith(it) }, interval = 5, pace = 0, replayWaitMs = 20, heldAt = { it in held })
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connected.value = 1
                pool.links.emit(RelayLink.Opened("slow"))
                pool.links.emit(RelayLink.Stored("slow", mail.event(parts[0], NOW + 50)))
                held += "slow"
                pool.quiet(100)
                changes.value++
                pool.quiet(60)
                pool.links.emit(RelayLink.Stored("slow", mail.event(parts[1], NOW + 50)))
                pool.links.emit(RelayLink.CaughtUp("slow"))
                pool.quiet(100)
                assertEquals(whole, library.value)
            }
        } finally {
            sync.stop()
        }
    }

    // Another device's copy of the lost library came first: this one's own then changes nothing,
    // but the empty parts made for an earlier relay mustn't go out.
    @Test fun aLibraryBackFromAnotherDevicesPartsKeepsThisOnesToo() = runBlocking {
        val library = MutableStateFlow(PodcastBackup())
        val whole = followed.copy(progress = listOf(played))
        val pool = Relays("empty", "slow")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library.value },
            { library.value = library.value.mergedWith(it) }, interval = 5, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connected.value = 2
                pool.links.emit(RelayLink.Opened("empty"))
                pool.links.emit(RelayLink.Opened("slow"))
                pool.links.emit(RelayLink.CaughtUp("empty"))
                pool.quiet(60)
                for (device in listOf("tablet", "phone")) PodcastMail.parts(device, whole).forEach {
                    pool.links.emit(RelayLink.Stored("slow", mail.event(it, NOW + 50)))
                }
                pool.links.emit(RelayLink.CaughtUp("slow"))
                val sent = List(2) { pool.sent.receive() }
                assertEquals(setOf("empty" to SHOWS, "empty" to PROGRESS), sent.map { it.first to it.second }.toSet())
                pool.quiet(100)
                assertEquals(whole, library.value)
            }
        } finally {
            sync.stop()
        }
    }

    // The same, sent by the other device itself through a relay that was done already. A topic
    // picked here meanwhile isn't shared, and makes it no less lost.
    @Test fun aLibraryBackFromAnotherDeviceItselfKeepsThisOnesPartsToo() = runBlocking {
        val library = MutableStateFlow(PodcastBackup(topics = mapOf("News" to 1)))
        val whole = followed.copy(progress = listOf(played))
        val pool = Relays("empty", "slow")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library.value },
            { library.value = library.value.mergedWith(it) }, interval = 5, pace = 0, replayWaitMs = 20, heldAt = { it == "slow" })
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connected.value = 2
                pool.links.emit(RelayLink.Opened("empty"))
                pool.links.emit(RelayLink.Opened("slow"))
                pool.links.emit(RelayLink.CaughtUp("empty"))
                pool.quiet(60)
                PodcastMail.parts("tablet", whole).forEach { pool.links.emit(RelayLink.Stored("empty", mail.event(it, NOW + 50))) }
                delay(60)
                PodcastMail.parts("phone", whole).forEach { pool.links.emit(RelayLink.Stored("slow", mail.event(it, NOW + 50))) }
                delay(60)
                pool.links.emit(RelayLink.CaughtUp("slow"))
                delay(150)
                val sent = generateSequence { pool.sent.tryReceive().getOrNull() }.toList()
                // The slow one keeps the parts it has; the other ends up with the same.
                assertTrue(sent.none { it.first == "slow" })
                assertEquals(PodcastMail.parts("phone", whole).associate { it.index to it.data }, sent.associate { it.second to it.third })
            }
        } finally {
            sync.stop()
        }
    }

    // Nothing of this device's is there to lose: one that never says it's done isn't waited for long,
    // nor again on each connection.
    @Test fun aRelayNeverDoneStillGetsWhatANewDeviceShares() = runBlocking {
        val library = MutableStateFlow(PodcastBackup())
        val changes = MutableStateFlow(0L)
        val held = mutableSetOf<String>()
        val pool = Relays("a")
        val sync = PodcastSync(mail, "phone", pool, changes, { library.value }, {}, interval = 5, pace = 0,
            replayWaitMs = 20, heldAt = { it in held })
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connected.value = 1
                pool.links.emit(RelayLink.Opened("a"))
                delay(60)
                library.value = followed
                changes.value++
                assertEquals(followed, pool.sent.receive().third)
                // Taken there, then a new connection.
                delay(60)
                held += "a"
                pool.links.emit(RelayLink.Opened("a"))
                assertEquals(followed, pool.sent.receive().third)
            }
        } finally {
            sync.stop()
        }
    }

    // A full history drops its oldest row for each new one: no reason to send every part again.
    @Test fun aRowPushedOutOfAFullHistoryIsNoUnfollow() = runBlocking {
        val library = MutableStateFlow(followed.copy(progress = listOf(played)))
        val pool = Relays("a")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library.value },
            { library.value = library.value.copy(progress = it.progress) }, interval = 5, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                repeat(2) { pool.sent.receive() }
                val other = played.copy(episode = PodcastEpisode("newer", "Newer", show.title), updatedAt = 200)
                pool.links.emit(RelayLink.Stored("a", mail.event(PodcastPart("other", 0, PodcastBackup(progress = listOf(other))), NOW + 60)))
                pool.quiet(100)
                assertEquals(listOf(other), library.value.progress)
            }
        } finally {
            sync.stop()
        }
    }

    @Test fun aDuplicateIsAPartTheRelayHas() = runBlocking {
        val pool = Relays("a") { _, _ -> Refusal.Duplicate }
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { followed }, {}, interval = 5, pace = 0, elapsedMs = { System.nanoTime() / 1_000 })
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                pool.sent.receive()
                pool.quiet(150)
            }
        } finally {
            sync.stop()
        }
    }

    // A feed's address may be private: unfollowed, it goes from the episodes shared too.
    @Test fun episodesOfAnUnfollowedFeedAreNotShared() {
        val fromFeed = played.copy(episode = PodcastEpisode(PodcastFeeds.episodeId("https://example.org/a.mp3"), "Paid", show.title, showBrowseId = show.browseId))
        val library = followed.copy(progress = listOf(played, fromFeed))
        assertEquals(2, PodcastMail.parts("phone", library).sumOf { it.data.progress.size })
        val left = library.subscription(show, false, 200)
        assertEquals(listOf(played), PodcastMail.parts("phone", left).flatMap { it.data.progress })
        assertFalse(PodcastMail.parts("phone", left).toString().contains(show.browseId))
    }

    // Reconnecting, or starting the app, sends a relay only what it doesn't hold.
    @Test fun whatARelayReplaysIsNotSentToItAgain() = runBlocking {
        val library = followed.copy(progress = listOf(played))
        val parts = PodcastMail.parts("phone", library)
        val pool = Relays("full", "old", "none")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library }, {}, interval = 5, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect("full" to parts[0], "full" to parts[1],
                    "old" to parts[0], "old" to PodcastPart("phone", PROGRESS, PodcastBackup(progress = listOf(played.copy(updatedAt = 1)))))
                assertEquals(setOf("old" to PROGRESS, "none" to SHOWS, "none" to PROGRESS), List(3) { pool.sent.receive().let { it.first to it.second } }.toSet())
                pool.quiet()
            }
        } finally {
            sync.stop()
        }
    }

    // The library is read after the opening: until then it looks empty, and mustn't empty the relays.
    @Test fun nothingIsSentOrMergedBeforeTheLibraryIsRead() = runBlocking {
        val library = followed.copy(progress = listOf(played))
        val from = PodcastBackup().subscription(PodcastShow("MPSPother", "Another"), true, 70)
        val read = kotlinx.coroutines.CompletableDeferred<Unit>()
        val merged = Channel<PodcastBackup>(Channel.UNLIMITED)
        val pool = Relays("a")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { if (read.isCompleted) library else PodcastBackup() },
            { merged.trySend(it) }, interval = 5, pace = 0, ready = { read.await() })
        sync.start(this)
        try {
            withTimeout(5000) {
                PodcastMail.parts("phone", library).let { pool.connect("a" to it[0], "a" to it[1]) }
                // From two relays, read once; the pool's own events, where one can be lost, aren't needed.
                val event = mail.event(PodcastPart("other", 0, from), NOW + 60)
                repeat(2) { pool.links.emit(RelayLink.Stored("a", event)) }
                pool.quiet()
                assertTrue(merged.tryReceive().isFailure)
                read.complete(Unit)
                // What came meanwhile is merged then, and the parts held already are left alone. This
                // device's own come too: a library that was lost is back with them.
                val parts = PodcastMail.parts("phone", library).map { it.data }
                assertEquals(parts + from, List(3) { merged.receive() })
                pool.quiet()
            }
        } finally {
            sync.stop()
        }
    }

    // A minute of listening sends the episode playing, not the forty kept with it.
    @Test fun aPositionWhilePlayingGoesInASmallPartOfItsOwn() = runBlocking {
        val history = (1..40).map { played.copy(episode = episode.copy(videoId = "e$it"), updatedAt = it.toLong()) }
        var library = PodcastBackup(progress = history)
        val playing = MutableStateFlow(0L)
        val revision = MutableStateFlow(0L)
        val pool = Relays("a")
        val sync = PodcastSync(mail, "phone", pool, revision, { library }, {}, interval = 5, pace = 0, playing = playing, playingInterval = 20)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                assertEquals(40, pool.sent.receive().third.progress.size)
                val now = history[7].copy(positionMs = 56_000, updatedAt = 900)
                library = PodcastBackup(progress = history.map { if (it.episode == now.episode) now else it })
                playing.value++
                assertEquals(Triple("a", PodcastSync.RECENT, PodcastBackup(progress = listOf(now))), pool.sent.receive())
                pool.quiet()
                // An episode taken out of the list: the parts are made again, and the small one emptied.
                library = PodcastBackup(progress = library.progress.drop(1))
                revision.value++
                assertEquals(PROGRESS to 39, pool.sent.receive().let { it.second to it.third.progress.size })
                assertEquals(PodcastSync.RECENT to PodcastBackup(), pool.sent.receive().let { it.second to it.third })
                pool.quiet()
            }
        } finally {
            sync.stop()
        }
    }

    @Test fun aMeteredNetworkSharesPlayingPositionsLessOften() = runBlocking {
        var library = followed
        val playing = MutableStateFlow(0L)
        val pool = Relays("a")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library }, {}, interval = 5, pace = 0,
            playing = playing, playingInterval = 10, meteredInterval = 400, metered = { true })
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                pool.sent.receive()
                delay(20)
                library = followed.copy(progress = listOf(played))
                playing.value++
                pool.quiet(150)
                assertEquals(listOf(played), pool.sent.receive().third.progress)
            }
        } finally {
            sync.stop()
        }
    }

    private fun row(n: Int, at: Long = n.toLong()) =
        played.copy(episode = PodcastEpisode("episode$n", "An episode's title, as long as they are $n", show.title, thumbnailUrl = "https://example.org/${"x".repeat(400)}"), updatedAt = at)

    // A part's rows are its own whatever else is in the library: one change, one part or two.
    @Test fun aChangeTouchesOnlyItsOwnPart() {
        val full = PodcastBackup(shows = (1..60).map { PodcastShow("MPSP$it", "Show $it") }, progress = (1..300).map(::row))
        fun changed(a: PodcastBackup, b: PodcastBackup): Int {
            val before = PodcastMail.parts("phone", a).associate { it.index to it.data }
            val after = PodcastMail.parts("phone", b).associate { it.index to it.data }
            return (before.keys + after.keys).count { before[it] != after[it] }
        }
        val parts = PodcastMail.parts("phone", full)
        assertTrue("${parts.size}", parts.size in 10..60)
        assertTrue(parts.all { mail.event(it, 1).content.length < 24_000 })
        // The oldest goes as a new one starts. Each may bring its part over the size to split at.
        for (n in 301..340) assertTrue(changed(full, full.copy(progress = full.progress.drop(1) + row(n))) <= 4)
        // The first unfollow: that show's part, and the unfollows' own.
        assertTrue(changed(full, full.subscription(full.shows[30], false, 500)) <= 2)
        assertEquals(full.progress.toSet(), parts.flatMap { it.data.progress }.toSet())
    }

    // It's still sending: nothing of what it may hold goes to it, however long it takes.
    @Test fun aSlowRelayStillReplayingIsNotSentWhatItHolds() = runBlocking {
        val library = followed.copy(progress = listOf(played))
        val parts = PodcastMail.parts("phone", library)
        val pool = Relays("slow")
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { library }, {}, interval = 5, pace = 0, replayWaitMs = 60)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connected.value = 1
                pool.links.emit(RelayLink.Opened("slow"))
                // Play history, on the same subscription.
                repeat(12) {
                    pool.links.emit(RelayLink.Stored("slow", mail.event(PodcastPart("other", 1 + it, PodcastBackup()), NOW)))
                    pool.quiet(20)
                }
                parts.forEach { pool.links.emit(RelayLink.Stored("slow", mail.event(it, NOW))) }
                pool.links.emit(RelayLink.CaughtUp("slow"))
                pool.quiet(150)
            }
        } finally {
            sync.stop()
        }
    }

    @Test fun aPositionWhilePlayingGoesToAFewRelaysAndToAllAsItStops() = runBlocking {
        var library = PodcastBackup(progress = listOf(played))
        val playing = MutableStateFlow(0L)
        val revision = MutableStateFlow(0L)
        // "no" is ranked first and turns podcast parts away: it isn't one of the three.
        val pool = Relays("no", "a", "b", "c", "d", "e") { url, _ -> if (url == "no") Refusal.Invalid else null }
        val sync = PodcastSync(mail, "phone", pool, revision, { library }, {}, interval = 5, pace = 0, playing = playing, playingInterval = 20)
        sync.start(this)
        try {
            withTimeout(5000) {
                pool.connect()
                repeat(6) { pool.sent.receive() }
                for (at in 1..2) {
                    delay(30)
                    library = PodcastBackup(progress = listOf(played.copy(positionMs = 40_000L + at, updatedAt = 200L + at)))
                    playing.value++
                    assertEquals(setOf("a", "b", "c"), List(3) { pool.sent.receive().first }.toSet())
                    pool.quiet(80)
                }
                revision.value++
                assertEquals(setOf("no", "d", "e"), List(3) { pool.sent.receive().first }.toSet())
                pool.quiet()
            }
        } finally {
            sync.stop()
        }
    }

    private companion object {
        /** The one part of a small library's shows, and of its progress. */
        const val SHOWS = 1
        const val PROGRESS = (2 shl 18) or 1
        val NOW = PodcastSync.nowSeconds() - 10_000
    }
}
