package com.opentune.data.connect

import kotlin.math.roundToInt
import com.opentune.data.DebugLog as Log
import com.opentune.data.connect.ConnectMsg.Ack
import com.opentune.data.connect.ConnectMsg.Command
import com.opentune.data.connect.ConnectMsg.Leave
import com.opentune.data.connect.ConnectMsg.Ping
import com.opentune.data.connect.ConnectMsg.Pong
import com.opentune.data.connect.ConnectMsg.Presence
import com.opentune.data.connect.ConnectMsg.Settings
import com.opentune.data.connect.ConnectMsg.State
import com.opentune.data.connect.ConnectMsg.Transfer
import com.opentune.data.together.NostrEvent
import com.opentune.data.together.RoomTransport
import com.opentune.data.together.Schnorr
import com.opentune.data.together.toHex
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject

/** What Connect needs from this device's player. */
internal interface ConnectPlayer {
    /** What's loaded now, or null when nothing is. */
    fun snapshot(): Snapshot?
    fun play()
    fun pause()
    fun next()
    fun previous()
    fun seekTo(ms: Long)
    fun setVolume(v: Float)
    /** [smart]: smart shuffle, where this device can; plain shuffle otherwise. */
    fun setShuffle(on: Boolean, smart: Boolean = false)
    fun setAutoplay(on: Boolean)
    /** "off", "all" or "one". */
    fun setRepeat(mode: String)
    fun playTrack(t: CTrack)
    fun addToQueue(ts: List<CTrack>)
    /** [ts] right after the song playing, in their order. */
    fun playNext(ts: List<CTrack>)
    /**
     * Plays, or takes out, entry [at] of the queue this device last told
     * ([Snapshot.queue]) when it's still [id]; otherwise the first one that
     * is. False when there's none.
     */
    fun playQueued(at: Int, id: String): Boolean
    fun removeQueued(at: Int, id: String): Boolean
    /**
     * Moves entry [from] of the queue this device last told, when it's still [id] (else the first
     * that is), to place [to] in it. False when there's none. Older players don't move: false.
     */
    fun moveQueued(from: Int, to: Int, id: String): Boolean = false
    /** Loads [queue] from [index] at [pos] ms; false when none of it can play here. */
    fun load(queue: List<CTrack>, index: Int, pos: Long, playing: Boolean): Boolean
}

data class Snapshot(
    val track: CTrack?,
    /** Something only this device can play (its own files, a private server). */
    val private: Boolean,
    /** Moving: the clock other devices run on for this one. Not while it stalls to load. */
    val playing: Boolean,
    val pos: Long,
    /** What comes after [track]. */
    val queue: List<CTrack>,
    val volume: Float,
    val shuffle: Boolean,
    val repeat: String,
    val smart: Boolean = false,
    val canSmart: Boolean = false,
    /** Null where this device has no such thing. */
    val autoplay: Boolean? = null,
    /** How it sounds here, in this device's words; null when it can't say. */
    val quality: String? = null,
    /** Meant to play, stalled or not: starting to play is judged by this, so a stall ending isn't a start. */
    val wants: Boolean? = null,
)

/**
 * Meant to play, stalled to load or not: who has the music is judged by this,
 * and play/pause buttons for the device go by it. A device too old to say
 * ([State.wants] missing) is taken at its [State.playing].
 */
val State.meant: Boolean get() = wants ?: playing

/**
 * Another of the person's devices, as last heard. [receivedAt] is when, on
 * this device's clock, its [state] was true (the moment it was sent, as near
 * as the clocks' difference is known); [since] when it took the music (see
 * [State.since]), also on this device's clock.
 */
data class Device(
    val id: String,
    val name: String,
    val form: String,
    val lastSeen: Long,
    val state: State? = null,
    val receivedAt: Long = 0,
    val since: Long = 0,
    /** What its presence said of [Presence.doors]; null before one was heard (a state can come first). */
    val doors: Int? = null,
    /** What its presence said of [Presence.seen]. */
    val seen: Boolean = false,
) {
    /** Where its song is now, counting on from its last state while it moves. */
    fun positionAt(now: Long): Long = state?.let { if (it.playing) it.pos + (now - receivedAt).coerceAtLeast(0) else it.pos } ?: 0

    val hasSomething get() = state != null && (state.track != null || state.private)
}

data class ConnectView(
    val myId: String,
    val myName: String,
    val relays: Int = 0,
    /** The other devices here now. */
    val devices: List<Device> = emptyList(),
    /** The device whose playback the player shows: this one's id, another's, or null when nothing's loaded anywhere. */
    val activeId: String? = null,
    /** Commands sent and not yet answered, by id. */
    val pending: Set<String> = emptySet(),
) {
    /** The other device this one is showing and controlling, if any. */
    val controlling: Device? get() = activeId?.takeIf { it != myId }?.let { id -> devices.firstOrNull { it.id == id } }
}

/** How often things happen; shorter in tests. */
internal data class Timings(
    val presenceMs: Long = 30_000,
    val goneMs: Long = 75_000,
    /** How often the state goes out while a song plays and another device is there to hear it. */
    val stateMs: Long = 10_000,
    /** How long a queue left out of the state ([State.kept]) goes before it's sent again whole. */
    val queueMs: Long = 120_000,
    /** [stateMs] on a metered network (mobile data): a change still goes out at once. */
    val meteredStateMs: Long = 30_000,
    /** At least this long between presences sent because a relay was lost here. */
    val hearsMs: Long = 5_000,
    // Long enough for a watch reached through its phone's Bluetooth, whose answers can take seconds.
    val commandMs: Long = 10_000,
    val transferMs: Long = 15_000,
    /** Settings offered wait on a person deciding there, so much longer. */
    val settingsMs: Long = 60_000,
    val tickMs: Long = 1_000,
)

/**
 * One device's part in its group: says it's here, tells the others what it
 * plays, follows what they play, and passes commands and handovers between
 * them. Every device is equal; whichever plays is the one the others show.
 *
 * Runs on [scope] (the main thread in the app). Sealing and signing happen
 * on a background thread, in order.
 */
