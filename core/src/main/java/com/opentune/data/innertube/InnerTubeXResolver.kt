package com.opentune.data.innertube

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock
import androidx.core.content.edit
import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.InnerTubeLogLevel
import com.metrolist.innertubex.InnerTubeLogger
import com.metrolist.innertubex.cipher.PlayerConfigRepository
import com.metrolist.innertubex.cipher.RemotePlayerConfigStore
import com.metrolist.innertubex.cipher.YouTubeCipherService
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.InnerTubeExtractor
import com.metrolist.innertubex.extraction.PoTokenResult
import com.metrolist.innertubex.extraction.TokenProvider
import com.metrolist.innertubex.extraction.TokenProviderCapabilities
import com.metrolist.innertubex.extraction.YtConfigParserImpl
import com.metrolist.innertubex.extraction.generateClientPlaybackNonce
import com.metrolist.innertubex.extraction.strategy.PoTokenProviderKind
import com.metrolist.innertubex.models.YouTubeLocale
import com.opentune.core.BuildConfig
import com.opentune.data.Http
import com.opentune.data.TrackLog
import com.opentune.data.innertube.potoken.PoTokenGenerator
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * The second way to a stream: InnerTubeX's client catalog, cipher tiers and
 * BotGuard PoTokens. [StreamResolver] switches between it and its own client
 * walk, starting each track with whichever served the last one.
 *
 * Ported from BitChord's resolver (github.com/kushagrasinghx/BitChord), with
 * the PoToken order corrected; see [PoTokenGenerator].
 */
object InnerTubeXResolver {

    private const val TAG = "InnerTubeX"

    /** A stream InnerTubeX found, and the identity its media fetch has to wear. */
    class Extracted(
        val videoId: String,
        val url: String,
        val kbps: Int,
        val mimeType: String,
        val loudnessDb: Double?,
        val clientName: String,
        /** InnerTubeX's catalog id for the exact client variant; what exclusions key on. */
        val profileId: String,
        val headers: Map<String, String>,
        /** A video's picture size, 0 when unknown or for audio. */
        val width: Int = 0,
        val height: Int = 0,
        /** The picture heights the video is offered at, for the quality list. */
        val availableHeights: List<Int> = emptyList(),
    )

    private var prefs: SharedPreferences? = null
    private var poTokens: PoTokenGenerator? = null
    private var playerDir: File? = null
    private var warmup: Job? = null

