package com.opentune.data.telegram

import com.opentune.data.SavedFile
import com.opentune.data.model.Song
import com.opentune.data.model.durationTextOf
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

/** Where a copy of a file sits: a message in a chat. */
@Serializable
data class TgRef(val chatId: Long, val messageId: Long, val date: Int = 0)

/**
 * One song from Telegram: one file, however many messages carry it ([refs], the first is the
 * one played). Its name is worked out from what Telegram and the file's tags say ([info]).
 */
@Serializable
data class TgTrack(
    /** Telegram's id for the file's content: the same for every copy, so a file posted twice is one song. */
    val uniqueId: String,
    val refs: List<TgRef>,
    val fileName: String,
    val mimeType: String = "",
    val size: Long = 0,
    val telegram: TrackInfo = TrackInfo(),
    /** The file's own tags, once read. */
    val tags: TrackInfo? = null,
    /** Tags were looked for (found or not), so the file isn't fetched for them again. */
    val tagsRead: Boolean = false,
    /** Telegram has an album cover thumbnail for it, not fetched yet. */
    val thumbnailPending: Boolean = false,
    /** Telegram's thumbnail and the file's own picture, as file:// uris of copies the app keeps. */
    val thumbArt: String? = null,
    val tagArt: String? = null,
    /** A cover found by matching the song's title, artist and length (Apple, Deezer, MusicBrainz), for songs with neither picture. */
    val matchedArt: String? = null,
    /** The catalogues gave a full answer for it, cover or not, so it isn't asked again. */
    val coverLooked: Boolean = false,
    /** When the first copy was posted, in epoch seconds: Recently added sorts by it. */
    val addedAt: Long = 0,
) {
    @Transient val info: TrackInfo = TelegramMetadata.merge(telegram, tags, fileName)
    val art: String? get() = TelegramMetadata.art(tagArt, thumbArt) ?: matchedArt
    val songId: String get() = TelegramStore.PREFIX + uniqueId

    fun toSong(): Song = Song(
        videoId = songId,
        title = info.title.orEmpty(),
        artist = info.artist ?: TelegramMetadata.UNKNOWN_ARTIST,
        thumbnailUrl = art,
        durationText = info.durationMs.takeIf { it > 0 }?.let(::durationTextOf),
        albumName = info.album,
        localDateAddedSeconds = addedAt,
    )
}

/** How far one search of a chat has got. [newest] is the newest message seen; [resumeFrom] where an unfinished first read goes on. */
@Serializable
data class ScanMark(val newest: Long = 0, val resumeFrom: Long = 0, val done: Boolean = false)

/** A chat picked as a music source. */
@Serializable
data class TgSource(
    val chatId: Long,
    val title: String,
    val kind: TgChatKind,
    val audio: ScanMark = ScanMark(),
    val documents: ScanMark = ScanMark(),
    /** When it was last read to the end, epoch ms; 0 before the first read finishes. */
    val syncedAt: Long = 0,
    /** Audio files in it the player can't play, by extension. */
    val skipped: Map<String, Int> = emptyMap(),
) {
    val scanned: Boolean get() = audio.done && documents.done
}

/** The Telegram cache's limits. [limitMb] 0 is no limit; [clearAfterDays] 0 is never. */
@Serializable
data class TelegramCacheSettings(val limitMb: Int = 2048, val clearAfterDays: Int = 0)

@Serializable
data class TelegramLibrary(
    val sources: List<TgSource> = emptyList(),
    val tracks: List<TgTrack> = emptyList(),
    val cache: TelegramCacheSettings = TelegramCacheSettings(),
)

/**
 * The Telegram library on this phone: the chats picked and the songs found in them, kept as one
 * JSON file in the app's no-backup storage (nothing in it signs in to anything). Duplicate files
 * are one song; a song goes when its last copy does.
 */
class TelegramStore(private val file: File?, private val scope: CoroutineScope?) {
    private val lock = Any()
    private val _library = MutableStateFlow(TelegramLibrary())
    val library: StateFlow<TelegramLibrary> = _library.asStateFlow()
    private var byId = HashMap<String, TgTrack>()
    private var byMessage = HashMap<Pair<Long, Long>, String>()
    private val saved = file?.let { SavedFile(it, "Telegram") }
    private var saving: Job? = null
    @Volatile private var loaded = file == null

    /** Reads the file once; later calls return at once. */
    fun load() {
        if (loaded) return
        synchronized(lock) {
            if (loaded) return
            val doc = saved?.read(TelegramLibrary()) { json.decodeFromString(TelegramLibrary.serializer(), it) } ?: TelegramLibrary()
            publish(doc)
            loaded = true
        }
    }

    val tracks: List<TgTrack> get() { load(); return _library.value.tracks }
    val sources: List<TgSource> get() { load(); return _library.value.sources }

    fun track(uniqueId: String): TgTrack? { load(); return synchronized(lock) { byId[uniqueId] } }
    fun trackAt(chatId: Long, messageId: Long): TgTrack? { load(); return synchronized(lock) { byMessage[chatId to messageId]?.let(byId::get) } }

    enum class Added { NEW_SONG, NEW_COPY, KNOWN }