internal class ConnectSession(
    val group: ConnectGroup,
    val myId: String,
    private var myName: String,
    private val form: String,
    private val player: ConnectPlayer,
    private val transport: RoomTransport,
    private val view: MutableStateFlow<ConnectView>,
    /** A message for the person, as an English template and the device name for its {0}. */
    private val notice: (template: String, name: String) -> Unit,
    private val scope: CoroutineScope,
    private val timings: Timings = Timings(),
    private val clock: () -> Long = System::currentTimeMillis,
    /** Another device here moved to the group with this secret: this one follows. */
    private val moved: (secret: String) -> Unit = {},
    /**
     * Groups this device was in before: a device still there (it was off
     * when the groups were merged) is told where everyone went.
     */
    private val former: List<ConnectGroup> = emptyList(),
    /**
     * When this device last took the music, on its clock, as an earlier
     * session here left it ([tookAt]); 0 when there was none. Connect
     * starting over doesn't count as taking it.
     */
    private val took: Long = 0,
    /**
     * A remote-control key or text ([REMOTE_KEY] or [REMOTE_TEXT] with its word) sent to this
     * device: true when it was taken. Only a TV takes them; elsewhere they're refused.
     */
    private val remoteInput: (action: String, word: String) -> Boolean = { _, _ -> false },
    /**
     * Another device's settings offered to this one, with the name to show for it (empty when it
     * has none), for the person here to take or leave; answered later with [answer]. Null on a
     * device that takes none: each is answered "unsupported" at once.
     */
    private val settingsOffered: ((offer: Settings, name: String) -> Unit)? = null,
    /** On a metered network (mobile data) now: the state goes out less often (see [Timings.meteredStateMs]). */
    private val metered: () -> Boolean = { false },
    /**
     * The tag this device's transport listens under besides the group's ([newInbox], made for this
     * session; see [listenTags]); its presence tells the others. Null: none, everything under the group's tag.
     */
    private val inbox: String? = null,
    /** Whether this device found the group's secret in the account in the clear ([Presence.seen]). */
    private val secretSeen: () -> Boolean = { false },
    /** Groups known to be left because their secret got out (tags): said in presence, and never told where this one is. */
    private val left: () -> Collection<String> = { emptyList() },
    /** Left groups another device of this one named ([Presence.left]): kept, for this device to say and heed too. */
    private val heardLeft: (List<String>) -> Unit = {},
    /**
     * Whether [former]'s devices are to be told to come over as soon as this session may (pairing brings
     * the old group's devices along). Not before another device of this group is heard: that one may know
     * the old group was left because its secret got out, and then nothing goes there at all.
     */
    bring: Boolean = false,
) {
    /**
     * When another device of this group was first heard (0: not yet). Former groups are told anything only
     * once a device of this version was heard here (it names the groups it knows were left, an older one
     * says nothing of them), and [HEAR_ALL_MS] more for the rest of this version to say theirs. Where only
     * older devices answer, after [OLDER_ONLY_MS].
     */
    @Volatile private var clearedAt = 0L
    /** Whether a device of this version ([Presence.doors]) was heard here: it says which groups were left. */
    @Volatile private var informed = false
    /** Whether former groups may be told anything now (see [clearedAt]). */
    @Volatile private var mayTell = false
    @Volatile private var toBring = bring
    private val key = Schnorr.newPrivateKey()
    private val myPub = Schnorr.publicKey(key).toHex()
    /** What's to be sent, in its group, and to which relays (null: all of them). */
    private class Out(val msg: ConnectMsg, val group: ConnectGroup, val relays: List<String>?, val tags: List<String>)
    private val outbox = Channel<Out>(Channel.UNLIMITED)
    /** When each device left behind in a former group was last told to follow. */
    private val forwarded = HashMap<String, Long>()
    private val jobs = mutableListOf<Job>()
    private var seq = 0L
    private val devices = LinkedHashMap<String, Device>()

    // Relays deliver late, out of order and more than once. Each message is taken once; a report
    // or a presence only over an older one of its kind, and a command or handover for this device
    // only over older ones, so a late copy never undoes what came after it. An answer counts
    // whenever it comes: what followed it can't make it stale.
    private val seen = object : LinkedHashMap<String, Unit>(256, .75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Unit>?) = size > 2_000
    }
    private val lastSeq = HashMap<String, Long>()
    private val lastState = HashMap<String, Long>()
    private val lastPresence = HashMap<String, Long>()
    private val lastControl = HashMap<String, Long>()
    private val lastSettings = HashMap<String, Long>()
    /** The seq of each device's goodbye: anything it said before that is over. */
    private val leftAt = HashMap<String, Long>()

    /**
     * Each other device's clock against this one's ([Offset.offset] = theirs
     * minus mine), measured over the relays' round trip; the one from the
     * quickest trip is kept, as the most exact.
     */
    private class Offset(val offset: Long, val rtt: Long, val at: Long)
    private val offsets = HashMap<String, Offset>()
    private class Pinged(val at: Long, val unanswered: Int)
    private val pinged = HashMap<String, Pinged>()

    private var mine: Snapshot? = null
    private var mineAt = 0L
    private var lastStateSent = 0L
    private var lastPresenceSent = 0L
    /** The queue the last state that carried one carried, and when: the states after it can leave it out. */
    private var queueSent: List<CTrack>? = null
    private var queueSentAt = 0L
    /** The devices that take a state without its queue (see [Presence.lite]). */
    private val lite = HashSet<String>()
    /** The relays each device said it hears on, best for it first ([Presence.hears]); missing for one that didn't say. */
    private val hearsOf = HashMap<String, List<String>>()
    /** The inbox each device said it listens under too (see [tagsFor]). */
    private val inboxes = HashMap<String, String>()
    /**
     * Devices dropped after a silence, by id: their inbox and when. The states still go there a
     * while, as they went on following the group's tag before inboxes, until they say they're here.
     */
    private val droppedInboxes = HashMap<String, Pair<String, Long>>()
    /** Where [id] last said it hears (tests). */
    internal fun heardOn(id: String): List<String>? = hearsOf[id]
    /** The relays this device last said it hears on. */
    private var hearsSaid: List<String> = emptyList()
    /**
     * Each device's Up Next as it last said it whole: what a state leaving it out means. Kept
     * apart from what's on screen, which a guess (an entry taken out here) may have changed.
     */
    private val reported = HashMap<String, List<CTrack>>()
    /** When each device was last asked for its queue whole. */
    private val askedFull = HashMap<String, Long>()

    /** When this device took the music, for the next session here to carry on from. */
    val tookAt: Long get() = mineAt

    private class Pending(val to: String, val job: Job, val onAck: (Ack) -> Unit)
    private val pending = HashMap<String, Pending>()
    /**
     * Pressed here for a device a moment ago: play/pause, shuffle, smart shuffle, repeat,
     * autoplay and its Up Next as changed here until [until]; a place in a song (a seek, a
     * skip, and the song skipped to as [track]) until [placeUntil], set at [placeAt].
     */
    private data class Guess(
        val until: Long = 0,
        val playing: Boolean? = null,
        val shuffle: Boolean? = null,
        val smart: Boolean? = null,
        val repeat: String? = null,
        val autoplay: Boolean? = null,
        /** Its Up Next as changed here (an entry taken out or moved). */
        val queue: List<CTrack>? = null,
        val placeUntil: Long = 0,
        val placeAt: Long = 0,
        val pos: Long? = null,
        val track: String? = null,
    )
    private val guesses = HashMap<String, Guess>()

    /**
     * An entry taken out or moved here didn't happen there (refused, or no answer): the queue
     * the device last said goes back on screen, rather than the guess staying until its next
     * full state.
     */
    private fun unguessQueue(id: String) {
        guesses[id]?.let { guesses[id] = it.copy(queue = null) }
        val d = devices[id] ?: return
        val st = d.state ?: return
        val last = reported[id] ?: return
        setDevice(d.copy(state = st.copy(queue = last)))
    }

    /** Notes a change pressed here for [id], on top of the ones still waiting to show in its reports. */
    private fun guess(id: String, playing: Boolean? = null, shuffle: Boolean? = null, smart: Boolean? = null, repeat: String? = null, autoplay: Boolean? = null, queue: List<CTrack>? = null) {
        val now = clock()
        val before = guesses[id] ?: Guess()
        val live = now < before.until
        guesses[id] = before.copy(
            until = now + GUESS_MS,
            playing = playing ?: before.playing.takeIf { live },
            shuffle = shuffle ?: before.shuffle.takeIf { live },
            smart = smart ?: before.smart.takeIf { live },
            repeat = repeat ?: before.repeat.takeIf { live },
            autoplay = autoplay ?: before.autoplay.takeIf { live },
            queue = queue ?: before.queue.takeIf { live },
        )
    }

    /** Notes a place pressed here for [id]: [pos] in [track] (null: the song it's on). */
    private fun guessPlace(id: String, pos: Long, track: String? = null) {
        val now = clock()
        guesses[id] = (guesses[id] ?: Guess()).copy(placeUntil = now + PLACE_MS, placeAt = now, pos = pos, track = track)
    }

    /** What's meant here: [Snapshot.wants], or moving for a player that can't say. */
    private fun meant(s: Snapshot?) = s?.wants ?: s?.playing ?: false
    private fun has(s: Snapshot?) = s != null && (s.track != null || s.private)

    /** How long ago, on this device's clock, [msg] was sent; 0 while the sender's clock isn't known. */
    private fun transit(msg: ConnectMsg, now: Long): Long {
        val o = offsets[msg.from] ?: return 0
        return (now - (msg.at - o.offset)).coerceIn(0, MAX_TRANSIT_MS)
    }

    /** Theirs minus mine, once a round trip has measured it; for tests. */
    internal fun clockOffset(id: String): Long? = offsets[id]?.offset

    fun start() {
        // Numbered from the clock, so a restarted device's messages still count as newer than its last ones.
        seq = maxOf(seq, clock())
        view.value = ConnectView(myId, myName)
        transport.start()
        jobs += scope.launch {
            transport.connected.collect { n ->
                // What was said with no relay connected (at start, or after losing them all) went nowhere: said again.
                val reached = view.value.relays == 0 && n > 0
                view.value = view.value.copy(relays = n)
                if (reached) {
                    // Not heard while this device heard nothing at all isn't gone: each gets its time
                    // to speak again from now (a watch's connections drop when it takes Wi-Fi to download).
                    val now = clock()
                    for (id in devices.keys.toList()) touch(id, now)
                    sayPresence(); sayState()
                }
            }
        }
        jobs += scope.launch {
            transport.events.collect { event ->
                if (event.pubkey == myPub || event.kind != KIND) return@collect
                val heard = System.nanoTime()
                val (msg, from) = withContext(Dispatchers.Default) {
                    group.open(event.content)?.let(ConnectMsg::decode)?.let { it to group }
                        ?: former.firstNotNullOfOrNull { g -> g.open(event.content)?.let(ConnectMsg::decode)?.let { it to g } }
                } ?: return@collect
                // How long a message took: its age by the sender's clock (devices' clocks differ a little),
                // and how long it waited here to be opened and handled.
                val opened = System.nanoTime()
                if (from === group) handle(msg) else forward(msg, from)
                if (msg !is Presence) timing("in ${msg::class.simpleName} from ${msg.from} age=${clock() - msg.at}ms open=${(opened - heard) / 1_000_000}ms handle=${(System.nanoTime() - opened) / 1_000_000}ms")
            }
        }
        // Not in [jobs]: it has to outlive stop() long enough to send the goodbye.
        scope.launch(Dispatchers.Default) {
            // The id of the queue the last whole state carried, as cut to fit: what the others keep.
            var sentQid: String? = null
            for (out in outbox) {
                var m = out.msg
                val start = System.nanoTime()
                // A state without its queue names the queue as the others got it, not as it was before
                // fit() cut it: else the id never matches, and they ask for the whole state every time.
                if (m is State && m.kept && sentQid != null) m = m.copy(qid = sentQid)
                val (sealed, went) = ConnectMsg.fitted(m, out.group)
                if (went is State && !went.kept && out.group === group) sentQid = ConnectMsg.queueId(went.queue)
                val event = NostrEvent.signed(key, KIND, out.tags.map { listOf("t", it) }, sealed)
                val signed = System.nanoTime()
                val sent = out.relays?.let { transport.publish(event, it) } ?: transport.publish(event)
                if (!sent) Log.w(TAG, "no relay connected for ${m::class.simpleName}")
                if (m !is Presence) {
                    val where = out.relays?.let { " to ${it.size} relays" }.orEmpty() +
                        if (out.tags != listOf(out.group.tag)) " in ${out.tags.size} inboxes" else ""
                    timing("out ${m::class.simpleName}${if (m is State && m.kept) " (queue kept)" else ""} ${sealed.length} B$where waited=${clock() - m.at}ms sign=${(signed - start) / 1_000_000}ms")
                }
            }
        }
        jobs += scope.launch {
            while (isActive) {
                tick()
                delay(timings.tickMs)
            }
        }
        mine = player.snapshot()
        // Connect starting over isn't taking the music: when it was taken here is carried on.
        // Only a device starting from nothing (the app opened afresh) with music playing counts it
        // from now. A song left loaded and paused (a watch's last one, the app's restored queue)
        // wasn't taken: counted from now, it outranked the device playing, and once that one was
        // paused from here the next Play started the leftover here.
        if (has(mine)) mineAt = if (took > 0) took else if (meant(mine)) clock() else 0
        sayPresence()
        sayState()
    }

    /** Leaves the group; [next] (another group's secret) takes the devices here along. */
    fun stop(next: String? = null) {
        send(Leave(myId, ++seq, clock(), next = next))
        jobs.forEach { it.cancel() }
        pending.values.forEach { it.job.cancel() }
        scope.launch {
            delay(600) // let the goodbye go out
            outbox.close()
            transport.close()
        }
    }

    fun rename(name: String) {
        myName = name
        view.value = view.value.copy(myName = name)
        sayPresence()
    }

    /** This device's player changed: tell the others, and quiet whichever other one was playing. */
    fun localChanged() {
        val before = mine
        val now = player.snapshot()
        mine = now
        if (now == null) { refresh(); return }
        val started = meant(now) && !meant(before)
        val newSong = now.track != before?.track || now.private != before?.private
        // Taking the music: starting it, or a new song while it's meant to play. Pausing leaves
        // it where it was taken, and so does a song put on paused (a queue restored, a list edited).
        if (started || (newSong && meant(now)) || (mineAt == 0L && has(now))) mineAt = clock()
        if (started) {
            // Stalled or not: a device still meant to play would otherwise start up again.
            for (d in devices.values) if (d.state?.meant == true) command(d.id, "pause", quiet = true)
        }
        sayState()
        refresh()
    }

    /**
     * A button pressed here while another device is the one playing: sends it
     * there instead. True when it went, so the caller does nothing here.
     */
    fun intercept(action: String, pos: Long = 0, value: Float = 0f, mode: String? = null): Boolean {
        val target = view.value.controlling ?: return false
        // Show the change at once; the target's own state confirms it.
        val shown = target.state
        if (shown != null) {
            val now = clock()
            val next = shown.queue.firstOrNull()
            val guess = when (action) {
                "play" -> shown.copy(playing = true, wants = true, pos = target.positionAt(now))
                "pause" -> shown.copy(playing = false, wants = false, pos = target.positionAt(now))
                "seek" -> shown.copy(pos = pos)
                // A skip shows where it lands at once, standing until the song there starts: the
                // last song's place, counted on against the new one, ran ahead until a report came.
                "next" -> next?.let { shown.copy(track = it, queue = shown.queue.drop(1), pos = 0, playing = false) }
                "previous" -> shown.copy(pos = 0, playing = false)
                "volume" -> shown.copy(volume = value)
                "shuffle" -> shown.copy(shuffle = value > 0.5f, smart = value > 0.5f && mode == "smart")
                "autoplay" -> shown.copy(autoplay = value > 0.5f)
                "repeat" -> shown.copy(repeat = mode ?: shown.repeat)
                else -> null
            }
            if (guess != null) setDevice(target.copy(state = guess, receivedAt = now))
            if (guess != null && (action == "play" || action == "pause")) guess(target.id, playing = guess.meant)
            if (guess != null && action == "shuffle") guess(target.id, shuffle = guess.shuffle, smart = guess.smart)
            if (guess != null && action == "autoplay") guess(target.id, autoplay = guess.autoplay)
            if (guess != null && action == "repeat") guess(target.id, repeat = guess.repeat)
            if (guess != null && action == "seek") guessPlace(target.id, pos)
            if (guess != null && action == "next") guessPlace(target.id, 0, next?.id)
            if (guess != null && action == "previous") guessPlace(target.id, 0)
        }
        command(target.id, action, pos = pos, value = value, mode = mode) { ack -> if (!ack.ok) undoGuess(target, shown) }
        return true
    }

    /** A change shown at once that [target] didn't make: back to what it said last. */
    private fun undoGuess(target: Device, shown: State?) {
        guesses.remove(target.id)
        if (shown != null) devices[target.id]?.let { setDevice(it.copy(state = shown, receivedAt = target.receivedAt)) }
    }

    /** [track] starting from its beginning on [deviceId], shown at once: the queue up to it goes. */
    private fun showStarting(deviceId: String, track: CTrack): Device? {
        val target = devices[deviceId] ?: return null
        val shown = target.state ?: return null
        val at = shown.queue.indexOfFirst { it.id == track.id }
        setDevice(target.copy(state = shown.copy(track = track, queue = if (at >= 0) shown.queue.drop(at + 1) else shown.queue, pos = 0, playing = false), receivedAt = clock()))
        guessPlace(deviceId, 0, track.id)
        return target
    }

    fun playTrackOn(deviceId: String, track: CTrack) {
        val before = showStarting(deviceId, track)
        command(deviceId, "playTrack", track = track) { ack -> if (!ack.ok && before != null) undoGuess(before, before.state) }
    }
    fun addToQueueOn(deviceId: String, tracks: List<CTrack>) = command(deviceId, "addToQueue", tracks = tracks.take(ConnectMsg.MAX_QUEUE))
    fun playNextOn(deviceId: String, tracks: List<CTrack>) = command(deviceId, "playNext", tracks = tracks.take(ConnectMsg.MAX_QUEUE))

    /**
     * A remote-control key or text for [deviceId] (a TV), as its own remote would send it. Sent
     * and not waited on: a press that got lost is pressed again, and saying so would only nag.
     */
    fun remoteTo(deviceId: String, action: String, word: String) {
        if (deviceId !in devices) return
        command(deviceId, action, mode = word, quiet = true)
    }

    /**
     * Starts [queue] from [index] on [deviceId], the device playing: what's
     * started here while another device plays goes there. Shown at once.
     * As with a hand-over, at most [ConnectMsg.MAX_QUEUE] songs go, from the
     * one started: a whole long list (a shuffled liked list) could pass what
     * the relays take.
     */
    fun playOn(deviceId: String, queue: List<CTrack>, index: Int) {
        val target = devices[deviceId] ?: return
        val shown = target.state
        val sent = queue.drop(index).take(ConnectMsg.MAX_QUEUE)
        val start = sent.firstOrNull() ?: return
        if (shown != null) {
            setDevice(target.copy(state = shown.copy(track = start, private = false, playing = true, pos = 0, queue = sent.drop(1)), receivedAt = clock()))
            guess(deviceId, playing = true)
            guessPlace(deviceId, 0, start.id)
        }
        val id = newId()
        send(Transfer(myId, ++seq, clock(), to = deviceId, id = id, queue = sent, index = 0, pos = 0, playing = true))
        expect(id, deviceId, timings.transferMs) { ack ->
            if (!ack.ok) {
                guesses.remove(deviceId)
                devices[deviceId]?.let { d -> if (shown != null) setDevice(d.copy(state = shown)) }
                refused(ack, deviceId)
            }
        }
    }

    /** Plays entry [at] of [deviceId]'s Up Next ([track], so a queue changed meanwhile still finds it). */
    fun jumpOn(deviceId: String, at: Int, track: CTrack) {
        val before = showStarting(deviceId, track)
        command(deviceId, "jump", pos = at.toLong(), track = track) { ack -> if (!ack.ok && before != null) undoGuess(before, before.state) }
    }
    /** Takes entry [at] ([track]) out of [deviceId]'s Up Next. */
    fun removeOn(deviceId: String, at: Int, track: CTrack) {
        showQueue(deviceId) { q -> q.indexAt(at, track)?.let { i -> q.filterIndexed { j, _ -> j != i } } }
        command(deviceId, "remove", pos = at.toLong(), track = track) { ack -> if (!ack.ok) unguessQueue(deviceId) }
    }

    /** Moves entry [from] of [deviceId]'s Up Next, [track], to place [to]. Shown at once. */
    fun moveOn(deviceId: String, from: Int, to: Int, track: CTrack) {
        showQueue(deviceId) { q ->
            val i = q.indexAt(from, track) ?: return@showQueue null
            if (to !in q.indices || to == i) return@showQueue null
            q.toMutableList().apply { add(to, removeAt(i)) }
        }
        command(deviceId, "move", pos = from.toLong(), value = to.toFloat(), track = track) { ack -> if (!ack.ok) unguessQueue(deviceId) }
    }

    private fun List<CTrack>.indexAt(at: Int, track: CTrack): Int? =
        at.takeIf { getOrNull(it)?.id == track.id } ?: indexOfFirst { it.id == track.id }.takeIf { it >= 0 }

    /** [deviceId]'s Up Next changed by [change] on screen at once, kept there until its reports agree. */
    private fun showQueue(deviceId: String, change: (List<CTrack>) -> List<CTrack>?) {
        val d = devices[deviceId] ?: return
        val shown = d.state ?: return
        val q = change(shown.queue) ?: return
        setDevice(d.copy(state = shown.copy(queue = q), receivedAt = clock(), lastSeen = d.lastSeen))
        guess(deviceId, queue = q)
    }

    /**
     * Moves playback to [deviceId] (this device's own id pulls it here). The
     * device playing now stops once the new one answers that it's playing.
     */
    fun transferTo(deviceId: String) {
        val activeId = view.value.activeId ?: return
        if (deviceId == activeId) return
        if (activeId == myId) {
            val snap = player.snapshot()?.takeIf { it.track != null } ?: return
            val queue = listOf(snap.track!!) + snap.queue
            val id = newId()
            val sentAt = clock()
            // Meant to play goes over as playing: a stall here at that moment isn't a pause.
            val wasMeant = meant(snap)
            send(Transfer(myId, ++seq, sentAt, to = deviceId, id = id, queue = queue, index = 0, pos = snap.pos, playing = wasMeant))
            // Paused at once, not on the answer: over a slow link (a watch through its phone) the
            // answer can come after the wait is over, and both devices would play. Only a device
            // that says no gives the music back; one that doesn't answer in time may well have it.
            if (wasMeant) player.pause()
            expect(id, deviceId, timings.transferMs, answered = { tookOver(deviceId, snap.track, sentAt) }) { ack ->
                if (!ack.ok && ack.reason != TIMEOUT) {
                    if (wasMeant) player.play()
                    refused(ack, deviceId)
                }
            }
            return
        }
        val source = devices[activeId] ?: return
        val state = source.state ?: return
        val track = state.track ?: run { notice(CANT_PLAY, nameOf(deviceId)); return }
        val queue = listOf(track) + state.queue
        val now = clock()
        val pos = source.positionAt(now)
        if (deviceId == myId) {
            if (player.load(queue, 0, pos, state.meant)) {
                command(source.id, "pause", quiet = true)
                mine = null
                mineAt = now
                localChanged()
            } else notice(CANT_PLAY, myName)
            return
        }
        val id = newId()
        send(Transfer(myId, ++seq, now, to = deviceId, id = id, queue = queue, index = 0, pos = pos, playing = state.meant))
        expect(id, deviceId, timings.transferMs, answered = { tookOver(deviceId, track, now) }) { ack ->
            // No answer in time may still be a yes that's on its way: the source stops rather than both playing.
            if (ack.ok || ack.reason == TIMEOUT) command(source.id, "pause", quiet = true) else refused(ack, deviceId)
        }
    }

    /** The screen is back: relays lost while it was off are reached again now, not after their wait. */
    fun wake() = transport.wake()

    /** Timing of the messages in and out, in logcat in every build: for finding where a slow link loses its seconds. */
    private fun timing(text: String) {
        runCatching { android.util.Log.i(TIMING, text) }
    }

    /** Whether [deviceId] says it has [track] and took it after [after]: a handover it took, its answer lost. */
    private fun tookOver(deviceId: String, track: CTrack?, after: Long): Boolean {
        val d = devices[deviceId] ?: return false
        return d.state?.track == track && d.since >= after - TOOK_SLACK_MS
    }

    /** Why [deviceId] didn't take the music, for the person. */
    private fun refused(ack: Ack, deviceId: String) = notice(if (ack.reason == "needs-tap") NEEDS_TAP else CANT_PLAY, nameOf(deviceId))

    // ---- In --------------------------------------------------------------------------------

    /** Whether [msg] is newer than the last of its kind from its sender in [last]; noted if so. */
    private fun newer(last: HashMap<String, Long>, msg: ConnectMsg): Boolean {
        val before = last[msg.from]
        if (before != null && msg.seq <= before) return false
        last[msg.from] = msg.seq
        return true
    }

    internal fun handle(msg: ConnectMsg) {
        if (msg.from == myId) return
        // Another relay's copy, or one heard again after a relay came back.
        if (seen.put("${msg.from}/${msg.seq}", Unit) != null) return
        // Said before the device said goodbye: over.
        leftAt[msg.from]?.let { if (msg.seq <= it) return }
        val latest = lastSeq[msg.from] ?: Long.MIN_VALUE
        lastSeq[msg.from] = maxOf(latest, msg.seq)
        val now = clock()
        val known = devices[msg.from]
        when (msg) {
            is Presence -> {
                if (!newer(lastPresence, msg)) return touch(msg.from, now)
                if (msg.lite) lite += msg.from else lite -= msg.from
                val hears = msg.hears?.distinct()
                if (hears.isNullOrEmpty()) hearsOf -= msg.from else hearsOf[msg.from] = hears
                val box = msg.inbox?.takeIf { it.matches(INBOX) }
                // A new inbox is a new session there (a restart, perhaps without a goodbye): it knows
                // nothing of this device, and what went to the old inbox is lost.
                val restarted = known != null && box != null && inboxes[msg.from].let { it != null && it != box }
                if (box != null) inboxes[msg.from] = box else inboxes -= msg.from
                droppedInboxes -= msg.from
                if (restarted) reported -= msg.from
                setDevice((known ?: Device(msg.from, msg.name, msg.form, now)).copy(name = msg.name, form = msg.form, lastSeen = now, doors = msg.doors, seen = msg.seen))
                msg.left?.filter { it.matches(GROUP_TAG) && it != group.tag }?.take(MAX_LEFT)?.takeIf { it.isNotEmpty() }?.let(heardLeft)
                if (msg.doors >= DOORS) informed = true
                if (clearedAt == 0L) {
                    clearedAt = now
                    jobs += scope.launch {
                        var waited = 0L
                        while (!informed && waited < OLDER_ONLY_MS) { delay(100); waited += 100 }
                        delay(HEAR_ALL_MS)
                        mayTell = true
                        if (toBring) {
                            toBring = false
                            for (old in former) if (old.tag !in left()) send(Leave(myId, ++seq, clock(), next = group.encoded), old)
                        }
                    }
                }
                // A device just arrived: tell it about this one straight away, and learn its clock.
                // The ping asks for its state whole too: one paused, restarted or back after it was
                // dropped for silence says nothing unasked, and has no queue id here to compare.
                if (known == null || restarted) { sayPresence(); sayState(force = true); ping(msg.from, now, full = true) }
            }
            is State -> onState(msg, known, now)
            is Leave -> {
                // A goodbye from before something newer it said (a restart's hello overtaking it) is stale.
                // That hello found this device still known, so nothing went back: the restarted one
                // hasn't heard of it, and a paused one won't say its state again unasked.
                if (msg.seq < latest) {
                    if (known != null) { sayPresence(); sayState(force = true) }
                    return
                }
                leftAt[msg.from] = msg.seq
                devices.remove(msg.from)
                lite.remove(msg.from)
                hearsOf.remove(msg.from)
                inboxes.remove(msg.from)
                // Gone for good: no more states kept going to the inbox it had when dropped for silence.
                droppedInboxes.remove(msg.from)
                reported.remove(msg.from)
                offsets.remove(msg.from)
                pinged.remove(msg.from)
                refresh()
                msg.next?.let(moved)
            }
            is Command -> {
                touch(msg.from, now)
                if (msg.to != myId || !newer(lastControl, msg)) return
                val ok = apply(msg)
                send(Ack(myId, ++seq, now, to = msg.from, id = msg.id, ok = ok, reason = if (ok) null else "unplayable"))
                // A play or pause shows in the player's state a moment later; its own change sends it then.
                // The rest is told once the player has settled (its repeat, for one, arrives a moment after).
                if (msg.action != "play" && msg.action != "pause") scope.launch { delay(SETTLE_MS); localChanged() }
            }
            is Transfer -> {
                touch(msg.from, now)
                // A copy of one taken already, or one older than a command that came after it, isn't taken again.
                if (msg.to != myId || !newer(lastControl, msg)) return
                // Playing, it has gone on for as long as the message took, measured on one clock (the sender's,
                // turned into this one's); the two clocks' difference, seconds at times, is no part of it. Paused, it stays put.
                val pos = msg.pos + if (msg.playing) transit(msg, now) else 0
                val ok = player.load(msg.queue, msg.index, pos, msg.playing)
                send(Ack(myId, ++seq, now, to = msg.from, id = msg.id, ok = ok, reason = if (ok) null else "unplayable"))
                if (ok) { mine = null; mineAt = clock(); localChanged() }
            }
            is Settings -> {
                touch(msg.from, now)
                // A copy, or one older than an offer already taken from that device, isn't offered again.
                if (msg.to != myId || !newer(lastSettings, msg)) return
                val offered = settingsOffered
                if (offered == null || msg.settings !is JsonObject) return answer(msg.from, msg.id, ok = false, reason = UNSUPPORTED)
                val named = msg.name?.trim()?.take(40).orEmpty()
                offered(msg, named.ifEmpty { devices[msg.from]?.name.orEmpty() })
            }
            is Ack -> {
                touch(msg.from, now)
                if (msg.to != myId) return
                val p = pending.remove(msg.id) ?: return
                p.job.cancel()
                refresh()
                p.onAck(msg)
            }
            is Ping -> {
                touch(msg.from, now)
                if (msg.to == myId) {
                    send(Pong(myId, ++seq, now, to = msg.from, c = msg.c, h = now))
                    if (msg.full) sayState(force = true)
                }
            }
            is Pong -> {
                touch(msg.from, now)
                if (msg.to == myId) clockHeard(msg, now)
            }
        }
    }

    private fun onState(heard: State, known: Device?, now: Long) {
        if (!newer(lastState, heard)) return touch(heard.from, now)
        // A queue left out is the one it last said whole, if that's the one it means; if not (this
        // device restarted, or dropped that one a while), what's on screen stays and it's asked for.
        val last = reported[heard.from]
        val msg = when {
            !heard.kept -> heard.also { reported[it.from] = it.queue }
            last != null && (heard.qid == null || heard.qid == ConnectMsg.queueId(last)) -> heard.copy(queue = last, kept = false)
            else -> {
                askFull(heard.from, now)
                heard.copy(queue = known?.state?.queue.orEmpty(), kept = false)
            }
        }
        var st: State = msg
        // Something pressed here a moment ago: a report from before it landed doesn't undo it on screen.
        guesses[msg.from]?.let { g0 ->
            var g = g0
            if (now >= g.until) g = g.copy(playing = null, shuffle = null, smart = null, repeat = null, autoplay = null, queue = null)
            if (now >= g.placeUntil) g = g.copy(pos = null, track = null)
            if (g.playing != null && msg.meant != g.playing) return touch(msg.from, now)
            if (g.pos != null) {
                // The place pressed (a seek, a skip): a report elsewhere in the song, or on another one, is from before.
                val off = (g.track != null && msg.track?.id != g.track) || kotlin.math.abs(msg.pos - g.pos) > PLACE_SLACK_MS + (now - g.placeAt)
                if (off) return touch(msg.from, now)
            }
            val confirmed = (g.shuffle == null || msg.shuffle == g.shuffle) && (g.smart == null || msg.smart == g.smart) &&
                (g.repeat == null || msg.repeat == g.repeat) && (g.autoplay == null || msg.autoplay == g.autoplay) &&
                (g.queue == null || (if (heard.kept) heard.qid == ConnectMsg.queueId(g.queue) else msg.queue.map { it.id } == g.queue.map { it.id }))
            if (confirmed) guesses.remove(msg.from) else {
                st = msg.copy(shuffle = g.shuffle ?: msg.shuffle, smart = g.smart ?: msg.smart, repeat = g.repeat ?: msg.repeat,
                    autoplay = g.autoplay ?: msg.autoplay, queue = g.queue ?: msg.queue)
                guesses[msg.from] = g.copy(playing = null, pos = null, track = null)
            }
        }
        val base = known ?: Device(msg.from, "", "", now)
        // When it was said, on this clock: its position counts on from then.
        val said = now - transit(msg, now)
        // When it took the music, as long before it said so as its own clock says: the two clocks'
        // difference (seconds, at times) doesn't decide which device took it last.
        val since = st.since?.let { said - (st.at - it).coerceAtLeast(0) }
            ?: if (base.state?.track != st.track || (st.meant && base.state?.meant != true)) now else base.since
        val d = base.copy(lastSeen = now, state = st, receivedAt = said, since = since)
        setDevice(d)
        if (known == null) sayPresence()
        yieldTo(d)
    }

    /**
     * Two devices meant to play at once (a pause command or a handover's
     * answer lost on the way): the one that took the music last keeps it, and
     * this one, if it took it earlier, stops.
     */
    private fun yieldTo(d: Device) {
        val st = d.state ?: return
        if (!st.meant || !d.hasSomething || d.since - mineAt < YIELD_MS) return
        val here = player.snapshot()
        if (!meant(here) || !has(here)) return
        Log.i(TAG, "${d.id} took the music after this device; pausing here")
        player.pause()
        scope.launch { delay(SETTLE_MS); localChanged() }
    }

    /** Asks [id] for its state with the queue whole, at most every few seconds. */
    private fun askFull(id: String, now: Long) {
        if (now - (askedFull[id] ?: Long.MIN_VALUE / 2) < ASK_FULL_MS) return
        askedFull[id] = now
        val before = pinged[id]
        pinged[id] = Pinged(now, (before?.unanswered ?: 0) + 1)
        send(ConnectMsg.Ping(myId, ++seq, now, to = id, c = now, full = true))
    }

    private fun ping(id: String, now: Long, full: Boolean = false) {
        val before = pinged[id]
        pinged[id] = Pinged(now, (before?.unanswered ?: 0) + 1)
        send(ConnectMsg.Ping(myId, ++seq, now, to = id, c = now, full = full))
    }

    private fun clockHeard(p: ConnectMsg.Pong, now: Long) {
        val rtt = now - p.c
        if (rtt < 0 || rtt > MAX_RTT_MS) return
        pinged[p.from]?.let { pinged[p.from] = Pinged(it.at, 0) }
        // The answer was made about halfway through the round trip.
        val sample = Offset(p.h - (p.c + now) / 2, rtt, now)
        val best = offsets[p.from]
        if (best == null || rtt <= best.rtt || now - best.at > OFFSET_KEEP_MS) offsets[p.from] = sample
    }

    private fun apply(c: Command): Boolean {
        when (c.action) {
            "play" -> player.play()
            "pause" -> player.pause()
            "next" -> player.next()
            "previous" -> player.previous()
            "seek" -> player.seekTo(c.pos)
            "volume" -> player.setVolume(c.value)
            "shuffle" -> player.setShuffle(c.value > 0.5f, smart = c.mode == "smart")
            "autoplay" -> player.setAutoplay(c.value > 0.5f)
            "repeat" -> player.setRepeat(c.mode?.takeIf { it in setOf("off", "all", "one") } ?: return false)
            "playTrack" -> player.playTrack(c.track ?: return false)
            "addToQueue" -> player.addToQueue(c.tracks)
            "playNext" -> player.playNext(c.tracks)
            "jump" -> return player.playQueued(c.pos.toInt(), c.track?.id ?: return false)
            "remove" -> return player.removeQueued(c.pos.toInt(), c.track?.id ?: return false)
            "move" -> return player.moveQueued(c.pos.toInt(), c.value.roundToInt(), c.track?.id ?: return false)
            REMOTE_KEY, REMOTE_TEXT -> return remoteInput(c.action, c.mode ?: return false)
            else -> return false
        }
        return true
    }

    // ---- Out -------------------------------------------------------------------------------

    /** Answers [id] from [to] (settings offered here): taken, or [reason] it wasn't. */
    fun answer(to: String, id: String, ok: Boolean, reason: String? = null) {
        send(Ack(myId, ++seq, clock(), to = to, id = id, ok = ok, reason = if (ok) null else reason))
    }

    /**
     * Offers [settings] (see [SharedSettings.document]) to device [to]. [onAnswer] gets its
     * answer, or one with reason [TIMEOUT] when none came: a person there may not have decided,
     * or a newer offer took this one's place. Nothing is said about that here; the caller says it.
     */
    fun sendSettings(to: String, settings: JsonObject, onAnswer: (Ack) -> Unit) {
        val id = newId()
        send(Settings(myId, ++seq, clock(), to = to, id = id, name = myName, settings = settings))
        expect(id, to, timings.settingsMs, quiet = true, onAck = onAnswer)
    }

    private fun command(
        to: String,
        action: String,
        pos: Long = 0,
        value: Float = 0f,
        track: CTrack? = null,
        tracks: List<CTrack> = emptyList(),
        mode: String? = null,
        index: Int? = null,
        quiet: Boolean = false,
        onAck: (Ack) -> Unit = {},
    ) {
        val id = newId()
        send(Command(myId, ++seq, clock(), to = to, id = id, action = action, pos = pos, value = value, track = track, tracks = tracks, mode = mode, index = index))
        if (!quiet) expect(id, to, timings.commandMs, onAck = onAck)
    }

    /**
     * Waits for the answer to [id]; says so if none comes in [ms], unless
     * [answered] says the device did it all the same (its answer lost), or [quiet].
     */
    private fun expect(id: String, to: String, ms: Long, answered: () -> Boolean = { false }, quiet: Boolean = false, onAck: (Ack) -> Unit) {
        val job = scope.launch {
            delay(ms)
            if (pending.remove(id) != null) {
                refresh()
                if (answered()) return@launch onAck(Ack(to, 0, clock(), to = myId, id = id, ok = true))
                if (!quiet) notice(NOT_ANSWERING, nameOf(to))
                onAck(Ack(to, 0, clock(), to = myId, id = id, ok = false, reason = TIMEOUT))
            }
        }
        pending[id] = Pending(to, job, onAck)
        refresh()
    }

    private fun tick() {
        val now = clock()
        // With no relay connected nobody can be heard: silence then says nothing about the others,
        // and dropping the device playing made a watch's buttons play the watch's own song.
        val gone = if (view.value.relays == 0) emptyList() else devices.values.filter { now - it.lastSeen > timings.goneMs }.map { it.id }
        if (gone.isNotEmpty()) {
            gone.forEach { id ->
                inboxes[id]?.let { droppedInboxes[id] = it to now }
                devices.remove(id); lite.remove(id); hearsOf.remove(id); inboxes.remove(id); reported.remove(id); offsets.remove(id); pinged.remove(id)
            }
            refresh()
        }
        if (now - lastPresenceSent >= timings.presenceMs) sayPresence(routine = true)
        // Only while another device is there to hear it: alone, the place in the song every few
        // seconds went to the relays (and came back from each) for nobody. A device that comes
        // is told at once (see the Presence above).
        if (mine?.playing == true && devices.isNotEmpty()) {
            // On mobile data, less often: the others count the place on by themselves, and a change
            // (a pause, a skip, a seek) still goes out at once.
            val since = now - lastStateSent
            if (since >= timings.stateMs && (since >= timings.meteredStateMs || !metered())) sayState(periodic = true)
        }
        // A relay lost here: the others hear of it now, not at the next presence, so that what they
        // send this device stops going where it no longer hears. So too while it hears on fewer
        // than two and finds another. A relay only found waits for the next presence: one that
        // drops and comes back again and again would otherwise have a presence out every few seconds.
        // (Only which relays: their order, as measured here, changes more often and waits too.)
        val hearing = transport.hearing()
        val lost = hearsSaid.any { it !in hearing }
        val few = hearsSaid.size < ROUTE_COPIES && hearing.size > hearsSaid.size
        if (hearing.isNotEmpty() && (lost || few) && now - lastPresenceSent >= timings.hearsMs) sayPresence()
        // Each device's clock, measured again now and then; a few quick tries for one not yet measured
        // (a device too old to answer is left at the slow pace after those).
        for (d in devices.values) {
            val p = pinged[d.id]
            val wait = if (offsets[d.id] == null && (p?.unanswered ?: 0) < PING_TRIES) minOf(timings.presenceMs, PING_RETRY_MS) else timings.presenceMs
            if (p == null || now - p.at >= wait) ping(d.id, now)
        }
    }

    /** [routine]: only "still here", with nothing new in it. Anything else goes to every relay. */
    private fun sayPresence(routine: Boolean = false) {
        lastPresenceSent = clock()
        hearsSaid = transport.hearing()
        send(Presence(myId, ++seq, clock(), name = myName, form = form, active = view.value.activeId == myId, lite = true, hears = hearsSaid.ifEmpty { null }, inbox = inbox, doors = DOORS, seen = secretSeen(), left = left().toList().takeLast(MAX_LEFT).ifEmpty { null }), relays = if (routine) routineRelays() else null)
    }

    /** How many routine presences went out. */
    private var routines = 0

    /**
     * Where a routine presence goes: the relays the others hear on (see [route]), or with nobody else
     * here a few of this group's. Null, every relay, each [EVERYWHERE_EVERY]th time, so devices that
     * only share another relay still find each other; one that has just come says so everywhere.
     */
    private fun routineRelays(): List<String>? {
        if (++routines % EVERYWHERE_EVERY == 0) return null
        val reach = transport.reachable()
        if (devices.isNotEmpty()) return route(reach, devices.keys.map { hearsOf[it] })
        return reach.take(ALONE_COPIES).ifEmpty { null }
    }

    /** [periodic]: only the place in the song, said again every few seconds; anything else is a change. */
    private fun sayState(force: Boolean = false, periodic: Boolean = false) {
        val s = player.snapshot() ?: return
        mine = s
        if (s.track == null && !s.private && !force) return
        val now = clock()
        lastStateSent = now
        val queue = s.queue.take(ConnectMsg.MAX_QUEUE)
        // The queue as sent last time, to devices that all take a state without it: left out. A
        // hundred songs made each state tens of kilobytes. Sent whole again now and then, in case
        // one of them missed it, and always when asked for ([force]: a device that just came).
        val kept = !force && queue == queueSent && now - queueSentAt < timings.queueMs &&
            devices.isNotEmpty() && devices.keys.all { it in lite }
        if (!kept) { queueSent = queue; queueSentAt = now }
        // Only the states said every few seconds, leaving the queue out, go to a few relays. A change (a
        // pause, a skip, a seek: a paused device says nothing after it) and one with the queue (when it
        // changes, a device comes, and every [Timings.queueMs]) go to all of them, so neither is lost
        // with the few, and a relay picked that stopped passing things on leaves nobody behind long.
        val relays = if (kept && periodic) route(transport.reachable(), devices.keys.map { hearsOf[it] }) else null
        send(State(myId, ++seq, now, track = s.track, private = s.private, playing = s.playing, pos = s.pos, queue = if (kept) emptyList() else queue, volume = s.volume, shuffle = s.shuffle, smart = s.smart, canSmart = s.canSmart, repeat = s.repeat, autoplay = s.autoplay, since = mineAt.takeIf { it > 0 }, quality = s.quality, wants = meant(s), kept = kept, qid = if (kept) ConnectMsg.queueId(queue) else null), relays = relays)
    }

    private fun send(m: ConnectMsg, to: ConnectGroup = group, relays: List<String>? = null) {
        outbox.trySend(Out(m, to, relays, if (to === group) tagsFor(m) else listOf(to.tag)))
    }

    /**
     * Where [m] is filed on the relays. A message for one device goes to its inbox, a state to the
     * others' inboxes, so the relays don't send it back here; anything for everyone (a presence, a
     * goodbye), or for a device that has no inbox (one too old to), goes under the group's tag.
     */
    private fun tagsFor(m: ConnectMsg): List<String> {
        val to = when (m) {
            is Command -> listOf(m.to)
            is Ack -> listOf(m.to)
            is Transfer -> listOf(m.to)
            is Settings -> listOf(m.to)
            is Ping -> listOf(m.to)
            is Pong -> listOf(m.to)
            is State -> devices.keys.toList()
            else -> emptyList()
        }
        if (to.isEmpty() || !to.all { it in inboxes }) return listOf(group.tag)
        val boxes = to.map { inboxes.getValue(it) }
        if (m !is State) return boxes
        // A device dropped after a silence still gets the states a while, until it's heard again.
        val now = clock()
        droppedInboxes.values.removeAll { (_, at) -> now - at > DROPPED_KEEP_MS }
        return (boxes + droppedInboxes.values.map { it.first }).distinct()
    }

    /** A device heard in a former group: told, at most once a minute, to come over to this one. */
    private fun forward(msg: ConnectMsg, old: ConnectGroup) {
        if (msg.from == myId || msg is Leave) return
        // Nothing before another device here was heard (it may know [old] was left), nor ever to one left.
        if (!mayTell || old.tag in left()) return
        val key = "${old.tag}/${msg.from}"
        val now = clock()
        if (now - (forwarded[key] ?: 0L) < FORWARD_MS) return
        forwarded[key] = now
        send(Leave(myId, ++seq, now, next = group.encoded), old)
    }

    // ---- The view --------------------------------------------------------------------------

    private fun touch(id: String, now: Long) {
        devices[id]?.let { devices[id] = it.copy(lastSeen = now) }
    }

    private fun setDevice(d: Device) {
        devices[d.id] = d
        refresh()
    }

    private fun refresh() {
        val others = devices.values.toList()
        view.value = view.value.copy(devices = others, activeId = active(others), pending = pending.keys.toSet())
    }

    /**
     * Whichever device is meant to play (the latest to take the music, if
     * several), stalled to load or not; else the one that took it last. A
     * stall isn't a pause: judged by moving, a device loading a song it was
     * just handed lost the music to the one that handed it over, and the
     * buttons pressed meanwhile went there.
     */
    private fun active(others: List<Device>): String? {
        val m = mine
        val meHas = has(m)
        val meMeant = meHas && meant(m)
        val playing = others.filter { it.hasSomething && it.state!!.meant }.maxByOrNull { it.since }
        if (meMeant && (playing == null || mineAt >= playing.since)) return myId
        if (playing != null) return playing.id
        val newest = others.filter { it.hasSomething }.maxByOrNull { it.since }
        return when {
            meHas && (newest == null || mineAt >= newest.since) -> myId
            newest != null -> newest.id
            else -> null
        }
    }

    private fun nameOf(id: String) = if (id == myId) myName else devices[id]?.name?.ifBlank { null } ?: "The other device"

    private fun newId() = UUID.randomUUID().toString().take(12)

    companion object {
        /** What this version says of [Presence.doors]. */
        const val DOORS = 2
        /**
         * What a device of [group] listens under: the group's tag, its [inbox] for this session (which
         * its presence names, so it has to be here) and the tags of the groups it was in before.
         */
        /** A group's tag, as [Presence.left] names it. */
        internal val GROUP_TAG = Regex("^[0-9a-f]{32}$")
        /** How many left groups a presence names (the newest). */
        const val MAX_LEFT = 8
        /** How long after another device of the group is first heard the former groups may be told anything. */
        private const val HEAR_ALL_MS = 1_500L
        /** How long former groups wait for a device of this version before they're told anyway (only older ones answer). */
        private const val OLDER_ONLY_MS = 10_000L

        fun listenTags(group: ConnectGroup, inbox: String?, former: List<ConnectGroup> = emptyList()): List<String> =
            listOfNotNull(group.tag, inbox) + former.map { it.tag }

        /**
         * A new inbox for a session: random, so nothing a relay sees ties it to the device's inbox
         * before a restart, nor to the device itself. As long as a group's tag (16 bytes in hex).
         */
        fun newInbox(): String = ByteArray(16).also(java.security.SecureRandom()::nextBytes).toHex()
        private val INBOX = Regex("[0-9a-f]{32}")
        /** A remote-control key sent to a TV; its word is the key's name, ":r" added for a held one. */
        const val REMOTE_KEY = "remoteKey"
        /** Text typed on the phone for a TV's search; its word is the text. */
        const val REMOTE_TEXT = "remoteText"
        /** How long typed text sent to a TV may be. */
        const val REMOTE_TEXT_MAX = 500
        /** How often a device left in a former group is told again where the others went. */
        const val FORWARD_MS = 60_000L
        /** How many relays each device should hear a state on, where there are that many. */
        const val ROUTE_COPIES = 2
        /** How many relays a routine presence goes to with no other device here. */
        const val ALONE_COPIES = 3
        /** Every which routine presence goes to all of the relays. */
        const val EVERYWHERE_EVERY = 4
        /**
         * The relays a state goes to: as few as give every device [copies] it hears on and this one can
         * reach (all such, where there are fewer). [reach] is this device's, best for it first; [hears]
         * each other device's, best for it first. The relays are tried in the order that suits them all
         * best: each one's places in every list added up (one a device doesn't hear on counts as past
         * the end of its list), the lowest first, then [reach]'s order. So the devices settle on the
         * same few relays without saying anything more than where they hear.
         *
         * Null for every relay: a device that didn't say where it hears (one too old to), or one this
         * device can't reach on any relay it hears on.
         */
        internal fun route(reach: List<String>, hears: List<List<String>?>, copies: Int = ROUTE_COPIES): List<String>? {
            if (reach.isEmpty() || hears.isEmpty()) return null
            val lists = hears.map { it ?: return null }
            val needs = lists.map { h -> reach.filter { it in h } }
            if (needs.any { it.isEmpty() }) return null
            val miss = reach.size + 1
            fun place(list: List<String>, r: String) = list.indexOf(r).takeIf { it >= 0 } ?: (list.size + miss)
            val ranked = reach.withIndex()
                .sortedWith(compareBy<IndexedValue<String>> { (i, r) -> i + lists.sumOf { place(it, r) } }.thenBy { it.index })
                .map { it.value }
            val chosen = HashSet<String>()
            for (n in needs) {
                var have = n.count { it in chosen }
                val want = minOf(copies, n.size)
                for (r in ranked) {
                    if (have >= want) break
                    if (r in n && chosen.add(r)) have++
                }
            }
            return reach.filter { it in chosen }
        }
        /** How long a command's change takes to show in the player's state. */
        const val SETTLE_MS = 150L
        const val KIND = 21421
        internal const val TIMEOUT = "timeout"
        /** Settings offered were turned down there, or this device can't use them. */
        const val DECLINED = "declined"
        const val UNSUPPORTED = "unsupported"
        private const val TIMING = "ConnectTiming"
        /** How long a play or pause pressed here outlasts reports from before it landed. */
        private const val GUESS_MS = 1_500L
        /** The same for a place pressed (a seek, a skip): the command goes, the player settles, its report comes back. */
        private const val PLACE_MS = 3_000L
        /** How far off a pressed place a report can be and still be after it. */
        private const val PLACE_SLACK_MS = 2_000L
        /** How long a device dropped after a silence still gets the states in its inbox. */
        private const val DROPPED_KEEP_MS = 120_000L
        /** How often a device may be asked for its queue whole. */
        private const val ASK_FULL_MS = 5_000L
        /** A message's trip is never counted longer than this: one held up longer is late, not news. */
        private const val MAX_TRANSIT_MS = 5_000L
        private const val MAX_RTT_MS = 20_000L
        /** A clock measured on a slower trip replaces the best one once that's this old. */
        private const val OFFSET_KEEP_MS = 10 * 60_000L
        private const val PING_TRIES = 3
        private const val PING_RETRY_MS = 2_000L
        /** How much later another device has to have taken the music for this one to stop for it. */
        private const val YIELD_MS = 1_500L
        /** A handover's target taking the music this long before it was sent still counts as taking it. */
        private const val TOOK_SLACK_MS = 2_000L
        const val NOT_ANSWERING = "{0} isn't answering"
        const val CANT_PLAY = "Can't play this on {0}"
        const val NEEDS_TAP = "Click in {0} first, then try again"
        private const val TAG = "Connect"
    }
}
