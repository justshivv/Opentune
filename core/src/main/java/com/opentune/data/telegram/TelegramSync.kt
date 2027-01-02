package com.opentune.data.telegram

import com.opentune.data.DebugLog as Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps the Telegram library in step with the chats picked.
 *
 * A chat is first read to the end, a page at a time, newest first: its music messages, then its
 * documents (audio files sent as files). A first read cut short goes on where it stopped. After
 * that only what's newer than the newest message seen is read, at each start; while the app
 * runs, new, edited and deleted messages arrive as updates ([apply]). A full read ([sync] with
 * full) reads everything again and drops copies that are no longer there.
 */
class TelegramSync(
    private val client: TelegramClient,
    private val store: TelegramStore,
    private val pageSize: Int = 100,
    /** Songs whose last copy went, so their saved pictures can go too. */
    private val onGone: (List<TgTrack>) -> Unit = {},
) {
    /** How a read is going: the chat at hand, chats done of all, songs new so far, messages looked at. */
    data class Progress(val chat: String, val chatsDone: Int, val chats: Int, val newSongs: Int, val read: Int)

    /** What a read found. */
    data class Outcome(val newSongs: Int, val copies: Int, val skipped: Int, val removed: Int, val failed: Int)

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress.asStateFlow()
    private val running = Mutex()

    private var newSongs = 0
    private var copies = 0
    private var skipped = 0
    private var read = 0

    /** Reads every source chat as described above. A read already running is waited for first. */
    suspend fun sync(full: Boolean = false, only: Long? = null): Outcome = running.withLock {
        newSongs = 0; copies = 0; skipped = 0; read = 0
        var removed = 0
        var failed = 0
        val started = System.currentTimeMillis()
        val sources = store.sources.filter { only == null || it.chatId == only }
        try {
            sources.forEachIndexed { i, source ->
                _progress.value = Progress(source.title, i, sources.size, newSongs, read)
                try {
                    removed += syncChat(source, full, i, sources.size)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    failed++
                    Log.w(TAG, "A chat couldn't be read (${e.javaClass.simpleName}); it's tried again at the next sync")
                }
            }
        } finally {
            _progress.value = null
        }
        Log.i(TAG, "Sync of ${sources.size} chats: $newSongs new songs, $copies copies, $skipped skipped, $removed removed, $failed failed, ${System.currentTimeMillis() - started} ms")
        Outcome(newSongs, copies, skipped, removed, failed)
    }

    private suspend fun syncChat(source: TgSource, full: Boolean, index: Int, total: Int): Int {
        val fresh = full || !source.scanned
        // A read from the start counts the unplayable files afresh.
        if (fresh && source.audio.resumeFrom == 0L && source.documents.resumeFrom == 0L) store.updateSource(source.chatId) { it.copy(skipped = emptyMap()) }
        val seen = if (full) HashSet<Long>() else null
        val audioDone = pass(source, TgFilter.AUDIO, full, seen, index, total)
        val documentsDone = pass(source, TgFilter.DOCUMENT, full, seen, index, total)
        var removed = 0
        if (seen != null && audioDone && documentsDone) {
            val gone = store.removeUnseen(source.chatId, seen)
            removed = gone.size
            if (gone.isNotEmpty()) onGone(gone)
        }
        if (audioDone && documentsDone) store.updateSource(source.chatId) { it.copy(syncedAt = System.currentTimeMillis()) }
        return removed
    }

    /** One search of one chat; true once it has reached what was already known, or the end. */
    private suspend fun pass(source: TgSource, filter: TgFilter, full: Boolean, seen: MutableSet<Long>?, index: Int, total: Int): Boolean {
        val chatId = source.chatId
        val start = if (filter == TgFilter.AUDIO) source.audio else source.documents
        val mark = if (full) ScanMark() else start
        // Read before: only what's newer than the newest seen. Not yet read to the end: on from where it stopped.
        val stopAt = if (mark.done) mark.newest else 0L
        var from = if (mark.done) 0L else mark.resumeFrom
        var newest = mark.newest
        while (true) {
            val page = client.search(chatId, from, pageSize, filter)
            // No longer picked while it was being read: its songs are gone, and none are brought back.
            if (store.sources.none { it.chatId == chatId }) return false
            var reachedKnown = false
            for (message in page.messages) {
                if (stopAt > 0 && message.id <= stopAt) { reachedKnown = true; break }
                newest = maxOf(newest, message.id)
                seen?.add(message.id)
                take(message)
            }
            _progress.value = Progress(source.title, index, total, newSongs, read)
            from = page.nextFromMessageId
            if (reachedKnown || page.messages.isEmpty() || from == 0L) {
                setMark(chatId, filter, ScanMark(newest = newest, resumeFrom = 0, done = true))
                return true
            }
            // A first read keeps its place, so one cut short goes on from here.
            if (!mark.done) setMark(chatId, filter, ScanMark(newest = newest, resumeFrom = from, done = false))
        }
    }

    private fun setMark(chatId: Long, filter: TgFilter, mark: ScanMark) =
        store.updateSource(chatId) { if (filter == TgFilter.AUDIO) it.copy(audio = mark) else it.copy(documents = mark) }

    /** Keeps [message]'s song if it has one the player can play; counts it as skipped if it can't. */
    private fun take(message: TgMessage) {
        read++
        val media = message.media ?: return
        when (TelegramFormats.judge(media)) {
            TelegramFormats.Verdict.NOT_AUDIO -> Unit
            TelegramFormats.Verdict.UNSUPPORTED -> {
                skipped++
                val ext = TelegramFormats.extensionOf(media.fileName).ifEmpty { media.mimeType.substringAfter('/') }
                store.updateSource(message.chatId) { it.copy(skipped = it.skipped + (ext to (it.skipped[ext] ?: 0) + 1)) }
            }
            TelegramFormats.Verdict.PLAYABLE -> when (store.add(message)) {
                TelegramStore.Added.NEW_SONG -> newSongs++
                TelegramStore.Added.NEW_COPY -> copies++
                TelegramStore.Added.KNOWN -> Unit
            }
        }
    }

    /**
     * Applies one of TDLib's updates to the library: a new music message in a source chat is
     * added, an edited one follows its new file, a deleted one goes. True when the library changed.
     *
     * A new message doesn't move the newest-seen mark: a message missed while the app was closed
     * would be skipped by the next start's read otherwise. That read meets the new one again
     * and finds it already kept.
     */
    fun apply(update: TgUpdate): Boolean {
        val sources = store.sources
        fun picked(chatId: Long) = sources.any { it.chatId == chatId }
        return when (update) {
            is TgUpdate.NewMessage -> {
                val m = update.message
                if (!picked(m.chatId) || m.media == null || TelegramFormats.judge(m.media) != TelegramFormats.Verdict.PLAYABLE) false
                else store.add(m) != TelegramStore.Added.KNOWN
            }
            is TgUpdate.ContentChanged -> {
                if (!picked(update.chatId)) return false
                val before = store.trackAt(update.chatId, update.messageId)
                val media = update.media?.takeIf { TelegramFormats.judge(it) == TelegramFormats.Verdict.PLAYABLE }
                if (before != null && media != null && before.uniqueId == media.file.uniqueId) return false
                val date = before?.refs?.firstOrNull { it.chatId == update.chatId && it.messageId == update.messageId }?.date ?: 0
                if (before != null) store.removeMessages(update.chatId, listOf(update.messageId)).takeIf { it.isNotEmpty() }?.let(onGone)
                if (media != null) store.add(TgMessage(update.chatId, update.messageId, date, media))
                before != null || media != null
            }
            is TgUpdate.Deleted -> {
                if (!picked(update.chatId)) return false
                val gone = store.removeMessages(update.chatId, update.messageIds)
                if (gone.isNotEmpty()) onGone(gone)
                true
            }
            else -> false
        }
    }

    private companion object {
        const val TAG = "Telegram"
    }
}
