package com.opentune.data.telegram

import android.content.Context
import android.net.Uri
import android.os.Build
import com.opentune.data.DataPolicy
import com.opentune.data.DebugLog as Log
import com.opentune.data.KeystoreSealer
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch

/**
 * Telegram as a music source: the listener signs in with their own API ID and hash, picks chats,
 * and the music in them becomes a library that streams from Telegram as it plays, within a cache
 * of the size they choose. Read-only: see [TelegramClient] for what is ever asked of Telegram.
 *
 * Only the phone app has a Telegram client (TDLib); it sets [clientFactory] before [init]. On
 * the TV and the watch the state stays [TelegramState.Unavailable].
 *
 * Songs are [com.opentune.data.model.Song]s whose id is [TelegramStore.PREFIX] and the file's
 * unique id, so a file posted twice is one song, and likes, playlists and history keep it
 * whichever copy plays. They play from `telegram://<chatId>/<messageId>` ([uriOf]).
 */
object Telegram {
    private const val TAG = "Telegram"
    const val SCHEME = "telegram"
    /** How often the cache is brought within its limits while the app is open. */
    private const val CACHE_EVERY_MS = 6 * 60 * 60 * 1000L
    /** How long after signing in the cache is first tidied. */
    private const val CACHE_FIRST_MS = 60_000L
    /** A file the player let go of is fetched no further after this, unless it's opened again. */
    private const val RELEASE_GRACE_MS = 15_000L
    /** The start of the next song readied ahead, when Data saver allows. */
    private const val AHEAD_BYTES = 1024L * 1024

    /** Makes the TDLib client; set by the phone app. */
    @Volatile var clientFactory: ((Context) -> TelegramClient)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var app: Context? = null
    private var session: TelegramSession? = null
    private var store: TelegramStore? = null
    private var syncer: TelegramSync? = null
    private var enricher: TelegramEnricher? = null
    private var files: TelegramFiles? = null
    private var reader: TelegramFileReader? = null
    private var cache: TelegramCache? = null
    val inUse = TelegramInUse()
    private var running: Job? = null

    private val unavailable = MutableStateFlow<TelegramState>(TelegramState.Unavailable)
    private val noProblem = MutableStateFlow<TelegramProblem?>(null)
    private val idle = MutableStateFlow(false)
    private val noConnection = MutableStateFlow<TgConnection?>(null)
    private val emptyLibrary = MutableStateFlow(TelegramLibrary())

    val state: StateFlow<TelegramState> get() = session?.state ?: unavailable
    val problem: StateFlow<TelegramProblem?> get() = session?.problem ?: noProblem
    val busy: StateFlow<Boolean> get() = session?.busy ?: idle
    val connection: StateFlow<TgConnection?> get() = session?.connection ?: noConnection
    val library: StateFlow<TelegramLibrary> get() = store?.library ?: emptyLibrary

    private val _syncing = MutableStateFlow<TelegramSync.Progress?>(null)
    /** A sync under way, chat by chat. */
    val syncing: StateFlow<TelegramSync.Progress?> = _syncing.asStateFlow()
    private val _reading = MutableStateFlow<TelegramEnricher.Progress?>(null)
    /** Tags being read, song by song. */
    val reading: StateFlow<TelegramEnricher.Progress?> = _reading.asStateFlow()
    private val _lastSync = MutableStateFlow<TelegramSync.Outcome?>(null)
    val lastSync: StateFlow<TelegramSync.Outcome?> = _lastSync.asStateFlow()

