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

    /** The songs handed over, as sent and as the phone had them, to show them as themselves. */
    private val handed = ArrayList<Pair<CastMedia, MediaItem>>()
    private val itemsById = HashMap<String, MediaItem>()
    private val handler = Handler(Looper.getMainLooper())

    internal data class PhoneQueue(val items: List<MediaItem>, val index: Int)
    private var original: PhoneQueue? = null
    // Null until the speaker accepted the transfer. Wait for a full read after that point.
    private var revisionAtTransfer: Int? = null

    /** Replace just the range sent to the speaker. A joined speaker has no phone range to replace. */
    internal fun queueForPhone(): PhoneQueue? {
        local?.let { return PhoneQueue(it.items, it.index) }
        val sent = original ?: return null
        val at = currentMediaItemIndex
        if (at !in 0 until mediaItemCount) return null
        // The first song can start while the rest are still being sent.
        if (revisionAtTransfer == null || revisionAtTransfer == ma.itemsRevision) {
            val index = sent.index + at
            return sent.copy(index = index).takeIf { sent.items.getOrNull(index)?.mediaId == currentMediaItem?.mediaId }
        }
        val shown = (0 until mediaItemCount).map(::getMediaItemAt)
        val index = sent.index + shown.take(at).count { it.localConfiguration != null }
        val items = sent.items.take(sent.index) + shown.filter { it.localConfiguration != null } +
            sent.items.drop(sent.index + HAND_OFF_MAX)
        return PhoneQueue(items, index)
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
    private fun startHandOff(items: List<MediaItem>, index: Int, positionMs: Long) {
        if (items.isEmpty()) return
        ma.clearHandOffPrompt()
        val at = index.coerceIn(0, items.lastIndex)
        revisionAtTransfer = null
        original = PhoneQueue(items, at)
        local = Local(items, at, positionMs, play = true, sending = true, before = ma.queue.value.itemId)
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
                    synchronized(handed) { handed += media to item }
                    emit(media)
                }
            }
            if (ma.handOff(ready, positionMs)) {
                // A failed refresh can recover on the next queue event or deferred edit.
                revisionAtTransfer = ma.itemsRevision
                ma.reload()
            }
        }
        refreshLater()
    }

    /**
     * Lets the phone's songs go once the speaker holds them (or after a while, if it never takes
     * them up), and applies what was pressed while they went over.
     */
    private fun settle() {
        val l = local?.takeIf { it.sending } ?: return
        val since = l.since ?: return
        val q = ma.queue.value
        val now = SystemClock.elapsedRealtime()
        val item = q.itemId
        val playing = ma.items.value.firstOrNull { it.id == item }
        // The speaker may already have advanced to another song from this hand-off.
        val arrived = item != null && item != l.before && playing != null &&
            mediaItemOf(playing).let { shown -> synchronized(handed) { handed.any { it.second === shown } } }
        if (!arrived && now - since <= HAND_OFF_GIVE_UP_MS) return
        local = null
        if (!arrived) {
            original = null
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
        scope.launch {
            if (!l.play) ma.pause()
            if (moved) if (l.play) ma.seek(l.positionMs) else ma.cue(l.positionMs)
        }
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

    /** [item] as the phone shows it: as handed over, or a YouTube song, or as MA describes it. */
    private fun mediaItemOf(item: MaItem): MediaItem = synchronized(handed) {
        itemsById.getOrPut(item.id) {
            val uri = item.uri
            handed.firstOrNull { (sent, song) ->
                sent.matches(uri) && itemsById.values.none { it === song }
            }?.second ?: item.youTubeId?.let { id ->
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
        Log.w(TAG, "couldn't cast ${item.mediaId}", e)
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
        val id = window.uid as? String ?: synchronized(handed) { itemsById.entries.firstOrNull { it.value === window.mediaItem }?.key }
        return Row(id, window.mediaItem)
    }

    /** The speaker's queue item for [row]; one just added is looked for there. */
    private suspend fun idOf(row: Row): String? {
        if (row.id != null) return row.id
        ma.reload()
        return ma.items.value.singleOrNull { mediaItemOf(it) === row.item }?.id
    }

    // A skipped song shifts the following indices. Match occurrences in the pre-edit list
    // to the speaker's rows in order. If a duplicate disappeared we cannot tell which one.
    private fun handedIds(before: Local, indices: IntRange): List<String> {
        val sent = (before.index until minOf(before.index + HAND_OFF_MAX, before.items.size))
            .groupBy { before.items[it].mediaId }
        val received = ma.items.value.groupBy { mediaItemOf(it).mediaId }
        return indices.mapNotNull { index ->
            val key = before.items[index].mediaId
            val positions = sent[key] ?: return@mapNotNull null
            val rows = received[key] ?: return@mapNotNull null
            if (positions.size != rows.size) return@mapNotNull null
            rows.getOrNull(positions.indexOf(index))?.id
        }
    }

    private fun run(block: suspend () -> Unit): ListenableFuture<*> = scope.future { block() }

    /**
     * Runs [block], a change to the speaker's queue, once those before it are done: they go by
     * places in it. Removals go by id, so any number of them go together.
     */
    private fun edit(removal: Boolean = false, block: suspend () -> Unit): ListenableFuture<*> {
        edits.removeAll { !it.job.isActive }
        val before = edits.filterNot { removal && it.removal }.map { it.job }
        val job = scope.async {
            before.joinAll()
            block()
        }
        edits += Edit(job, removal)
        // Shown as asked until the speaker's list has it, which the last change to finish reads: from
        // one read before, the next command's place in the queue could be another song's.
        return run {
            job.join()
            if (edits.none { it.job.isActive }) ma.reload()
        }
    }

    /** Runs [block] once the changes on their way to the speaker's queue are done. */
    private fun afterEdits(block: suspend () -> Unit): ListenableFuture<*> {
        val before = edits.map { it.job }
        return run {
            before.joinAll()
            block()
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
        return run { if (playWhenReady) ma.play() else ma.pause() }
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
        pendingSeek = row.id?.let { PendingSeek(it, position, ma.queue.value.itemId, now + CONFIRM_MS) }
        refreshLater()
        return when {
            // Paused: moved without starting it, as Music Assistant's seek would.
            mediaItemIndex == current -> run { if (playing) ma.seek(position) else ma.cue(position) }
            seekCommand == Player.COMMAND_SEEK_TO_NEXT || seekCommand == Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> afterEdits { ma.next() }
            seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS || seekCommand == Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> afterEdits { ma.previous() }
            else -> {
                // Picked from the queue: it starts there, paused or not.
                pendingPlay = true
                pendingPlayUntil = now + CONFIRM_MS
                afterEdits { idOf(row)?.let { ma.playItem(it, position) } ?: Log.w(TAG, "the song picked isn't in the speaker's queue") }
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
            handed.replaceAll { (sent, item) -> sent to now(item) }
            itemsById.entries.forEach { it.setValue(now(it.value)) }
        }
        local?.let { l -> local = l.copy(items = l.items.map(::now)) }
        return Futures.immediateVoidFuture()
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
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
        local?.let { l ->
            val at = index.coerceIn(0, l.items.size)
            local = l.copy(
                items = l.items.toMutableList().apply { addAll(at, mediaItems) },
                index = if (at <= l.index) l.index + mediaItems.size else l.index,
            )
            if (!l.sending) return Futures.immediateVoidFuture()
            val next = at <= l.index + 1
            return editHandedOver {
                val anchor = if (next || at == l.items.size) null else {
                    handedIds(l, at..at).singleOrNull()?.let { Row(it, l.items[at]) }
                }
                add(mediaItems, next, anchor)
            }
        }
        val next = index <= currentMediaItemIndex + 1
        val anchor = if (next) null else rowAt(index)
        return edit { add(mediaItems, next, anchor) }
    }

    /** A change to the songs going over, made here at once and there when they've all arrived. */
    private fun editHandedOver(block: suspend () -> Unit): ListenableFuture<*> = edit {
        handing?.join()
        if (revisionAtTransfer != null && ma.reload()) block()
    }

    private suspend fun add(mediaItems: List<MediaItem>, next: Boolean, anchor: Row?) {
        val ready = mediaItems.mapNotNull { item ->
            prepared(item, false)?.also { sent -> synchronized(handed) { handed += sent to item } }
        }
        if (ready.isEmpty()) return
        if (anchor == null) {
            ma.add(ready, next)
            return
        }

        // MA can only append or play next. The appended songs may be beyond the visible page.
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
            return if (l.sending) editHandedOver { handedIds(l, fromIndex until toIndex).forEach { ma.remove(it) } } else Futures.immediateVoidFuture()
        }
        val rows = (fromIndex until toIndex).mapNotNull(::rowAt)
        return edit(removal = rows.all { it.id != null }) { rows.mapNotNull { idOf(it) }.forEach { ma.remove(it) } }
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
            return if (l.sending) editHandedOver { moveAll(handedIds(l, fromIndex until toIndex), shift) } else Futures.immediateVoidFuture()
        }
        val rows = (fromIndex until toIndex).mapNotNull(::rowAt)
        return edit { moveAll(rows.mapNotNull { idOf(it) }, shift) }
    }

    /** Moves [ids] [shift] places, one at a time keeping their order: the last first when moving later, the first first when earlier. */
    private suspend fun moveAll(ids: List<String>, shift: Int) {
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