    fun init(context: Context) {
        val app = context.applicationContext
        prefs = app.getSharedPreferences("innertubex_player_config", Context.MODE_PRIVATE)
        poTokens = PoTokenGenerator(app)
        playerDir = File(app.filesDir, "innertubex_players").apply { mkdirs() }
        quietCipher()
        scope.launch {
            cipherService.setPreprocessedPlayerCache(::readPlayer, ::writePlayer)
            // The player's URL, signature timestamp, client version and locale, kept across
            // launches (no visitor data, cookies or tokens) so a cold start doesn't look them up again.
            extractor.setPlayerBootstrapCache(
                { prefs?.getString(BOOTSTRAP_KEY, null) },
                { value -> prefs?.edit { putString(BOOTSTRAP_KEY, value) } },
            )
            // Not in a process started only for a background job: the BotGuard WebView is heavy.
            com.opentune.data.AppInUse.started.first { it }
            // Android's WebView itself, loaded here on a thread of its own: left to the first
            // WebView, that's done on the main thread, and right after an install it takes longest.
            // On a new install that's a quiet moment of the welcome, and the rest waits for Home.
            val fresh = com.opentune.data.settings.AppSettings.ui.value.welcome == com.opentune.data.settings.WelcomeState.DUE
            com.opentune.data.Welcome.awaitQuiet()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                delay(WARM_DELAY_MS / 2)
                runCatching { android.webkit.WebSettings.getDefaultUserAgent(app) }
            }
            com.opentune.data.Welcome.awaitDone()
            warm(if (fresh) FRESH_WARM_DELAY_MS else WARM_DELAY_MS / 2)
        }
    }

    /**
     * Pays the cold costs before a track needs them: the player config, the
     * signature solver and the BotGuard WebView. Done a little after launch so
     * it stays off the app's own start.
     */
    private fun warm(delayMs: Long) {
        warmup?.cancel()
        warmup = scope.launch(Warming) {
            delay(delayMs)
            val start = SystemClock.elapsedRealtime()
            runCatching {
                bindSession()
                extractor.prewarm()
            }.onFailure { if (it is CancellationException) throw it }
                .onFailure { TrackLog.w(TAG, "warm-up failed: ${it.message}") }
                .onSuccess { TrackLog.d(TAG, "warmed in ${SystemClock.elapsedRealtime() - start}ms") }
        }
    }

    private suspend fun bindSession() {
        innerTube.cookie = Innertube.cookie
        innerTube.visitorData = Innertube.ensureVisitorData()
        innerTube.locale = YouTubeLocale(gl = "US", hl = Innertube.currentLanguage)
    }

    /** Solved players, kept across launches; only a new YouTube player pays the solve again. */
    private fun readPlayer(key: String): String? =
        playerDir?.let { File(it, key) }?.takeIf { it.isFile }?.readText()

    private fun writePlayer(key: String, value: String?) {
        val dir = playerDir ?: return
        val file = File(dir, key)
        if (value == null) {
            file.delete()
            return
        }
        val tmp = File(dir, "$key.tmp")
        tmp.writeText(value)
        tmp.renameTo(file)
        // Players rotate every few days; only the newest are worth their megabytes.
        dir.listFiles()?.filter { !it.name.endsWith(".tmp") }?.sortedByDescending { it.lastModified() }
            ?.drop(KEPT_PLAYERS)?.forEach { it.delete() }
    }

    private val tokenProvider = object : TokenProvider {
        override val capabilities = TokenProviderCapabilities(
            providers = setOf(PoTokenProviderKind.WEB_BOTGUARD),
            usesWebView = true,
        )

        override suspend fun getPoToken(videoId: String, visitorData: String, cookie: String?): PoTokenResult? =
            poTokens?.getWebClientPoToken(videoId, visitorData)?.let { token ->
                PoTokenResult(
                    playerRequestToken = token.playerRequestPoToken,
                    streamingDataToken = token.streamingDataPoToken,
                    visitorData = visitorData,
                )
            }

        override suspend fun close() {
            poTokens?.close()
        }
    }

    // The app's own OkHttp client underneath, so the stream URL is minted on
    // the same connection setup that will fetch it.
    private val http = HttpClient(OkHttp) {
        // Under the 8 seconds InnerTubeX gives a player request, so OkHttp sees the silence and lets
        // go of the connection (see Innertube's PLAYER_SILENCE_MS). Player scripts keep their time.
        engine { preconfigured = Http.impatient(Http.client, 7_000) { it.encodedPath.endsWith("/player") } }
        install(ContentNegotiation) {
            json(Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true })
        }
        install(HttpTimeout) {
            requestTimeoutMillis = 30_000
            connectTimeoutMillis = 15_000
            socketTimeoutMillis = 20_000
        }
        expectSuccess = false
    }

    private val logger = InnerTubeLogger { event ->
        if (event.level == InnerTubeLogLevel.DEBUG && !BuildConfig.DEBUG) return@InnerTubeLogger
        val details = if (event.details.isEmpty()) "" else event.details.entries.joinToString(prefix = " [", postfix = "]") { "${it.key}=${it.value}" }
        val line = "${event.tag}: ${event.message}$details"
        if (event.level == InnerTubeLogLevel.INFO || event.level == InnerTubeLogLevel.DEBUG) TrackLog.d(TAG, line) else TrackLog.w(TAG, line)
    }

    private val repository = object : PlayerConfigRepository {
        override val enabled: Boolean get() = prefs != null
        override val sourceUrl: String = PLAYER_CONFIG_URL
        override val defaultSourceUrl: String = PLAYER_CONFIG_URL
        override var cachedJson: String
            get() = prefs?.getString("json", "").orEmpty()
            set(value) { prefs?.edit { putString("json", value) } }
        override var cachedAtMs: Long
            get() = prefs?.getLong("cached_at_ms", 0L) ?: 0L
            set(value) { prefs?.edit { putLong("cached_at_ms", value) } }
        override var cachedSourceUrl: String
            get() = prefs?.getString("source_url", "").orEmpty()
            set(value) { prefs?.edit { putString("source_url", value) } }
        override var cachedEtag: String
            get() = prefs?.getString("etag", "").orEmpty()
            set(value) { prefs?.edit { putString("etag", value) } }
    }

    private val innerTube = InnerTube(http, logger = logger)
    private val remoteStore = RemotePlayerConfigStore(http, repository, logger)
    private val cipherService = YouTubeCipherService(http, remoteStore, logger)
    private val extractor = InnerTubeExtractor(
        configParser = YtConfigParserImpl(http, innerTube, remoteStore, logger, cipherService),
        cipherService = cipherService,
        innerTube = innerTube,
        tokenProvider = tokenProvider,
        logger = logger,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Marks the warm-up's coroutines, so the cipher work they start goes to [quietDispatcher]'s lower threads. */
    private object Warming : kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        object Key : kotlin.coroutines.CoroutineContext.Key<Warming>
    }

    /** Two threads at Linux priority [nice], let go after a while with nothing to do. */
    private fun cipherThreads(name: String, nice: Int): java.util.concurrent.ThreadPoolExecutor {
        val made = java.util.concurrent.atomic.AtomicInteger()
        return java.util.concurrent.ThreadPoolExecutor(
            2, 2, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(),
        ) { work ->
            Thread({
                // Set from inside the thread: Java's priorities can't say it (4 is already nice 10).
                runCatching { android.os.Process.setThreadPriority(nice) }
                work.run()
            }, "$name-${made.incrementAndGet()}").apply { isDaemon = true }
        }.apply { allowCoreThreadTimeOut(true) }
    }

    /**
     * Where InnerTubeX's cipher work runs: seconds of JavaScript on a slow phone, that took the
     * CPU the screen and the sound needed on `Dispatchers.Default`. The song just tapped is
     * solved on threads of their own at normal priority. The warm-up after launch ([Warming])
     * gets threads at nice 9: below the screen's, but not 10 or more, where Android moves a thread
     * into the background group (a few little cores on a CPU quota), so a tap that waits on the
     * warm-up's solve isn't stuck behind a throttled thread.
     */
    private val quietDispatcher by lazy {
        val now = cipherThreads("InnerTubeX-cipher", android.os.Process.THREAD_PRIORITY_DEFAULT)
        val warm = cipherThreads("InnerTubeX-warm", 9)
        object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                (if (context[Warming.Key] != null) warm else now).execute(block)
            }
        }
    }

    /**
     * InnerTubeX 0.14 runs its cipher work on `Dispatchers.Default` at normal priority and
     * offers no way to choose. It reads that dispatcher from a private static field each
     * time, so the field is pointed at [quietDispatcher]. Should a later version move or
     * rename it, nothing breaks: the work just stays where it was.
     */
    private fun quietCipher() {
        runCatching {
            val holder = Class.forName(CIPHER_DISPATCHER_HOLDER)
            val field = holder.getDeclaredField(CIPHER_DISPATCHER_FIELD).apply { isAccessible = true }
            field.set(null, quietDispatcher)
            check(field.get(null) === quietDispatcher) { "not replaced" }
        }.onSuccess { TrackLog.d(TAG, "cipher work runs on its own threads, the warm-up's lower") }
            .onFailure { TrackLog.w(TAG, "cipher work stays on Dispatchers.Default: $it") }
    }

    /**
     * What each minted URL was, so its fetch can be dressed and its refusal attributed. The
     * longest unused goes first, so a queue of downloads doesn't push out the song playing.
     */
    private val minted = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<String, Extracted>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Extracted>) = size > MAX_REMEMBERED
        },
    )

    /** Client variants refused a track, by videoId, and until when. */
    private val excluded = ConcurrentHashMap<String, ConcurrentHashMap<String, Long>>()

    /**
     * InnerTubeX picks one format per ask and has no bitrate ceiling of its
     * own: [maxKbps] only chooses between its smallest and best rungs, and
     * [requireM4a] asks for its best AAC.
     *
     * @return a stream, or null when every client it would try is ruled out.
     */
    suspend fun extract(
        videoId: String,
        maxKbps: Int,
        skipClients: Set<String> = emptySet(),
        requireM4a: Boolean = false,
    ): Extracted? {
        if (prefs == null) return null
        bindSession()
        val stream = extractor.extract(
            videoId = videoId,
            hints = ContentHints().withStreamCapabilities(allowHls = false, allowSabr = false, allowBoundedRange = true),
            excludedClients = excludedFor(videoId) + skipClients,
            audioQuality = when {
                requireM4a -> AudioQuality.MP4
                maxKbps <= LOW_KBPS -> AudioQuality.LOW
                else -> AudioQuality.AUTO
            },
            clientPlaybackNonce = generateClientPlaybackNonce(),
        ) ?: return null
        check(stream.sabrBootstrap == null) { "SABR is not supported by this player" }
        val mime = stream.mimeType.orEmpty()
        val extracted = Extracted(
            videoId = videoId,
            url = stream.audioUrl,
            kbps = (stream.bitrate ?: 0) / 1000,
            mimeType = if (stream.codecs.isNullOrBlank()) mime else "$mime; codecs=\"${stream.codecs}\"",
            loudnessDb = stream.loudnessDb,
            clientName = stream.clientName,
            profileId = stream.profileId,
            headers = stream.headers,
        )
        minted[extracted.url] = extracted
        return extracted
    }

    /**
     * The video side of an extraction: the track's music-video stream, minted
     * by the same PoToken-backed clients as the audio. Null when the chosen
     * client offers the track no plain-HTTPS video.
     */
    suspend fun extractVideo(
        videoId: String,
        skipClients: Set<String> = emptySet(),
        /** The tallest picture wanted, in pixels; null for no limit. */
        maxHeight: Int? = null,
    ): Extracted? {
        if (prefs == null) return null
        bindSession()
        val stream = extractor.extract(
            videoId = videoId,
            // wantVideo is the whole point of this ask: without it the
            // extractor runs audio-only and the stream it returns has no
            // videoUrl, so this function could only ever answer null (the
            // 2026-11-21 device log shows 27 extractions, all wantVideo=false).
            hints = ContentHints(wantVideo = true, maxVideoHeight = maxHeight)
                .withStreamCapabilities(allowHls = false, allowSabr = false, allowBoundedRange = true),
            excludedClients = excludedFor(videoId) + skipClients,
            audioQuality = AudioQuality.AUTO,
            clientPlaybackNonce = generateClientPlaybackNonce(),
        ) ?: return null
        val url = stream.videoUrl?.takeIf { it.isNotBlank() } ?: return null
        val mime = stream.videoMimeType.orEmpty()
        val extracted = Extracted(
            videoId = videoId,
            url = url,
            kbps = (stream.videoBitrate ?: 0) / 1000,
            mimeType = if (stream.videoCodecs.isNullOrBlank()) mime else "$mime; codecs=\"${stream.videoCodecs}\"",
            loudnessDb = null,
            clientName = stream.clientName,
            profileId = stream.profileId,
            headers = stream.headers,
            width = stream.videoWidth ?: 0,
            height = stream.videoHeight ?: 0,
            availableHeights = stream.availableVideoHeights.orEmpty(),
        )
        minted[extracted.url] = extracted
        return extracted
    }

    /** Headers the media fetch for [url] must carry, when InnerTubeX minted it. */
    fun headersFor(url: String): Map<String, String>? = minted[url]?.headers

    /**
     * Records that googlevideo refused [url].
     *
     * @return the videoId it was minted for, or null when InnerTubeX did not mint it.
     */
    fun onRefused(url: String): String? {
        val refused = minted.remove(url) ?: return null
        exclude(refused.videoId, refused.profileId)
        // A refused ciphered URL can mean the remote cipher config is stale; it has its own cooldown.
        scope.launch { runCatching { cipherService.refreshAfterStreamRejection() } }
        return refused.videoId
    }

    fun exclude(videoId: String, profileId: String) {
        TrackLog.w(TAG, "$profileId refused $videoId; skipping it for this track")
        excluded.getOrPut(videoId) { ConcurrentHashMap() }[profileId] = SystemClock.elapsedRealtime() + EXCLUDE_MS
    }

    fun onSessionChanged() {
        excluded.clear()
        minted.clear()
        // A new cookie or visitor means a new player config and PoToken binding.
        if (prefs != null) warm(0)
    }

    private fun excludedFor(videoId: String): Set<String> {
        val entries = excluded[videoId] ?: return emptySet()
        val now = SystemClock.elapsedRealtime()
        entries.entries.removeAll { it.value <= now }
        return entries.keys.toSet()
    }

    private const val PLAYER_CONFIG_URL =
        "https://raw.githubusercontent.com/ZemerTeam/zemer-cipher/master/library/src/main/assets/player_configs.json"
    private const val LOW_KBPS = 64
    private const val EXCLUDE_MS = 10 * 60 * 1000L
    private const val MAX_REMEMBERED = 64
    private const val WARM_DELAY_MS = 2_000L
    /** After the welcome: Home is loading for the first time, on code that isn't compiled yet. */
    private const val FRESH_WARM_DELAY_MS = 5_000L
    private const val BOOTSTRAP_KEY = "player_bootstrap"
    private const val CIPHER_DISPATCHER_HOLDER = "com.metrolist.innertubex.cipher.CipherDispatcher_jvmKt"
    private const val CIPHER_DISPATCHER_FIELD = "cipherDispatcher"
    private const val KEPT_PLAYERS = 3
}