    fun init(context: Context) {
        val appContext = context.applicationContext
        if (app != null) return
        app = appContext
        val factory = clientFactory ?: return
        val root = File(appContext.noBackupFilesDir, "telegram")
        val s = TelegramStore(File(root.apply { mkdirs() }, "library.json"), scope)
        store = s
        val keys = TelegramKeys(appContext.getSharedPreferences(TelegramKeys.PREFS, Context.MODE_PRIVATE), KeystoreSealer("opentune.telegram.keys"))
        session = TelegramSession(
            scope = scope,
            factory = { factory(appContext) },
            keys = keys,
            root = File(root, "tdlib"),
            device = TelegramSession.Device(
                model = listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }.joinToString(" ").ifBlank { "Android" },
                system = "Android ${Build.VERSION.RELEASE}",
                appVersion = com.opentune.core.BuildConfig.VERSION_NAME,
                language = java.util.Locale.getDefault().language.ifBlank { "en" },
            ),
            onReady = ::ready,
            onSignedOut = ::signedOut,
        ).also { session -> scope.launch { s.load(); session.start() } }
    }

    private fun artDir(): File = File(app!!.noBackupFilesDir, "telegram/art")

    /** Signed in: wire up syncing, streaming and the cache, then catch up on what's new. */
    private fun ready(client: TelegramClient) {
        val s = store ?: return
        val gone: (List<TgTrack>) -> Unit = { enricher?.forget(it) }
        val f = TelegramFiles(client, s, gone)
        val r = TelegramFileReader(client)
        val sync = TelegramSync(client, s, onGone = gone)
        val e = TelegramEnricher(
            client, s, f, r, PlatformTagReader, artDir(), saving = DataPolicy::saving, playing = inUse::isOpen,
            coversOn = { com.opentune.data.settings.AppSettings.ui.value.albumCovers },
            findCover = { song, ms ->
                val url = com.opentune.data.covers.AlbumCovers.coverFor(song, ms)
                TelegramEnricher.CoverMatch(url, answered = url != null || com.opentune.data.covers.AlbumCovers.answered(song))
            },
        )
        files = f; reader = r; syncer = sync; enricher = e
        cache = TelegramCache(client, s, inUse)
        running?.cancel()
        running = scope.launch {
            launch { sync.progress.collect { _syncing.value = it } }
            launch { e.progress.collect { _reading.value = it } }
            launch { client.updates.collect { u -> if (sync.apply(u) && u is TgUpdate.NewMessage) launch { e.run() } } }
            // Tags put off for Data saver are read once it stops saving.
            launch { DataPolicy.now.filter { !it }.collect { e.run() } }
            launch {
                // Not beside the app's own start: it goes through every file, for seconds.
                delay(CACHE_FIRST_MS)
                while (true) {
                    cache?.enforce()
                    delay(CACHE_EVERY_MS)
                }
            }
            syncNow()
        }
    }

    private fun signedOut() {
        running?.cancel()
        running = null
        files = null; reader = null; syncer = null; enricher = null; cache = null
        store?.clear()
        store?.flush()
        app?.let { artDir().deleteRecursively() }
        _syncing.value = null; _reading.value = null; _lastSync.value = null
    }

    // ---- Signing in ------------------------------------------------------------------------

    fun connect(apiId: String, apiHash: String) = session?.connect(apiId, apiHash) ?: false
    fun submitPhone(phone: String) = session?.submitPhone(phone)
    fun submitCode(code: String) = session?.submitCode(code)
    fun submitPassword(password: String) = session?.submitPassword(password)
    fun resendCode() = session?.resendCode()
    fun useQrCode() = session?.useQrCode()
    fun dismissProblem() = session?.dismissProblem()
    /** Signs out of Telegram and deletes everything of it on the phone (also: start over during sign-in). */
    fun signOut() = session?.signOut()

    // ---- Sources and syncing ---------------------------------------------------------------

    /** The listener's chats, for picking sources: Saved Messages first. */
    suspend fun chats(): List<TgChat> {
        val c = session?.client ?: return emptyList()
        return c.chats(CHAT_LIMIT)
    }

    /** Makes [chats] the sources and reads the new ones. */
    fun setSources(chats: List<TgChat>) {
        val s = store ?: return
        val gone = s.setSources(chats)
        if (gone.isNotEmpty()) enricher?.forget(gone)
        Log.i(TAG, "Sources set: ${chats.size} chats")
        scope.launch { syncNow() }
    }

    /** Reads what's new in the sources ([full]: everything again), then the tags still to read. */
    suspend fun syncNow(full: Boolean = false) {
        val sync = syncer ?: return
        val outcome = sync.sync(full)
        _lastSync.value = outcome
        enricher?.run()
    }

    fun syncInBackground(full: Boolean = false) { scope.launch { syncNow(full) } }

    // ---- The library -----------------------------------------------------------------------

    fun isTelegram(id: String) = id.startsWith(TelegramStore.PREFIX)

    private fun uniqueIdOf(songId: String) = songId.removePrefix(TelegramStore.PREFIX)

    fun track(songId: String): TgTrack? = if (isTelegram(songId)) store?.track(uniqueIdOf(songId)) else null

    /** Where the player reads [songId] from; empty (failing the item) when the song is gone or Telegram isn't here. */
    fun uriOf(songId: String): Uri = track(songId)?.let(::uriOf) ?: Uri.EMPTY

    fun uriOf(track: TgTrack): Uri {
        val ref = track.refs.first()
        return Uri.Builder().scheme(SCHEME).encodedAuthority(ref.chatId.toString()).appendPath(ref.messageId.toString())
            .appendQueryParameter("u", track.uniqueId).build()
    }

    /** The chat, message and file a `telegram://` uri points at. */
    data class Target(val chatId: Long, val messageId: Long, val uniqueId: String?)

    fun parse(uri: Uri): Target? {
        if (uri.scheme != SCHEME) return null
        val chat = uri.encodedAuthority?.toLongOrNull() ?: return null
        val message = uri.pathSegments.firstOrNull()?.toLongOrNull() ?: return null
        return Target(chat, message, uri.getQueryParameter("u"))
    }

    // ---- Playback --------------------------------------------------------------------------

    /** What the player's data source reads with; null while Telegram isn't signed in. */
    class Streaming(val files: TelegramFiles, val reader: TelegramFileReader, val inUse: TelegramInUse, val released: (Int, String) -> Unit)

    fun streaming(): Streaming? {
        val f = files ?: return null
        val r = reader ?: return null
        return Streaming(f, r, inUse, ::released)
    }

    /** The player let go of a file: unless it opens it again soon, TDLib stops fetching the rest. */
    private fun released(fileId: Int, uniqueId: String) {
        val c = session?.client ?: return
        scope.launch {
            delay(RELEASE_GRACE_MS)
            if (!inUse.isOpen(uniqueId)) runCatching { c.cancelDownload(fileId) }
        }
    }

    /**
     * The queue changed: its Telegram songs' files are kept out of cache clearing, the cache is
     * trimmed if it's over its limit, and, unless Data saver says to save, the start of the next
     * Telegram song is fetched ahead.
     */
    fun onQueue(ids: List<String>, playing: String?, next: String?) {
        if (store == null) return
        val tg = ids.filter(::isTelegram)
        val before = inUse.all()
        inUse.queue(tg.map(::uniqueIdOf).toSet())
        if (tg.isEmpty() && before.isEmpty()) return
        scope.launch {
            cache?.let { if (runCatching { it.overLimit() }.getOrDefault(false)) it.enforce() }
            if (next == null || !isTelegram(next) || next == playing) return@launch
            if (DataPolicy.saving()) return@launch
            val t = track(next) ?: return@launch
            val f = files ?: return@launch
            runCatching {
                val file = f.locate(t).file
                if (!file.complete && file.downloadedPrefix < AHEAD_BYTES) {
                    session?.client?.download(file.id, 0, AHEAD_BYTES, TelegramFileReader.BACKGROUND, synchronous = false)
                }
            }
        }
    }

    // ---- The cache -------------------------------------------------------------------------

    fun setCache(settings: TelegramCacheSettings) {
        store?.setCache(settings)
        scope.launch { cache?.enforce(settings) }
    }

    suspend fun cacheSize(): Long? = cache?.let { runCatching { it.size() }.getOrNull() }

    suspend fun clearCache(): Long? = cache?.let { runCatching { it.clearNow() }.getOrNull() }

    /** Writes a library change still waiting for its save. */
    fun flush() { store?.flush() }

    private const val CHAT_LIMIT = 500
}
