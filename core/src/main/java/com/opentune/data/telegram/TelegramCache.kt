package com.opentune.data.telegram

import com.opentune.data.DebugLog as Log

/**
 * The songs the player has open or queued, by file. Their files are never deleted from the
 * cache while that lasts.
 */
class TelegramInUse {
    private val open = HashMap<String, Int>()
    @Volatile private var queued: Set<String> = emptySet()

    @Synchronized fun opened(uniqueId: String) { open[uniqueId] = (open[uniqueId] ?: 0) + 1 }
    @Synchronized fun closed(uniqueId: String) {
        val n = (open[uniqueId] ?: return) - 1
        if (n <= 0) open.remove(uniqueId) else open[uniqueId] = n
    }
    @Synchronized fun isOpen(uniqueId: String) = (open[uniqueId] ?: 0) > 0

    /** The queue now: the unique ids of the Telegram songs in it. */
    fun queue(uniqueIds: Set<String>) { queued = uniqueIds }

    @Synchronized fun all(): Set<String> = open.keys + queued
}

/**
 * Keeps what TDLib fetched for streaming within the listener's limits, with TDLib's own storage
 * management (optimizeStorage): the files of songs not played for the days chosen go, then the
 * least recently used until the total fits the size chosen. It runs at start, every few hours
 * while the app is open, and whenever a song changes and the total is over the limit.
 *
 * A file open or queued is never deleted: TDLib can be told to leave whole chats alone, so the
 * chats holding one are left out of that run (their other files wait for a run with nothing of
 * theirs in use), and files newer than an hour are left too. "Clear now" also deletes, one by
 * one, the files in those chats that aren't in use.
 */
class TelegramCache(
    private val client: TelegramClient,
    private val store: TelegramStore,
    private val inUse: TelegramInUse,
) {
    /** The chats holding a song open or queued. */
    fun chatsInUse(): Set<Long> = inUse.all().mapNotNull(store::track).flatMap { t -> t.refs.map { it.chatId } }.toSet()

    suspend fun size(): Long = client.storageSize()

    suspend fun overLimit(settings: TelegramCacheSettings = store.library.value.cache): Boolean =
        settings.limitMb > 0 && size() > settings.limitMb * MB

    /** One run within the limits set; answers the size kept, or null when it couldn't run. */
    suspend fun enforce(settings: TelegramCacheSettings = store.library.value.cache): Long? {
        if (settings.limitMb == 0 && settings.clearAfterDays == 0) return null
        val started = System.currentTimeMillis()
        return runCatching { client.optimizeStorage(request(settings, chatsInUse(), now = false)) }
            .onSuccess { Log.i(TAG, "Cache kept within its limits: ${it / MB} MB kept, ${System.currentTimeMillis() - started} ms") }
            .onFailure { Log.w(TAG, "Couldn't trim the cache (${it.javaClass.simpleName})") }
            .getOrNull()
    }

    /** Deletes every fetched file not in use; answers the size kept. */
    suspend fun clearNow(): Long {
        val busy = chatsInUse()
        val using = inUse.all()
        var kept = client.optimizeStorage(request(store.library.value.cache, busy, now = true))
        var deleted = 0
        if (busy.isNotEmpty()) {
            for (t in store.tracks) {
                if (t.uniqueId in using || t.refs.none { it.chatId in busy }) continue
                val ref = t.refs.first()
                val file = runCatching { client.message(ref.chatId, ref.messageId)?.media?.file }.getOrNull() ?: continue
                if (file.downloadedSize > 0 && file.canBeDeleted && file.uniqueId == t.uniqueId) {
                    runCatching { client.deleteFile(file.id) }.onSuccess { deleted++ }
                }
            }
            kept = size()
        }
        Log.i(TAG, "Cache cleared: ${kept / MB} MB kept for ${using.size} songs in use, $deleted more files deleted one by one")
        return kept
    }

    companion object {
        private const val TAG = "Telegram"
        const val MB = 1024L * 1024
        /** The limits offered, in MB; 0 is no limit. */
        val LIMITS_MB = listOf(512, 1024, 2048, 5120, 10240, 20480, 0)
        /** Auto-clear after this many days unused; 0 is never. */
        val CLEAR_AFTER_DAYS = listOf(0, 1, 7, 30, 90)
        /** Bigger than any phone: no size limit. TDLib takes up to 2^53. */
        const val UNLIMITED = 1L shl 50
        const val NEVER = Int.MAX_VALUE
        /** Files fetched within the last hour are left by the scheduled runs. */
        const val IMMUNITY_SECONDS = 3600

        /**
         * The optimizeStorage request for [settings]: audio, documents (music sent as files) and
         * their thumbnails, leaving out [excludeChats]. [now] is Clear now: everything else goes.
         */
        fun request(settings: TelegramCacheSettings, excludeChats: Collection<Long>, now: Boolean): TgStorageRequest = TgStorageRequest(
            sizeBytes = if (now) 0 else if (settings.limitMb > 0) settings.limitMb * MB else UNLIMITED,
            ttlSeconds = if (now) 0 else if (settings.clearAfterDays > 0) settings.clearAfterDays * 86_400 else NEVER,
            count = NEVER,
            immunitySeconds = if (now) 0 else IMMUNITY_SECONDS,
            fileTypes = listOf(TgFileType.AUDIO, TgFileType.DOCUMENT, TgFileType.THUMBNAIL),
            excludeChatIds = excludeChats.sorted(),
        )
    }
}
