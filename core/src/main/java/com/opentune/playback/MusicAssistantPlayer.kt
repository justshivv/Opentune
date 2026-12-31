package com.opentune.playback

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.DeviceInfo
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.Timeline
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.opentune.cast.Cast
import com.opentune.cast.CastMedia
import com.opentune.cast.MaItem
import com.opentune.cast.MusicAssistant
import com.opentune.cast.MusicAssistant.HandOffPrompt.Action
import com.opentune.data.DebugLog as Log
import com.opentune.data.model.Song
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The media session's player while casting to a Music Assistant speaker: a view of the
 * speaker's Music Assistant queue, so the app, the notification, the lock screen and the
 * volume keys show and drive the speaker. Music Assistant owns the queue; every command
 * goes to it, and what it says comes back as this player's state.
 *
 * Commands show at once and are held until Music Assistant says the same (or a while
 * passes): an Echo Show takes seconds to start, and the seek bar or play button jumping
 * back meanwhile looked like the press hadn't taken.
 *
 * Until it's [handOff]ed or [stage]d, it shows the speaker's own queue (joining it).
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MusicAssistantPlayer(
    private val ma: MusicAssistant,
    parent: CoroutineScope,
    /** A song as Music Assistant should get it; [lookUpNow] false where finding its stream can wait until it's fetched. */
    private val prepare: suspend (item: MediaItem, lookUpNow: Boolean) -> CastMedia?,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    /**
     * The phone's songs, shown until the speaker holds them. [play] and [positionMs] are what's
     * wanted: pressed while the songs go over, they're applied once they're there. [sentMs] is
     * where the first was sent to start.
     */
    private data class Local(
        val items: List<MediaItem>,
        val index: Int,
        val positionMs: Long,
        val play: Boolean,
        val sending: Boolean,
        val sentMs: Long = positionMs,
        /** The old song and the time the selected song was ready to send. */
        val before: String? = null,
        val since: Long? = null,
    )

    /** The queue item [itemId] picked, at [positionMs], from [from]: shown until the speaker is there, or goes elsewhere. */
    private data class PendingSeek(val itemId: String, val positionMs: Long, val from: String?, val until: Long)

    /** Its own work, all stopped when it's released. */
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private var local: Local? = null
        set(value) {
            val previous = field
            field = value
            // A queue edit can change which action is available. Retire the old buttons
            // even when the replacement has the same label.
            if (ma.handOffPrompt.value == null || previous == null) return
            when {
                value == null || value.sending || previous.items[previous.index].mediaId != value.items[value.index].mediaId ->
                    ma.clearHandOffPrompt()
                previous.items !== value.items -> offerHandOff()
            }
        }
    private var pendingSeek: PendingSeek? = null
    /** The row of the speaker's queue the last skip goes to. */
    private var skipTo: String? = null
    /** Whether that skip was a next or previous, which goes on from wherever the speaker is. */
    private var skipIsStep = false
    private var pendingPlay: Boolean? = null
    private var pendingPlayUntil = 0L
    private var volumeWanted: Int? = null
    private var volumeUntil = 0L
    private var volumeJob: Job? = null
    /** The hand-off going on, if one is. */
    private var handing: Job? = null

    /** A change to the speaker's queue on its way there. */
    private class Edit(val job: Job, val removal: Boolean)
    private val edits = ArrayList<Edit>()
    /** A press on its way to the speaker (see [press]). [sending]: past its wait. [dropped]: not to be made after all. */
    private class Press(val kind: Kind) {
        enum class Kind { SKIP, SEEK, PLAY_PAUSE }
        lateinit var job: Job
        var sending = false
        var dropped = false
    }
    private val pressed = ArrayList<Press>()
    /** Whether the presses made so far left the speaker playing; null if none under way says. */
    private var leftPlaying: Boolean? = null
    /** The last play or pause: one before it, still waiting, no longer counts. */
    private var lastPlayPause: Press? = null
    /** A pause sent ahead of its turn, and whether it passed a press already on its way: which came first can't be said. */
    private var pausing: Job? = null
    private var unsure = false
    /** The songs last taken out, as the phone had them. */
    private var lastOut: List<MediaItem> = emptyList()

    /** The songs handed over, as sent and as the phone had them, to show them as themselves. */
    private val handed = ArrayList<Pair<CastMedia, MediaItem>>()
    private val itemsById = HashMap<String, MediaItem>()
    private val handler = Handler(Looper.getMainLooper())

    internal data class PhoneQueue(
        val items: List<MediaItem>,
        val index: Int,
        val skipped: List<Int> = emptyList(),
        /** Where the phone's own song goes on, when the speaker isn't on one of these; it stays paused there. */
        val placeMs: Long? = null,
    )
    /**
     * The phone's queue as it was when the speaker was given up on, having started none of it: what
     * the phone goes back to. The speaker shows a queue of its own by then, and changes are to that.
     */
    private var untaken: PhoneQueue? = null
    /** The phone's queue as handed over, with every change made since: the order to go back to. */
    private var phoneItems: List<MediaItem>? = null
    /** Whether the speaker has played any of [phoneItems]: until it has, it holds a queue of its own. */
    private var taken = false
    private var editRevision: Int? = null
    /** The rows of [phoneItems] that weren't sent: those played before the hand-off, and those past the ones sent. */
    private val history = identitySet()
    private val tail = identitySet()
    /** The songs taken out of the speaker's queue from here. */
    private val removed = identitySet()
    private val replacements = java.util.IdentityHashMap<MediaItem, MediaItem>()
    private fun identitySet() = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MediaItem, Boolean>())
    private var revisionAtTransfer: Int? = null
    /** What the speaker was on as the hand-off began. */
    private var beforeHandOff: String? = null

    /** Whether the speaker is on one of the songs handed over. It may have moved on from the first already. */
    private fun oursPlaying(): Boolean {
        val id = ma.queue.value.itemId ?: return false
        if (id == beforeHandOff) return false
        val playing = ma.items.value.firstOrNull { it.id == id } ?: return false
        return mediaItemOf(playing).let { shown -> synchronized(handed) { handed.any { it.second === shown } } }
    }

    // Keep the phone order up to date even when the speaker rejects an edit or its
    // acknowledgement has not arrived. Equal songs are separate occurrences.
    private fun editPhone(remove: List<MediaItem>, insert: List<MediaItem>, before: MediaItem?, next: Boolean = false) {
        val sent = phoneItems ?: return
        val removed = identitySet().apply { addAll(remove) }
        val items = sent.filterNotTo(mutableListOf()) { it in removed }
        val current = if (next) currentMediaItem else null
        val at = items.indexOfFirst { it === current }.takeIf { it >= 0 }?.plus(1)
            ?: items.indexOfFirst { it === before || it in tail }.takeIf { it >= 0 } ?: items.size
        items.addAll(at, insert)
        phoneItems = items
    }

    internal fun queueForPhone(): PhoneQueue? {
        local?.let { return PhoneQueue(it.items, it.index) }
        untaken?.let { return it }
        val sent = phoneItems?.takeIf { taken } ?: return null
        val queue = ma.queue.value
        val shown = ma.items.value.map { Row(it.id, mediaItemOf(it)) }
        val current = currentMediaItem ?: return null
        val received = java.util.IdentityHashMap<MediaItem, String>()
        synchronized(handed) { itemsById.forEach { (id, item) -> received[item] = id } }
        val present = shown.mapNotNullTo(hashSetOf()) { it.id }
        val pending = revisionAtTransfer == null || revisionAtTransfer == ma.itemsRevision ||
            editRevision == ma.itemsRevision || handing?.isActive == true || edits.any { it.job.isActive }
        val partial = queue.count > shown.size
        val items = mutableListOf<MediaItem>()
        val skipped = mutableListOf<Int>()
        fun keep(item: MediaItem) {
            if (received[item] == null && item !in history && item !in tail) skipped += items.size
            items.add(item)
        }
        // What the speaker plays after its last song comes before the songs it was never sent.
        val rest = sent.takeLastWhile { it in tail }
        val rows = sent.dropLast(rest.size)
        if (pending || partial || queue.shuffle) {
            // A page isn't evidence of deletion. MA also publishes the shuffled
            // order, not the sort indices needed to recover the phone order.
            for (item in rows) {
                val id = received[item]
                if (id == null || pending || partial || id in present) keep(item)
            }
            if (!pending) {
                val known = identitySet().apply { addAll(sent) }
                for (row in shown) if (row.item.localConfiguration != null && known.add(row.item)) items.add(row.item)
            }
        } else {
            // Follow speaker-side moves, keeping each row it doesn't have after its
            // nearest surviving predecessor.
            val after = mutableMapOf<String?, MutableList<MediaItem>>()
            var anchor: String? = null
            for (item in rows) {
                val id = received[item]
                if (id == null) after.getOrPut(anchor) { mutableListOf() }.add(item)
                else if (id in present) anchor = id
            }
            after.remove(null)?.forEach(::keep)
            for (row in shown) {
                if (row.item.localConfiguration != null) items.add(row.item)
                after.remove(row.id)?.forEach(::keep)
            }
        }
        val end = items.size
        items.addAll(rest)
        if (current.localConfiguration == null) {
            // Another service's song, which the phone can't play: it goes to the next of its own, on the
            // speaker or not sent there, or the last before it.
            val on = shown.indexOfFirst { it.item === current }.takeIf { it >= 0 } ?: shown.indexOfFirst { it.id == queue.itemId }
            fun here(row: Row) = items.indexOfFirst { it === row.item && it.localConfiguration != null }.takeIf { it >= 0 }
            val near = shown.drop(on + 1).firstNotNullOfOrNull(::here) ?: end.takeIf { rest.isNotEmpty() }
                ?: shown.take(on.coerceAtLeast(0)).asReversed().firstNotNullOfOrNull(::here)
            return onPhone(items, near ?: 0, skipped, placeMs = 0L)
        }
        val index = items.indexOfFirst { it === current }.takeIf { it >= 0 }
            ?: items.indexOfFirst { received[it] != null && received[it] == queue.itemId }.takeIf { it >= 0 }
            ?: items.indexOfFirst { it.mediaId == current.mediaId }.takeIf { it >= 0 }
            // A speaker-side addition may start while a phone edit is still pending.
            ?: end.also { items.add(it, current) }
        return onPhone(items, index, skipped)
    }

    /** What the phone can play of [items]: a song of another of the speaker's services may have been moved among them. */
    private fun onPhone(items: List<MediaItem>, index: Int, skipped: List<Int>, placeMs: Long? = null): PhoneQueue? {
        val kept = items.indices.filter { items[it].localConfiguration != null }
        if (kept.isEmpty()) return null
        return PhoneQueue(kept.map(items::get), kept.count { it < index }.coerceAtMost(kept.lastIndex),
            skipped.mapNotNull { i -> kept.indexOf(i).takeIf { it >= 0 } }, placeMs)
    }

    init {
        scope.launch {
            combine(ma.queue, ma.items, ma.status) { _, _, _ -> }.collect {
                settle()
                invalidateState()
            }
        }
    }

    /**
     * Hands the phone's [items] over, from the one at [index] at [positionMs]: they become the
     * speaker's queue. Shown at once; the speaker's own queue takes over once it holds them.
     */
    fun handOff(items: List<MediaItem>, index: Int, positionMs: Long) {
        startHandOff(items, index, positionMs)
        invalidateState()
    }

    /** Shows the phone's [items], paused, and hands them over when played. */
    fun stage(items: List<MediaItem>, index: Int, positionMs: Long) {
        if (items.isEmpty()) return
        ma.clearHandOffPrompt()
        handing?.cancel()
        cancelPendingEdits()
        local = Local(items, index.coerceIn(0, items.lastIndex), positionMs, play = false, sending = false)
        invalidateState()
    }

    private fun cancelPendingEdits() {
        // First: a press waiting for these goes on as they end, and was meant for the queue that's going.
        drop { true }
        edits.forEach { it.job.cancel() }
        edits.clear()
    }

    private fun Local.nextCandidate() = (index + 1..items.lastIndex).firstOrNull { !Cast.phoneOnly(items[it]) }

    private fun offerHandOff() {
        val paused = local ?: return
        val action = when {
            !Cast.phoneOnly(paused.items[paused.index]) -> Action.RETRY
            paused.nextCandidate() != null -> Action.PLAY_NEXT
            else -> Action.NONE
        }
        ma.offerHandOff(action) proceed@{
            // The queue or position may have changed while the question was visible.
            val current = local ?: return@proceed
            if (!scope.isActive || current.sending || current.play) return@proceed
            val next = action == Action.PLAY_NEXT
            val index = if (next) current.nextCandidate() ?: return@proceed else current.index
            handOff(current.items, index, if (next) 0L else current.positionMs)
        }
    }

    private fun notifySkipped() {
        Cast.say(com.opentune.i18n.Tr.t("Skipped Telegram audio. It can only play on this device."))
    }

    // Kept apart from the public calls: a command's handler mustn't refresh the state itself.
    private fun startHandOff(queue: List<MediaItem>, index: Int, positionMs: Long) {
        if (queue.isEmpty()) return
        // A caller may enqueue the very same instance twice. Receipts identify occurrences.
        val seen = java.util.IdentityHashMap<MediaItem, Boolean>()
        val items = queue.map { if (seen.put(it, true) == null) it else it.buildUpon().build() }
        ma.clearHandOffPrompt()
        val at = index.coerceIn(0, items.lastIndex)
        revisionAtTransfer = null
        editRevision = null
        taken = false
        untaken = null
        removed.clear()
        history.clear()
        history.addAll(items.take(at))
        tail.clear()
        tail.addAll(items.drop(at + HAND_OFF_MAX))
        synchronized(handed) { replacements.clear() }
        phoneItems = items
        val before = ma.queue.value.itemId
        local = Local(items, at, positionMs, play = true, sending = true, before = before)
        beforeHandOff = before
        pendingSeek = null
        pendingPlay = true
        pendingPlayUntil = SystemClock.elapsedRealtime() + CONFIRM_MS
        val songs = items.drop(at).take(HAND_OFF_MAX)
        // One hand-off at a time: a new one stops the last, so their songs never mix. Changes still
        // on their way were to the queue it takes the place of.
        handing?.cancel()
        cancelPendingEdits()
        handing = scope.launch {
            synchronized(handed) {
                handed.clear()
                itemsById.clear()
            }
            // A phone-only selection must never silently give its resume position to the next song.
            val first = withTimeoutOrNull(HAND_OFF_GIVE_UP_MS) { prepared(songs.first(), true) }
            if (first == null) {
                // Edits are already in the phone queue. The speaker still has its previous queue.
                cancelPendingEdits()
                local = local?.copy(play = false, sending = false)
                pendingPlay = null
                offerHandOff()
                handler.post { invalidateState() }
                return@launch
            }
            // Give the speaker its own deadline. Preparation can consume the entire first one.
            local = local?.copy(since = SystemClock.elapsedRealtime())
            handler.postDelayed({ settle(); invalidateState() }, HAND_OFF_GIVE_UP_MS + 100)
            val ready = flow {
                var notified = false
                songs.forEachIndexed { i, item ->
                    if (i > 0 && Cast.phoneOnly(item)) {
                        if (!notified) notifySkipped()
                        notified = true
                        return@forEachIndexed
                    }
                    val media = if (i == 0) first else prepared(item, false) ?: return@forEachIndexed
                    synchronized(handed) { handed += media to (replacements[item] ?: item) }
                    emit(media)
                }
            }
            val all = ma.handOff(ready, positionMs)
            // A later batch the speaker was too slow for: the songs before it did go.
            if (all || (readAgain() && oursPlaying())) {
                // A failed refresh can recover on the next queue event or deferred edit.
                revisionAtTransfer = ma.itemsRevision
                ma.reload()
            } else if (!taken && local == null) phoneItems = null
        }
        refreshLater()
    }

    /**
     * Lets the phone's songs go once the speaker holds them (or after a while, if it never takes
     * them up), and applies what was pressed while they went over.
     */
    private fun settle() {
        if (!taken && phoneItems != null && local?.sending != false && oursPlaying()) {
            taken = true
            untaken = null
        }
        // Later than it was given up on, it plays what it was sent after all: the phone follows it again.
        if (untaken != null && local == null && oursPlaying()) untaken = null
        val l = local?.takeIf { it.sending } ?: return
        val since = l.since ?: return
        val q = ma.queue.value
        val now = SystemClock.elapsedRealtime()
        val item = q.itemId
        val arrived = item != null && oursPlaying()
        if (!arrived && now - since <= HAND_OFF_GIVE_UP_MS) return
        local = null
        if (!arrived) {
            untaken = PhoneQueue(l.items, l.index, placeMs = l.positionMs)
            // Still trying: it may yet start, and the queue is needed then.
            if (handing?.isActive != true) phoneItems = null
            return
        }
        val moved = abs(l.positionMs - l.sentMs) > SEEK_TOLERANCE_MS
        if (moved) pendingSeek = PendingSeek(item, l.positionMs, item, now + CONFIRM_MS)
        if (!l.play) {
            pendingPlay = false
            pendingPlayUntil = now + CONFIRM_MS
        }
        if (!moved && l.play) return
        refreshLater()
        if (!l.play) press(Press.Kind.PLAY_PAUSE) { ma.pause(); leftPlaying = false }
        if (moved) press(Press.Kind.SEEK) { if (l.play) ma.seek(l.positionMs) else ma.cue(l.positionMs) }
    }

    override fun getState(): State {
        val now = SystemClock.elapsedRealtime()
        val q = ma.queue.value
        val items = ma.items.value
        val volume = volume(now)
        val builder = State.Builder()
            // The volume keys only once the speaker has said what its volume is: from nothing, a press set 5%.
            .setAvailableCommands(if (volume != null) COMMANDS else COMMANDS_WITHOUT_VOLUME)
            .setDeviceInfo(DEVICE)
            .setDeviceVolume(volume ?: 0)
            .setShuffleModeEnabled(q.shuffle)
            .setRepeatMode(
                when (q.repeat) {
                    "one" -> Player.REPEAT_MODE_ONE
                    "all" -> Player.REPEAT_MODE_ALL
                    else -> Player.REPEAT_MODE_OFF
                },
            )
        // The phone's songs until the speaker holds them: the first of them is starting there.
        local?.let { l ->
            return builder
                .setPlaylist(l.items.mapIndexed { i, m -> MediaItemData.Builder("local-$i").setMediaItem(m).build() })
                .setCurrentMediaItemIndex(l.index)
                .setContentPositionMs(l.positionMs)
                .setPlayWhenReady(l.play, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
                .setPlaybackState(if (l.sending && l.play) Player.STATE_BUFFERING else Player.STATE_READY)
                .build()
        }
        if (items.isEmpty()) {
            return builder.setPlaybackState(Player.STATE_IDLE).setPlayWhenReady(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST).build()
        }
        val index = items.indexOfFirst { it.id == q.itemId }.takeIf { it >= 0 }
            ?: items.indexOfFirst { it.index == q.index }.takeIf { it >= 0 }
            ?: 0
        val positionNow = q.positionNow(now)
        // A seek or play shown until the speaker says the same, goes elsewhere, or a while passes.
        pendingSeek?.let { s ->
            val there = q.itemId == s.itemId && abs(positionNow - s.positionMs) < SEEK_TOLERANCE_MS
            val elsewhere = q.itemId != s.from && q.itemId != s.itemId
            if (now > s.until || there || elsewhere) pendingSeek = null
        }
        pendingPlay?.let { p -> if (now > pendingPlayUntil || p == q.playing) pendingPlay = null }
        val seek = pendingSeek
        val playWhenReady = pendingPlay ?: q.playing
        val shownIndex = seek?.let { s -> items.indexOfFirst { it.id == s.itemId }.takeIf { it >= 0 } } ?: index
        val duration = items[shownIndex].durationMs
        val position = (seek?.positionMs ?: positionNow).let { if (duration > 0) it.coerceIn(0, duration) else it.coerceAtLeast(0) }
        return builder
            .setPlaylist(items.map { item ->
                MediaItemData.Builder(item.id)
                    .setMediaItem(mediaItemOf(item))
                    .setDurationUs(if (item.durationMs > 0) item.durationMs * 1000 else C.TIME_UNSET)
                    .setIsSeekable(true)
                    .build()
            })
            .setCurrentMediaItemIndex(shownIndex)
            .setContentPositionMs(
                if (seek == null && q.playing) PositionSupplier.getExtrapolating(position, 1f) else PositionSupplier.getConstant(position),
            )
            .setPlayWhenReady(playWhenReady, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            // Asked to play and not playing yet: the speaker is starting.
            .setPlaybackState(if (playWhenReady && !q.playing) Player.STATE_BUFFERING else Player.STATE_READY)
            .build()
    }

    /** The speaker's volume, 0 to 100, as shown: one just set until the speaker says the same (or a while passes); null if it's never said. */
    private fun volume(now: Long): Int? {
        val known = ma.status.value.volume?.let { (it * 100).roundToInt() }
        volumeWanted?.let { w -> if (now > volumeUntil || w == known) volumeWanted = null }
        return volumeWanted ?: known
    }

    private fun CastMedia.matches(uri: String?): Boolean = uri != null &&
        (MusicAssistant.sameMedia(uri, url) || fallbackUrl?.let { MusicAssistant.sameMedia(uri, it) } == true)

    /**
     * The song handed over that a new row at [uri] is: one no row has yet, or whose row has left the
     * queue (taken out and added again from Music Assistant's own app). A second row of the same
     * song is a copy, as each stands for itself. Called holding [handed].
     */
    private fun handedFor(uri: String?): MediaItem? {
        val same = handed.filter { it.first.matches(uri) }.map { it.second }
        same.firstOrNull { song -> itemsById.values.none { it === song } }?.let { return it }
        val here = ma.items.value.mapTo(hashSetOf()) { it.id }
        same.firstOrNull { song -> itemsById.none { (id, item) -> item === song && id in here } }?.let { song ->
            itemsById.values.removeAll { it === song }
            return song
        }
        return same.firstOrNull()?.buildUpon()?.build()
    }

    /** [item] as the phone shows it: as handed over, or a YouTube song, or as MA describes it. */
    private fun mediaItemOf(item: MaItem): MediaItem = synchronized(handed) {
        itemsById.getOrPut(item.id) {
            val uri = item.uri
            handedFor(uri) ?: item.youTubeId?.let { id ->
                Song(
                    videoId = id,
                    title = item.title,
                    artist = item.artist,
                    thumbnailUrl = item.imageUrl,
                    durationText = item.durationMs.takeIf { it > 0 }?.let { ms -> "%d:%02d".format(java.util.Locale.ROOT, ms / 60_000, ms / 1000 % 60) },
                    albumName = item.album,
                ).toMediaItem()
            } ?: MediaItem.Builder()
                .setMediaId(uri ?: item.id)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(item.title)
                        .setArtist(item.artist)
                        .setAlbumTitle(item.album)
                        .setArtworkUri(item.imageUrl?.let(Uri::parse))
                        .build(),
                )
                .build()
        }
    }

    /** [item] as the speaker should get it, or null if it can't be: the cast ended meanwhile, say, which is no reason to crash. */
    private suspend fun prepared(item: MediaItem, lookUpNow: Boolean): CastMedia? = try {
        if (Cast.phoneOnly(item)) null else prepare(item, lookUpNow)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (com.opentune.data.download.spokenDownload(item.mediaId)) Log.w(TAG, "Could not cast spoken audio")
        else Log.w(TAG, "couldn't cast ${item.mediaId}", e)
        null
    }

    /** A song of the queue as shown: the speaker's [id] for it, or null for one it hasn't said it holds yet. */
    private class Row(val id: String?, val item: MediaItem)

    /**
     * The song shown at [index]. Commands go by the songs as shown: the speaker's own list may
     * have changed since, and the indices then point at other songs, or none. One changed or
     * added while other changes are on their way is shown under a passing id, and is known by
     * its item instead.
     */
    private fun rowAt(index: Int): Row? {
        val timeline = currentTimeline
        if (index !in 0 until timeline.windowCount) return null
        val window = timeline.getWindow(index, Timeline.Window())
        val id = (window.uid as? String)?.takeIf { uid -> ma.items.value.any { it.id == uid } }
            ?: synchronized(handed) { itemsById.entries.firstOrNull { it.value === window.mediaItem }?.key }
        return Row(id, window.mediaItem)
    }

    /** The speaker's queue item for [row]; one just added is looked for there. */
    private suspend fun idOf(row: Row): String? {
        if (row.id != null) return row.id
        ma.reload()
        return ma.items.value.singleOrNull { mediaItemOf(it) === row.item }?.id
    }

    /**
     * The speaker's row for each song handed over that it holds. Of a song sent twice, one row
     * short, it can't be said which is missing: neither is given.
     */
    private fun rowIds(): Map<MediaItem, String> {
        val rows = ma.items.value
        val ids = java.util.IdentityHashMap<MediaItem, String>()
        for (row in rows) ids[mediaItemOf(row)] = row.id
        synchronized(handed) {
            for ((media, item) in handed) {
                val sent = handed.count { (other, song) -> other.url == media.url && song !in removed }
                if (sent > 1 && rows.count { media.matches(it.uri) } != sent) ids.remove(item)
            }
        }
        return ids
    }

    /** [items] as they are now: their details may have been replaced since they were noted. */
    private fun latest(items: List<MediaItem>) = synchronized(handed) { items.map { replacements[it] ?: it } }

    /** Reads the speaker's queue, trying again if it can't be read. */
    private suspend fun readAgain(): Boolean {
        repeat(READ_TRIES) { i ->
            if (ma.reload()) return true
            if (i < READ_TRIES - 1) kotlinx.coroutines.delay(READ_GAP_MS)
        }
        return false
    }

    private fun run(block: suspend () -> Unit): ListenableFuture<*> = scope.future { block() }

    /**
     * Runs [block], a change to the speaker's queue, once those before it are done: they go by
     * places in it. Removals go by id, so any number of them go together, also while songs are
     * still being handed over; what goes by place waits for those.
     */
    private fun edit(removal: Boolean = false, block: suspend () -> Unit): ListenableFuture<*> {
        edits.removeAll { !it.job.isActive }
        // A skip pressed before it comes first: "next" is then after another song.
        val before = edits.filterNot { removal && it.removal }.map { it.job } +
            underWay().filter { it.kind == Press.Kind.SKIP }.map { it.job }
        val job = scope.async {
            before.joinAll()
            if (!removal) handing?.join()
            block()
        }
        edits += Edit(job, removal)
        // Shown as asked until the speaker's list has it, which the last change to finish reads: from
        // one read before, the next command's place in the queue could be another song's.
        return run {
            job.join()
            if (edits.none { it.job.isActive }) {
                editRevision = ma.itemsRevision
                ma.reload()
            }
        }
    }

    /**
     * Runs [block], a press on the player, once those before it are done: they reach the speaker
     * one at a time, in the order made. A [skip] waits for the changes on their way to the
     * speaker's queue as well; while songs are still being handed over, which those wait for, only
     * for a moment, longer if it [needs] them: a press isn't held up by a slow hand-off.
     */
    private fun press(kind: Press.Kind, needs: Boolean = false, block: suspend (Press) -> Unit): ListenableFuture<*> {
        val earlier = underWay()
        if (earlier.isEmpty()) {
            leftPlaying = null
            unsure = false
        }
        val pause = pausing
        val mine = Press(kind)
        if (kind == Press.Kind.PLAY_PAUSE) lastPlayPause = mine
        val changes = if (kind == Press.Kind.SKIP) edits.map { it.job } else emptyList()
        val patient = handing?.isActive != true
        val until = SystemClock.elapsedRealtime() + if (needs) NEEDS_WAIT_MS else EDITS_WAIT_MS
        mine.job = scope.async(start = CoroutineStart.LAZY) {
            earlier.forEach { it.job.join() }
            pause?.join()
            if (patient) changes.joinAll()
            else withTimeoutOrNull((until - SystemClock.elapsedRealtime()).coerceAtLeast(0)) { changes.joinAll() }
            if (mine.dropped) return@async
            mine.sending = true
            block(mine)
        }
        pressed += mine
        mine.job.start()
        return run { mine.job.join() }
    }

    private fun underWay(): List<Press> {
        pressed.removeAll { !it.job.isActive }
        return pressed.toList()
    }

    /** Forgets the presses still waiting that are [which]. */
    private fun drop(which: (Press) -> Boolean) {
        val out = underWay().filter { !it.sending && which(it) }
        // All marked first: one waiting for another goes on as that ends.
        out.forEach { it.dropped = true }
        out.forEach { it.job.cancel() }
    }

    /**
     * A skip made by [block], pressed on the song [from] (null: not known). Once the speaker has
     * moved on from that by itself, [moved] is done instead. Both say whether it plays now.
     */
    private fun skip(from: String?, moved: suspend () -> Boolean = { false }, needs: Boolean = false, block: suspend () -> Boolean): ListenableFuture<*> {
        val shown = pendingSeek
        val playing = pendingPlayUntil
        val to = skipTo
        return press(Press.Kind.SKIP, needs) {
            val stays = from != null && from != ma.queue.value.itemId
            val plays = if (stays) moved() else block()
            if (plays) leftPlaying = true
            else {
                // It goes nowhere: a drag meant for that song isn't made, and Play is a press to act on.
                // Nor is one meant for a later step from there, now a song short.
                if (skipTo == to || (!stays && skipIsStep)) skipTo = null
                if (pendingPlayUntil == playing && leftPlaying != true) pendingPlay = null
            }
            if (stays || !plays) {
                // Not shown there any longer: the speaker says where it is.
                if (pendingSeek === shown) pendingSeek = null
                invalidateState()
            }
        }
    }

    /** Whether the speaker is playing, or has been asked to and will be. */
    private fun willPlay(): Boolean = pendingPlay?.takeIf { SystemClock.elapsedRealtime() <= pendingPlayUntil } ?: ma.queue.value.playing

    /** Shows what was asked a little longer than the command takes, so the speaker can catch up. */
    private fun refreshLater() {
        handler.postDelayed({ invalidateState() }, CONFIRM_MS + 100)
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        local?.let { l ->
            // Played while held: they go over now. Pressed while they go over: applied once they're there.
            if (playWhenReady && !l.sending) startHandOff(l.items, l.index, l.positionMs) else local = l.copy(play = playWhenReady)
            return Futures.immediateVoidFuture()
        }
        // Playing, or a song just picked that will be: told to play, Music Assistant would start it over.
        if (playWhenReady && willPlay()) return Futures.immediateVoidFuture()
        pendingPlay = playWhenReady
        pendingPlayUntil = SystemClock.elapsedRealtime() + CONFIRM_MS
        refreshLater()
        // At once, whatever is under way; again in its turn, after a skip that started the speaker.
        if (!playWhenReady && underWay().isNotEmpty()) {
            pausing = scope.launch {
                if (underWay().any { it.sending }) unsure = true
                ma.pause()
            }
        }
        return press(Press.Kind.PLAY_PAUSE) {
            if (it !== lastPlayPause || (leftPlaying == playWhenReady && !unsure)) return@press
            // Before it's sent: a pause may pass it on its way.
            unsure = false
            // Told to play when a skip has started it, Music Assistant would start the song over.
            if (playWhenReady) ma.play() else ma.pause()
            leftPlaying = playWhenReady
        }
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        val position = if (positionMs == C.TIME_UNSET) 0 else positionMs.coerceAtLeast(0)
        local?.let { l ->
            val index = mediaItemIndex.coerceIn(0, l.items.lastIndex)
            when {
                !l.sending -> {
                    if (index != l.index) ma.clearHandOffPrompt()
                    local = l.copy(index = index, positionMs = position)
                }
                // Another song picked while they go over: they go again, from it.
                index != l.index -> startHandOff(l.items, index, position)
                else -> local = l.copy(positionMs = position)
            }
            return Futures.immediateVoidFuture()
        }
        val row = rowAt(mediaItemIndex) ?: return Futures.immediateVoidFuture()
        // The song shown: one just picked, before the speaker has said it moved, counts.
        val current = currentMediaItemIndex
        val playing = willPlay()
        val now = SystemClock.elapsedRealtime()
        // Where a skip goes on from; not known while an earlier one is on its way.
        val from = ma.queue.value.itemId.takeIf { underWay().none { it.kind == Press.Kind.SKIP } && pendingSeek == null }
        val skipping = underWay().any { it.kind == Press.Kind.SKIP }
        // The song a skip goes to, and the speaker hasn't said it's there: it may say any song on the way.
        val arriving = row.id == skipTo && (skipping || pendingSeek?.let { it.itemId == row.id && it.from != row.id } == true)
        pendingSeek = row.id?.let { PendingSeek(it, position, ma.queue.value.itemId, now + CONFIRM_MS) }
        // Another song starts, paused or not.
        if (mediaItemIndex != current) {
            skipTo = row.id
            skipIsStep = seekCommand in STEPS
            pendingPlay = true
            pendingPlayUntil = now + CONFIRM_MS
        }
        refreshLater()
        return when {
            // Paused: moved without starting it, as Music Assistant's seek would.
            mediaItemIndex == current -> {
                // Dragged on before the last place was asked for: only the new one counts.
                underWay().lastOrNull()?.takeIf { it.kind == Press.Kind.SEEK }?.let { last -> drop { it === last } }
                val shown = pendingSeek
                press(Press.Kind.SEEK) {
                    // On another song by now, or a skip is taking it to one, that one stays where it is.
                    if (row.id != null && !(arriving && skipTo == row.id) && (skipping || ma.queue.value.itemId !in setOf(row.id, from))) {
                        if (pendingSeek === shown) pendingSeek = null
                        invalidateState()
                        return@press
                    }
                    if (leftPlaying ?: playing) ma.seek(position) else ma.cue(position)
                }
            }
            seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> skip(from) { ma.next() }
            seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS || seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> skip(from, moved = { row.id?.let { ma.playItem(it, position) } == true }) { ma.previous() }
            else -> {
                // Picked from the queue. It takes the place of a skip or another song still waiting.
                drop { it.kind != Press.Kind.PLAY_PAUSE }
                lastPlayPause = null
                skip(from = null, needs = row.id == null) {
                    idOf(row)?.let { ma.playItem(it, position) } ?: false.also { Log.w(TAG, "the song picked isn't in the speaker's queue") }
                }
            }
        }
    }

    /**
     * The same songs described another way (which part of the phone's queue they're in): that's
     * the phone's own, and nothing for the speaker. Anything else goes as what's new and what's not.
     */
    override fun handleReplaceMediaItems(fromIndex: Int, toIndex: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        val old = (fromIndex until toIndex).map(::getMediaItemAt)
        if (old.map { it.mediaId } != mediaItems.map { it.mediaId }) return super.handleReplaceMediaItems(fromIndex, toIndex, mediaItems)
        fun now(item: MediaItem) = old.indexOfFirst { it === item }.takeIf { it >= 0 }?.let(mediaItems::get) ?: item
        synchronized(handed) {
            replacements.entries.forEach { it.setValue(now(it.value)) }
            old.forEachIndexed { i, item ->
                replacements[item] = mediaItems[i]
                if (history.remove(item)) history.add(mediaItems[i])
                if (tail.remove(item)) tail.add(mediaItems[i])
            }
            handed.replaceAll { (sent, item) -> sent to now(item) }
            itemsById.entries.forEach { it.setValue(now(it.value)) }
        }
        phoneItems = phoneItems?.map(::now)
        local?.let { l -> local = l.copy(items = l.items.map(::now)) }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        if (CarLibrary.keepsCurrentQueue(mediaItems)) return Futures.immediateVoidFuture()
        val index = if (startIndex == C.INDEX_UNSET) 0 else startIndex.coerceIn(0, (mediaItems.size - 1).coerceAtLeast(0))
        val position = if (startPositionMs == C.TIME_UNSET) 0 else startPositionMs
        // Something new picked while casting: it goes to the speaker, unless nothing's been sent yet.
        if (local?.sending == false) {
            ma.clearHandOffPrompt()
            if (mediaItems.isNotEmpty()) local = Local(mediaItems, index, position, play = false, sending = false)
        } else {
            startHandOff(mediaItems, index, position)
        }
        return Futures.immediateVoidFuture()
    }

    override fun handleAddMediaItems(index: Int, mediaItems: List<MediaItem>): ListenableFuture<*> {
        if (local?.sending != false && mediaItems.any(Cast::phoneOnly)) notifySkipped()
        val seen = identitySet().apply { addAll(phoneItems.orEmpty()) }
        val additions = mediaItems.map { if (seen.add(it)) it else it.buildUpon().build() }
        local?.let { l ->
            val at = index.coerceIn(0, l.items.size)
            val updated = l.items.toMutableList().apply { addAll(at, additions) }
            local = l.copy(
                items = updated,
                index = if (at <= l.index) l.index + mediaItems.size else l.index,
            )
            if (!l.sending) return Futures.immediateVoidFuture()
            phoneItems = updated
            // Among the songs already played, or past the ones sent: the phone's alone, as those are.
            val aside = if (at <= l.index) history else tail.takeIf { at > 0 && l.items[at - 1] in tail }
            if (aside != null) {
                aside.addAll(additions)
                return Futures.immediateVoidFuture()
            }
            return editHandedOver { insert(additions, l.items.drop(at), next = at == l.index + 1) }
        }
        // Songs already played put back in front (Up next laid out again): the speaker never let them
        // go, and would play them again as the next ones. On the phone they go back where they were.
        if (index <= currentMediaItemIndex) {
            val played = (0 until currentMediaItemIndex).mapTo(hashSetOf()) { getMediaItemAt(it).mediaId } +
                ma.items.value.takeWhile { it.id != (pendingSeek?.itemId ?: ma.queue.value.itemId) }.map { mediaItemOf(it).mediaId }
            if (additions.all { it.mediaId in played }) {
                val out = lastOut.filterTo(mutableListOf()) { item -> phoneItems.orEmpty().none { it === item } }
                val back = additions.mapNotNull { added -> out.firstOrNull { it.mediaId == added.mediaId }?.also { item -> out.removeAll { it === item } } }
                editPhone(emptyList(), back, currentMediaItem)
                return Futures.immediateVoidFuture()
            }
        }
        val next = index <= currentMediaItemIndex + 1
        val anchor = if (next) null else rowAt(index)
        editPhone(emptyList(), additions, anchor?.item, next)
        return edit { add(additions, next, anchor) }
    }

    /** A change to the songs going over, made here at once and there when they've all arrived. */
    private fun editHandedOver(block: suspend () -> Unit): ListenableFuture<*> = edit {
        if (revisionAtTransfer != null && readAgain()) block()
    }

    /** Adds [songs] to the speaker's queue: straight after the current one, or before the first of [following] it holds. */
    private suspend fun insert(songs: List<MediaItem>, following: List<MediaItem>, next: Boolean) {
        val ids = rowIds()
        // An ambiguous duplicate is unsafe to go by.
        val anchor = if (next) null else latest(following).firstNotNullOfOrNull { item -> ids[item]?.let { Row(it, item) } }
        add(latest(songs), next, anchor)
    }

    private suspend fun add(mediaItems: List<MediaItem>, next: Boolean, anchor: Row?) {
        val ready = mediaItems.mapNotNull { item ->
            prepared(item, false)?.also { sent -> synchronized(handed) { handed += sent to (replacements[item] ?: item) } }
        }
        if (ready.isEmpty()) return
        if (anchor == null) {
            ma.add(ready, next)
            return
        }

        // MA can only append or play next. The appended songs may be beyond the visible page.
        // Read first: a change just before this one moved the places last read.
        if (!readAgain()) Log.w(TAG, "couldn't read the queue before adding to it")
        val target = idOf(anchor)
        val before = ma.items.value
        val at = before.firstOrNull { it.id == target }?.index
        val end = maxOf(ma.queue.value.count, (before.lastOrNull()?.index ?: -1) + 1)
        if (!ma.add(ready, next = false)) return
        if (at == null || at >= end) return

        // Check the original anchor and read one extra row to detect concurrent appends.
        // For a distant tail, avoid downloading every intervening song.
        val added = if (end - at <= before.size) {
            val rows = ma.readItems(at, end - at + ready.size + 1) ?: return
            if (rows.firstOrNull()?.id != target) return
            rows.drop(end - at)
        } else {
            if (ma.readItems(at, 1)?.singleOrNull()?.id != target) return
            ma.readItems(end, ready.size + 1) ?: return
        }
        if (added.size != ready.size) return
        val seen = before.mapTo(mutableSetOf()) { it.id }
        for ((i, item) in added.withIndex()) {
            if (item.index != end + i || !seen.add(item.id) || !ready[i].matches(item.uri)) return
        }
        moveAll(added.map { it.id }, at - end)
    }

    override fun handleRemoveMediaItems(fromIndex: Int, toIndex: Int): ListenableFuture<*> {
        local?.let { l ->
            val left = l.items.filterIndexed { i, _ -> i !in fromIndex until toIndex }
            if (l.sending) phoneItems = left
            local = if (left.isEmpty()) {
                null
            } else {
                l.copy(
                    items = left,
                    index = when {
                        l.index >= toIndex -> l.index - (toIndex - fromIndex)
                        l.index >= fromIndex -> fromIndex.coerceAtMost(left.lastIndex)
                        else -> l.index
                    },
                )
            }
            if (!l.sending) return Futures.immediateVoidFuture()
            val out = l.items.subList(fromIndex, toIndex).toList()
            return editHandedOver {
                val ids = rowIds()
                latest(out).forEach { item -> ids[item]?.let { takeOut(it, item) } }
            }
        }
        val rows = (fromIndex until toIndex).mapNotNull(::rowAt)
        // The speaker keeps the ones it has played, so the phone does too.
        val held = ma.items.value.map { it.id }
        val played = held.take(held.indexOf(ma.queue.value.itemId) + 1)
        lastOut = rows.filter { it.id !in played }.map { it.item }
        editPhone(lastOut, emptyList(), null)
        return edit(removal = rows.all { it.id != null }) { rows.forEach { row -> idOf(row)?.let { takeOut(it, row.item) } } }
    }

    private suspend fun takeOut(id: String, item: MediaItem) {
        synchronized(handed) { removed.add(item) }
        ma.remove(id)
    }

    override fun handleMoveMediaItems(fromIndex: Int, toIndex: Int, newIndex: Int): ListenableFuture<*> {
        val shift = newIndex - fromIndex
        local?.let { l ->
            val moved = l.items.subList(fromIndex, toIndex).toList()
            val items = l.items.toMutableList()
            repeat(moved.size) { items.removeAt(fromIndex) }
            items.addAll(newIndex.coerceIn(0, items.size), moved)
            val current = l.items[l.index]
            local = l.copy(items = items, index = items.indexOfFirst { it === current }.coerceAtLeast(0))
            if (!l.sending) return Futures.immediateVoidFuture()
            phoneItems = items
            val at = items.indexOfFirst { it === moved.first() }
            val now = items.indexOfFirst { it === current }
            // Out of the songs played, or up from past the ones sent: the speaker doesn't have these yet.
            val unsent = moved.filter { it in history || it in tail }
            if (unsent.size == moved.size) {
                if (at <= now || items[at - 1] in tail) {
                    // Still not among the ones sent, though maybe on the other side of them.
                    moved.forEach { history.remove(it); tail.remove(it) }
                    (if (at <= now) history else tail).addAll(moved)
                    return Futures.immediateVoidFuture()
                }
                moved.forEach { history.remove(it); tail.remove(it) }
                return editHandedOver { insert(moved, items.drop(at + moved.size), next = at == now + 1) }
            }
            val crossed = (if (shift < 0) l.items.subList(newIndex, fromIndex) else l.items.subList(toIndex, toIndex + shift)).toList()
            return editHandedOver {
                val ids = rowIds()
                val distance = latest(crossed).count { it in ids }
                moveAll(latest(moved).mapNotNull(ids::get), if (shift < 0) -distance else distance)
            }
        }
        val rows = (fromIndex until toIndex).mapNotNull(::rowAt)
        val moved = rows.map { it.item }
        editPhone(moved, moved, rowAt(if (shift < 0) newIndex else toIndex + shift)?.item)
        return edit { moveAll(rows.mapNotNull { idOf(it) }, shift) }
    }

    /** Moves [ids] [shift] places, one at a time keeping their order: the last first when moving later, the first first when earlier. */
    private suspend fun moveAll(ids: List<String>, shift: Int) {
        // To Music Assistant, none is "play it next", not "leave it".
        if (shift == 0) return
        (if (shift > 0) ids.reversed() else ids).forEach { ma.move(it, shift) }
    }

    override fun handleSetShuffleModeEnabled(shuffleModeEnabled: Boolean): ListenableFuture<*> = run { ma.shuffle(shuffleModeEnabled) }

    override fun handleSetRepeatMode(repeatMode: Int): ListenableFuture<*> = run {
        ma.repeat(
            when (repeatMode) {
                Player.REPEAT_MODE_ONE -> "one"
                Player.REPEAT_MODE_ALL -> "all"
                else -> "off"
            },
        )
    }

    override fun handleSetDeviceVolume(deviceVolume: Int, flags: Int): ListenableFuture<*> = setVolume(deviceVolume)

    override fun handleIncreaseDeviceVolume(flags: Int): ListenableFuture<*> =
        volume(SystemClock.elapsedRealtime())?.let { setVolume(it + VOLUME_STEP) } ?: Futures.immediateVoidFuture()

    override fun handleDecreaseDeviceVolume(flags: Int): ListenableFuture<*> =
        volume(SystemClock.elapsedRealtime())?.let { setVolume(it - VOLUME_STEP) } ?: Futures.immediateVoidFuture()

    /**
     * Sets the speaker's volume to [level], 0 to 100. Presses quicker than the speaker answers
     * add up, each from the last one's level, and only the latest is sent once one is on its way.
     */
    private fun setVolume(level: Int): ListenableFuture<*> {
        volumeWanted = level.coerceIn(0, 100)
        volumeUntil = SystemClock.elapsedRealtime() + CONFIRM_MS
        if (volumeJob?.isActive != true) {
            volumeJob = scope.launch {
                var sent: Int? = null
                while (true) {
                    val wanted = volumeWanted?.takeIf { it != sent } ?: break
                    ma.setVolume(wanted / 100f)
                    sent = wanted
                }
            }
        }
        return Futures.immediateVoidFuture()
    }

    override fun handlePrepare(): ListenableFuture<*> = Futures.immediateVoidFuture()

    override fun handleStop(): ListenableFuture<*> = handleSetPlayWhenReady(false)

    override fun handleRelease(): ListenableFuture<*> {
        // The hand-off too: songs still going over would land after the cast has ended.
        ma.clearHandOffPrompt()
        scope.cancel()
        handler.removeCallbacksAndMessages(null)
        return Futures.immediateVoidFuture()
    }

    internal companion object {
        private const val TAG = "Cast"
        /** How many of the phone's songs, from the current one, go to the speaker. */
        const val HAND_OFF_MAX = 50
        /** How long the phone's songs are shown while the speaker hasn't taken them up. */
        const val HAND_OFF_GIVE_UP_MS = 30_000L
        /** How long a command is shown before the speaker's own word is taken over it: an Echo Show takes seconds to start. */
        const val CONFIRM_MS = 10_000L
        /** How near the speaker's place must be to a seek's to take the seek as done. */
        const val SEEK_TOLERANCE_MS = 2_000L
        const val VOLUME_STEP = 5
        /** How often, and how far apart, the speaker's queue is read again when it can't be. */
        const val READ_TRIES = 3
        const val READ_GAP_MS = 500L
        /** How long a press waits for changes to the queue that wait for a hand-off. */
        const val EDITS_WAIT_MS = 3_000L
        /** ...and one on a song those are still adding. */
        const val NEEDS_WAIT_MS = HAND_OFF_GIVE_UP_MS
        private val STEPS = setOf(Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM)

        val DEVICE: DeviceInfo = DeviceInfo.Builder(DeviceInfo.PLAYBACK_TYPE_REMOTE).setMinVolume(0).setMaxVolume(100).build()

        val COMMANDS: Player.Commands = Player.Commands.Builder()
            .addAll(
                Player.COMMAND_PLAY_PAUSE,
                Player.COMMAND_PREPARE,
                Player.COMMAND_STOP,
                Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS,
                Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT,
                Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SET_SHUFFLE_MODE,
                Player.COMMAND_SET_REPEAT_MODE,
                Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE,
                Player.COMMAND_GET_METADATA,
                Player.COMMAND_SET_MEDIA_ITEM,
                Player.COMMAND_CHANGE_MEDIA_ITEMS,
                Player.COMMAND_GET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_RELEASE,
            )
            .build()

        val COMMANDS_WITHOUT_VOLUME: Player.Commands = COMMANDS.buildUpon()
            .removeAll(
                Player.COMMAND_GET_DEVICE_VOLUME,
                Player.COMMAND_SET_DEVICE_VOLUME_WITH_FLAGS,
                Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS,
            )
            .build()
    }
}