    /**
     * Adds the song in [message] (which must carry playable media): a new song, another copy of
     * one already here, or nothing new.
     */
    fun add(message: TgMessage): Added {
        val media = message.media ?: return Added.KNOWN
        val unique = media.file.uniqueId.takeIf { it.isNotBlank() } ?: return Added.KNOWN
        val ref = TgRef(message.chatId, message.id, message.date)
        return edit { doc ->
            val existing = byId[unique]
            when {
                existing == null -> {
                    val track = TgTrack(
                        uniqueId = unique,
                        refs = listOf(ref),
                        fileName = media.fileName,
                        mimeType = media.mimeType,
                        size = media.file.length,
                        telegram = TelegramMetadata.fromTelegram(media),
                        thumbnailPending = media.thumbnail != null,
                        addedAt = message.date.toLong(),
                    )
                    doc.copy(tracks = doc.tracks + track) to Added.NEW_SONG
                }
                existing.refs.any { it.chatId == ref.chatId && it.messageId == ref.messageId } -> doc to Added.KNOWN
                else -> {
                    // The copy posted first stays the one played; the song dates from it.
                    val merged = existing.copy(refs = existing.refs + ref, addedAt = minOf(existing.addedAt, ref.date.toLong()).takeIf { it > 0 } ?: existing.addedAt)
                    doc.copy(tracks = doc.tracks.map { if (it.uniqueId == unique) merged else it }) to Added.NEW_COPY
                }
            }
        }
    }

    /** Takes these messages' copies away; answers the songs left with no copy, which are gone. */
    fun removeMessages(chatId: Long, messageIds: Collection<Long>): List<TgTrack> {
        val ids = messageIds.toHashSet()
        return removeRefs { it.chatId == chatId && it.messageId in ids }
    }

    /** Takes every copy in [chatId] away (the chat is no longer a source). */
    fun removeChat(chatId: Long): List<TgTrack> = removeRefs { it.chatId == chatId }

    /** Copies in [chatId] whose message wasn't [seen] on a full read of it. */
    fun removeUnseen(chatId: Long, seen: Set<Long>): List<TgTrack> = removeRefs { it.chatId == chatId && it.messageId !in seen }

    private fun removeRefs(gone: (TgRef) -> Boolean): List<TgTrack> = edit { doc ->
        val dropped = mutableListOf<TgTrack>()
        val kept = doc.tracks.mapNotNull { t ->
            if (t.refs.none(gone)) return@mapNotNull t
            val refs = t.refs.filterNot(gone)
            if (refs.isEmpty()) { dropped += t; null } else t.copy(refs = refs)
        }
        (if (dropped.isEmpty() && kept == doc.tracks) doc else doc.copy(tracks = kept)) to dropped
    }

    fun updateTrack(uniqueId: String, change: (TgTrack) -> TgTrack) {
        edit { doc -> doc.copy(tracks = doc.tracks.map { if (it.uniqueId == uniqueId) change(it) else it }) to Unit }
    }

    fun updateSource(chatId: Long, change: (TgSource) -> TgSource) {
        edit { doc -> doc.copy(sources = doc.sources.map { if (it.chatId == chatId) change(it) else it }) to Unit }
    }

    /**
     * The chats picked, in order. Chats still picked keep how far they were read; chats no longer
     * picked take their songs with them (answered, so their pictures can go too).
     */
    fun setSources(chats: List<TgChat>): List<TgTrack> {
        val keep = chats.map { it.id }.toSet()
        val gone = sources.filter { it.chatId !in keep }.flatMap { removeChat(it.chatId) }
        edit { doc ->
            val old = doc.sources.associateBy { it.chatId }
            doc.copy(sources = chats.map { c -> old[c.id]?.copy(title = c.title, kind = c.kind) ?: TgSource(c.id, c.title, c.kind) }) to Unit
        }
        return gone
    }

    fun setCache(settings: TelegramCacheSettings) = edit { doc -> doc.copy(cache = settings) to Unit }

    /** Empties the library (signing out). */
    fun clear() = edit { TelegramLibrary() to Unit }

    private fun <T> edit(change: (TelegramLibrary) -> Pair<TelegramLibrary, T>): T {
        load()
        val result = synchronized(lock) {
            val (doc, result) = change(_library.value)
            if (doc !== _library.value) {
                publish(doc)
                saved?.dirty = true
            }
            result
        }
        scheduleSave()
        return result
    }

    private fun publish(doc: TelegramLibrary) {
        byId = doc.tracks.associateByTo(HashMap()) { it.uniqueId }
        byMessage = HashMap<Pair<Long, Long>, String>().also { m -> doc.tracks.forEach { t -> t.refs.forEach { m[it.chatId to it.messageId] = t.uniqueId } } }
        _library.value = doc
    }

    private fun scheduleSave() {
        val s = saved ?: return
        if (!s.dirty) return
        val sc = scope ?: return flush()
        if (saving?.isActive == true) return
        saving = sc.launch { delay(SAVE_DELAY_MS); flush() }
    }

    /** Writes a change still waiting for its save. */
    fun flush() {
        saved?.flushIfDirty { synchronized(lock) { json.encodeToString(TelegramLibrary.serializer(), _library.value) } }
    }

    companion object {
        /** Telegram songs' ids: this, then the file's unique id. */
        const val PREFIX = "tg:"
        private const val SAVE_DELAY_MS = 1_500L
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    }
}
