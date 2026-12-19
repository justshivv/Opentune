package com.opentune.data.connect

import com.opentune.data.podcasts.PodcastBackup
import com.opentune.data.podcasts.PodcastEpisode
import com.opentune.data.podcasts.PodcastFeeds
import com.opentune.data.podcasts.PodcastShow
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.together.NostrEvent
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
        pool.events.emit(mail.event(PodcastPart("phone", 1, PodcastBackup().subscription(show, true, far)), 50))
        val sync = PodcastSync(mail, "phone", pool, MutableStateFlow(0L), { PodcastBackup(progress = listOf(played)) }, {}, interval = 1, pace = 0)
        sync.start(this)
        try {
            withTimeout(5000) {
                val got = listOf(sent.receive(), sent.receive()).sortedBy { it.index }
                assertEquals(listOf(PodcastPart("phone", 0, PodcastBackup(progress = listOf(played))), PodcastPart("phone", 1, PodcastBackup())), got)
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
        assertEquals(parts.indices.toList(), parts.map { it.index })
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
                assertEquals(listOf(PodcastPart("phone", 0, followed), PodcastPart("phone", 1, PodcastBackup())), listOf(sent.receive(), sent.receive()))
                delay(50)
                assertTrue(sent.tryReceive().isFailure)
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
                pool.events.emit(mail.event(PodcastPart("phone", 0, PodcastBackup()), 10))
                assertEquals(followed, sent.receive().data)
                // The copy sent, replayed, changes nothing.
                pool.events.emit(mail.event(PodcastPart("phone", 0, followed), 11))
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
                val remote = mail.event(PodcastPart("b", 0, followed), 10)
                pool.events.emit(remote)
                assertEquals(followed, received.receive())
                local = followed.subscription(show, true, 201)
                revision.value++
                assertEquals(local, mail.open(sent.receive())!!.data)
            }
        } finally {
            sync.stop()
        }
        assertTrue(received.tryReceive().isFailure)
        assertTrue(sent.tryReceive().isFailure)
    }
}
