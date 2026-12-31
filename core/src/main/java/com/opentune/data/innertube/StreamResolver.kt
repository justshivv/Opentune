package com.opentune.data.innertube

import android.os.SystemClock
import com.opentune.data.TrackLog
import com.opentune.data.Http
import com.opentune.data.LoudnessStore
import com.opentune.data.NerdStats
import com.opentune.data.settings.AppSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.exceptions.AccountTerminatedException
import org.schabi.newpipe.extractor.exceptions.AgeRestrictedContentException
import org.schabi.newpipe.extractor.exceptions.GeographicRestrictionException
import org.schabi.newpipe.extractor.exceptions.PaidContentException
import org.schabi.newpipe.extractor.exceptions.PrivateContentException
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException
import org.schabi.newpipe.extractor.exceptions.SoundCloudGoPlusContentException
import org.schabi.newpipe.extractor.exceptions.UnsupportedContentInCountryException
import org.schabi.newpipe.extractor.exceptions.YoutubeMusicPremiumContentException
import org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import java.io.IOException
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.Locale

/**
 * Turns a videoId into a URL ExoPlayer can actually stream.
 *
 * Three things make or break this, and the order they are attempted in matters
 * as much as the mechanics of each:
 *
 *  1. **Which endpoint asks.** The `youtubei/v1/player` POST is one small JSON
 *     round trip. The watch page — what a full extractor scrape fetches — is
 *     several hundred kilobytes of HTML and is rate-shaped: under load Google
 *     answers its headers immediately and then feeds the body out over tens of
 *     seconds, or simply stops sending and never closes. That shaping is
 *     invisible as an error and reads to a listener as endless buffering, so
 *     the scrape is kept off the hot path entirely — see [newPipeUrl], the
 *     failsafe of last resort.
 *
 *  2. **Which client asks.** Google turns identities away without notice and
 *     without pattern: the client that works today answers `LOGIN_REQUIRED`
 *     next month. So [CLIENTS] is walked rather than trusted, the one that last
 *     worked is tried first, and one that is refused for a track is stood down
 *     for that track for a while.
 *
 *  3. **Whether the URL is real.** Every googlevideo URL carries an `n`
 *     parameter which, sent as-is, gets the response throttled to a crawl or
 *     refused with 403; it has to be transformed by running YouTube's own
 *     player JavaScript, which is what NewPipe's [YoutubeJavaScriptPlayerManager]
 *     does. That can fail quietly, and a URL can be dead on arrival for reasons
 *     no amount of care predicts — so nothing is handed to the player, or
 *     cached, until a single byte has been fetched from it. See [probe].
 */
object StreamResolver {

    private const val TAG = "OpenTune"

    /** Past this, an extractor fetch is worth flagging rather than just noting. */
    private const val SLOW_FETCH_MS = 2000L

    /** See [OkHttpDownloader.execute] — the one request the extractor is not allowed to make. */
    private const val NEXT_ENDPOINT = "/youtubei/v1/next"

    /** Well-formed, empty, and over the library's fifty-character floor. */
    private const val EMPTY_NEXT_RESPONSE =
        """{"responseContext":{},"contents":{},"currentVideoEndpoint":{},"trackingParams":""}"""

    /**
     * Player clients in the order they are worth asking, cheapest and most
     * reliable first — an order taken from what the live endpoint actually
     * answers, not from what ought to work.
     *
     * The four at the top return plain `url` fields, so a stream is one POST
     * away with no player JavaScript involved at all. [PlayerClient.ANDROID]
     * below them hands back ciphered formats, costing a download of that
     * JavaScript and a signature to solve. See each entry in [PlayerClient].
     *
     * No web client appears here. `WEB_REMIX` was the tail of this list and
     * paid for itself in neither reliability nor speed — always ciphered,
     * usually refused, and reached only on tracks that were already failing,
     * where the one thing left worth spending is time. [newPipeUrl] is the
     * last resort instead.
     *
     * The gating that decides which of these answers is applied per network,
     * not globally — an identity refused on one connection is served on
     * another — which is the whole reason this is a list and why the order is
     * only a starting guess that [clientOrder] corrects from experience.
     *
     * TVHTML5 (Cobalt v7) is first because it works on flagged IPs without
     * PO Token — the most reliable client as of July 2026.
     */
    private val CLIENTS = listOf(
        PlayerClient.ANDROID_MUSIC,
        PlayerClient.TVHTML5,
        PlayerClient.ANDROID_VR,
        PlayerClient.ANDROID_VR_LEGACY,
        PlayerClient.IOS,
        PlayerClient.IOS_RECENT,
        PlayerClient.ANDROID,
    )

    /** NewPipe needs a Downloader; reuse the app's single OkHttp client. */
    private class OkHttpDownloader : Downloader() {
        override fun execute(request: Request): Response {
            // The `next` endpoint answers "what plays after this" — related
            // videos and the autoplay queue. `fetchPage()` asks for it
            // unconditionally while building a StreamExtractor, and this app
            // never reads the answer: it is here for [audioStreams] and gets
            // its own up-next from [Innertube.next] on a different client.
            //
            // Declining it is worth a special case because of what it costs.
            // Measured across extractions, every other request in the chain
            // lands in 110-670ms, while this one takes seven seconds or simply
            // hangs — it was the single request behind
            // `extractor fetch FAILED after 12004ms`, and since one hung call
            // fails the whole attempt, an endpoint nothing here reads was
            // deciding whether a track played at all.
            //
            // Answered with an empty-but-well-formed envelope rather than an
            // error, so nothing downstream treats it as a failed fetch; NewPipe
            // finds no related items, which is exactly as many as are wanted.
            // It has to be this padded: the library rejects any JSON body under
            // fifty characters outright with "JSON response is too short", so a
            // bare `{}` fails the whole extraction rather than quietly
            // returning nothing.
            if (NEXT_ENDPOINT in request.url()) {
                return Response(200, "OK", emptyMap(), EMPTY_NEXT_RESPONSE, request.url())
            }
            val builder = okhttp3.Request.Builder()
                .method(request.httpMethod(), request.dataToSend()?.toRequestBody())
                .url(request.url())

            var hasUserAgent = false
            request.headers().forEach { (name, values) ->
                if (name.equals("User-Agent", ignoreCase = true) && values.isNotEmpty()) {
                    hasUserAgent = true
                }
                when {
                    values.size > 1 -> {
                        builder.removeHeader(name)
                        values.forEach { builder.addHeader(name, it) }
                    }
                    values.size == 1 -> builder.header(name, values[0])
                }
            }
            if (!hasUserAgent) {
                // Chrome, not Firefox: NewPipe's own internal fetches — the
                // player JS included — go out under whatever this default is.
                // PixelMusic-ref's equivalent downloader defaults to this same
                // Chrome UA and does not hit the "Could not parse
                // deobfuscation function" failure this app was getting on the
                // identical video and NewPipeExtractor version; a Firefox UA
                // here is the one input that differed.
                builder.header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                            "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36",
                )
            }

            // Every byte NewPipe fetches passes through here, and until this
            // line none of it was visible: an extraction that took thirty
            // seconds reported thirty seconds, with nothing to say whether that
            // was one shaped watch page, a player POST, or the player
            // JavaScript. Naming the request and its size is what makes the
            // difference between measuring the step and guessing at it.
            val requestStart = SystemClock.elapsedRealtime()
            val response = try {
                extractorClient.newCall(builder.build()).execute()
            } catch (e: Exception) {
                // The one that matters most, and the one a log written only on
                // the way out never sees: a request that times out or is torn
                // down produces no line at all, so an extraction killed by a
                // single hung call looks like an extraction that was slow for
                // no reason. Named here, then rethrown unchanged.
                TrackLog.w(
                    TAG,
                    "extractor fetch FAILED after ${SystemClock.elapsedRealtime() - requestStart}ms " +
                            "${request.httpMethod()} ${request.url()}: ${e.javaClass.simpleName}: ${e.message}",
                )
                throw e
            }
            val took = SystemClock.elapsedRealtime() - requestStart
            if (took > SLOW_FETCH_MS) {
                TrackLog.w(TAG, "extractor fetch ${took}ms ${request.httpMethod()} ${request.url()}")
            } else {
                TrackLog.d(TAG, "extractor fetch ${took}ms ${request.httpMethod()} ${request.url()}")
            }
            if (response.code == 429) {
                response.close()
                throw ReCaptchaException("reCaptcha Challenge requested", request.url())
            }
            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body?.string(),
                response.request.url.toString(),
            )
        }
    }

    private val init by lazy { NewPipe.init(OkHttpDownloader()) }

    /**
     * The extractor's own leash on [Http.client].
     *
     * Everything NewPipe fetches — the watch page above all — goes out through
     * here, and [Http.client] sets no `callTimeout` at all. Its 30-second read
     * timeout does not stand in for one: a read timeout is per read, so a
     * response that yields a few bytes at a time resets it forever and the call
     * never ends. That is not a hypothetical failure mode but the exact shaping
     * this file's header describes Google applying to the watch page, and it
     * was observed doing it — an extraction that simply never returned, twice
     * in a row, leaving a track buffering until ExoPlayer gave up and retried
     * into the same wall. Unbounded is the one thing this call must not be,
     * because it is the failsafe: nothing runs after it.
     *
     * It gets its **own connection pool**, and that is the point of it rather
     * than a detail. Sharing [Http.client]'s pool means the watch-page GET can
     * be handed a connection to `www.youtube.com` left over from an Innertube
     * `player` POST, and a pooled connection that the far end has quietly
     * stopped answering does not fail — it hangs, silently, until something
     * times it out. `retryOnConnectionFailure` cannot save it, because nothing
     * is failing. That is exactly the shape the measurements have: a first
     * attempt that burns the whole ceiling and a second, on a fresh connection,
     * that succeeds in 2.2 seconds. Its own pool means extraction never
     * inherits a socket some other part of the app finished with.
     *
     * Sharing the pool was never required, either. The address-family argument
     * in [Http] is about a googlevideo media fetch matching the `player`
     * request that minted its URL; this fetches HTML from `www.youtube.com`,
     * and the googlevideo URL it comes back with is fetched later through
     * [Http.client] regardless.
     *
     * The ceiling is sized against a healthy extraction — about two seconds —
     * rather than against patience. Twelve is generous enough that a merely
     * slow page still completes, and short enough that a hung one costs a few
     * seconds before [EXTRACTION_ATTEMPTS] tries again on a new connection,
     * instead of half a minute of silence.
     */
    private val extractorClient by lazy {
        Http.client.newBuilder()
            // Short, because a connection this app is *not* using is a
            // connection going stale. The observed failure is a request that
            // gets no response at all and dies on the ceiling exactly — twelve
            // thousand and one milliseconds, over and over, on three different
            // endpoints. That is not a slow server, it is a socket the far side
            // (or a NAT on the way) has silently dropped while it sat idle
            // between tracks, being handed to the next request as though it
            // were good. Half a minute of keepalive is short enough that most
            // are re-established rather than resurrected.
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            // And for the ones that go stale while held: HTTP/2 pings make the
            // client notice a dead peer itself, in seconds, instead of waiting
            // out a response that is never coming. These endpoints are all
            // HTTP/2, so this is the mechanism actually available for detecting
            // it rather than merely giving up on it.
            .pingInterval(PING_INTERVAL_SECONDS, TimeUnit.SECONDS)
            .callTimeout(EXTRACTOR_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private const val PING_INTERVAL_SECONDS = 5L

    /**
     * Sized so that giving up and trying again is cheaper than waiting.
     *
     * A healthy extractor request lands in 100-700ms and the retry that follows
     * a hung one has, every time it has been watched, succeeded immediately —
     * so the ceiling is not protecting a slow-but-viable request, it is deciding
     * how long a dead connection costs. At twelve seconds one stall turned a
     * four-second start into twenty-six; at five, the same stall costs about
     * six seconds all in.
     */
    private const val EXTRACTOR_TIMEOUT_SECONDS = 5L

    /**
     * @return a directly streamable URL that has been proven to serve bytes,
     *   or throws with a reason worth showing.
     *
     * Results are held briefly — see [recent]. Resolving is the slow part of
     * starting a track, and ExoPlayer asks again for every re-open: each seek
     * outside the buffer, and each range the cache fills in.
     */
    suspend fun resolve(videoId: String): String {
        init

        recent[videoId]
            ?.takeIf { SystemClock.elapsedRealtime() - it.at < URL_TTL_MS }
            ?.let { return it.url }

        // A verdict, not a failure: asking again cannot change the answer, so
        // every caller after the first is told so without a request being sent.
        // See [rememberUnplayable] for why this is the fix for "stuck loading".
        unplayableReason(videoId)?.let { throw PermanentlyUnplayableException(it) }

        val stream = coalescedResolve(videoId)

        // The container carries no bitrate field, so this is the only place the
        // real figure is ever known.
        NerdStats.onStreamPicked(videoId, stream.kbps)
        remember(videoId, stream.url)
        served[videoId] = stream
        return stream.url
    }

    /**
     * As [resolve], for a song nobody waits for yet: not asked while it, or everything, failed a
     * moment ago ([NotNowException]). On a connection that answered nothing, the songs ahead were
     * looked up again and again for hours, each walk over a minute of requests.
     */
    suspend fun resolveAhead(videoId: String): String {
        if (recent[videoId]?.let { SystemClock.elapsedRealtime() - it.at < URL_TTL_MS } != true && !later.due(videoId)) throw com.opentune.data.NotNowException()
        return resolve(videoId)
    }

    private val later = com.opentune.data.TryLater(SystemClock::elapsedRealtime)

    /** Whether the last lookups all failed, so work ahead of need waits. */
    internal val struggling: Boolean get() = later.allWait

    /** Another network: what failed on the last one is worth asking for again. */
    internal fun onNetworkChanged() = later.networkChanged()

    /**
     * The playable URL of [videoId]'s best video-only format, or null when no
     * client offers one that unlocks. Video-only, not the muxed file: the
     * muxed formats ride the clients whose copies are signature-ciphered,
     * while the video-only ones are served by the same clients that hand the
     * app its unciphered audio. The picture plays merged over the song's own
     * stream (see PlaybackService), so it needs no audio of its own. The
     * InnerTubeX engine is asked before the walk: its streams carry PoTokens
     * and play under the bot flags that stand the plain clients down, while
     * a walk-minted video URL can pass its own probe and still be refused
     * when the player opens it. The walk is the same one [resolve] makes,
     * so an age gate or a burned visitor id costs a video switch no more
     * than a song start.
     *
     * [cap] is a size the listener chose (see [VideoQuality]): the best
     * picture at or under it plays, whatever the connection's estimate says.
     * [VideoQuality.AUTO] leaves the choice to the connection, as before.
     */
    suspend fun resolveVideo(videoId: String, cap: Int = VideoQuality.AUTO): String? {
        // An art track's picture is its linked music video's.
        links[videoId]?.let { return resolveVideo(it.videoId, cap) }
        // After a video URL is refused, one fresh resolve is allowed with the
        // refused client stood down. A second refusal at the same size fails
        // fast on the player's own retries until this refusal state is cleared.
        if (isVideoPlaybackBlocked(videoId, cap)) {
            TrackLog.d(TAG, "Video for $videoId at cap $cap was refused twice in playback; not resolving it again until asked")
            return null
        }
        init
        unplayableReason(videoId)?.let { return null }
        // The picture is picked for the connection asking: a stream this
        // network cannot feed only stalls, so the best format here is the
        // heaviest the connection can sustain, not the tallest one going.
        val ceiling = videoCeiling(videoId, cap)
        videoUrls[videoId]?.let { url ->
            if (heldVideoFits(videoId, cap, ceiling)) return url
            // The held picture is heavier than this connection, or another
            // size was chosen: forget it and resolve again.
            forgetVideo(videoId)
        }
        return coalescedResolveVideo(videoId, cap, ceiling)
    }

    /**
     * One resolve per video and size at a time. The playback service's warm-up
     * and the player's prefetch ask for the same song together; sharing the
     * flight avoids duplicate InnerTubeX extractions and whichever-finishes-last
     * overwriting the other's held URL.
     */
    private suspend fun coalescedResolveVideo(videoId: String, cap: Int, ceiling: Int): String? {
        val key = "$videoId|$cap"
        videoFlights[key]?.let { return it.await() }
        val resolve = resolverScope.async(TrackLog.about(videoId), start = CoroutineStart.LAZY) {
            resolveVideoUncached(videoId, cap, ceiling)
        }
        val running = videoFlights.putIfAbsent(key, resolve)
        if (running != null) {
            resolve.cancel()
            return running.await()
        }
        resolve.invokeOnCompletion { videoFlights.remove(key, resolve) }
        resolve.start()
        return resolve.await()
    }

    private suspend fun resolveVideoUncached(videoId: String, cap: Int, ceiling: Int): String? {
        var answered = false
        var offered = false
        // Off the caller's thread, for the same reason as [videoAvailable]:
        // the walk's probes are raw network calls, and a main-thread caller
        // would have every one of them killed and conclude nothing is usable.
        val picked = withContext(Dispatchers.IO) {
            val x = innerTubeXVideo(videoId, ceiling, cap)
            if (x != null) x.url to x.kbps
            else playerStream(videoId, select = { response ->
                answered = true
                rememberVideo(response)
                val pictures = rankVideoForPlayback(response, ceiling, cap)
                if (pictures.isNotEmpty()) offered = true
                pictures
            })?.let { it.url to it.kbps }
        }
        if (picked == null) {
            if (answered && !offered) noVideo += videoId
            return null
        }
        holdVideo(videoId, picked.first, picked.second, cap)
        VideoAvailability.remember(videoId, true)
        return picked.first
    }

    /**
     * The sizes [videoId]'s picture can be chosen at: Auto first, then each
     * size it is offered at that this phone can decode, tallest first. Only
     * Auto until a response or an extraction has said what it offers.
     */
    fun videoChoices(videoId: String): List<Int> = VideoQuality.choices(videoOffers[links[videoId]?.videoId ?: videoId].orEmpty())

    /**
     * Forgets [videoId]'s held picture after it failed to play, so the next
     * switch to the video resolves a fresh one. The step-down cap stays: the
     * connection that needed it hasn't changed.
     */
    fun forgetVideo(videoId: String) {
        videoUrls.remove(videoId)
        videoKbps.remove(videoId)
        videoCaps.remove(videoId)
    }

    /**
     * Whether a held picture for [videoId] can be reused at [cap] and [ceiling]
     * without resolving again. A held URL is tied to the size it was resolved for
     * and rejected when it is heavier than the connection asking now.
     */
    internal fun heldVideoFits(videoId: String, cap: Int, ceiling: Int): Boolean {
        if (!videoUrls.containsKey(videoId)) return false
        if ((videoCaps[videoId] ?: VideoQuality.AUTO) != cap) return false
        val kbps = videoKbps[videoId]
        return kbps == null || kbps <= ceiling
    }

    /** Whether a probed picture URL is already held for [videoId], following an art track's link. */
    fun hasHeldVideo(videoId: String): Boolean = videoUrls.containsKey(links[videoId]?.videoId ?: videoId)

    /**
     * Resolves and holds [videoId]'s picture at the light start size the first
     * Video tap asks for, so that tap reuses it instead of resolving again.
     * Does nothing when a URL is already held.
     */
    suspend fun prefetchVideo(videoId: String) {
        if (hasHeldVideo(videoId)) return
        resolveVideo(videoId, cap = VideoQuality.START)
    }

    /** The bitrate ceiling for [videoId]'s picture at [cap], matching what [resolveVideo] applies. */
    private fun videoCeiling(videoId: String, cap: Int): Int =
        if (cap > VideoQuality.AUTO) Int.MAX_VALUE
        else minOf(AppSettings.videoCeilingKbps(), videoStepCaps[videoId] ?: Int.MAX_VALUE,
            if (com.opentune.data.DataPolicy.saving()) SAVING_VIDEO_KBPS else Int.MAX_VALUE)

    /** Saving data, the most Auto spends on a picture: about 480p. A size chosen by hand is played as chosen. */
    private const val SAVING_VIDEO_KBPS = 1_100

    /** Holds a probed picture URL, its bitrate and the size it was chosen for. */
    internal fun holdVideo(videoId: String, url: String, kbps: Int, cap: Int) {
        videoUrls[videoId] = url
        videoKbps[videoId] = kbps
        videoCaps[videoId] = cap
    }

    /**
     * Clears playback refusals for [videoId], so the next resolve is fresh
     * again. For an art track the held URL is under its linked video's id.
     */
    fun clearVideoRefusal(videoId: String) {
        videoRefusals.remove(videoId)
        links[videoId]?.let { videoRefusals.remove(it.videoId) }
    }

    /**
     * A held video URL opened successfully in playback, so the refusal episode
     * before it is over. A later refusal — an expired URL or a network change —
     * is a new episode and gets its own fresh resolve instead of failing fast
     * on the previous one's count.
     */
    fun onPlaybackOpened(url: String) {
        videoUrls.filterValues { it == url }.keys.forEach { videoId -> clearVideoRefusal(videoId) }
    }

    /** Visible for tests: how many playback refusals have been recorded for [videoId] at [cap]. */
    internal fun videoRefusalCount(videoId: String, cap: Int): Int =
        videoRefusals[videoId]?.get(cap) ?: 0

    /** Whether playback refusals for [videoId] at [cap] have reached the fail-fast limit. */
    internal fun isVideoPlaybackBlocked(videoId: String, cap: Int): Boolean =
        videoRefusalCount(videoId, cap) >= VIDEO_REFUSALS_BEFORE_FAIL_FAST

    /** Visible for tests: whether a probed URL is currently held for [videoId]. */
    internal fun holdsResolvedVideo(videoId: String): Boolean = videoUrls.containsKey(videoId)

    /** Visible for tests: whether [client] has been stood down for [videoId]. */
    internal fun isClientStoodDown(videoId: String, client: PlayerClient): Boolean = isStoodDown(videoId, client)

    /**
     * Steps [videoId]'s picture down after a stall: the held stream is
     * forgotten and the next resolve is capped near the rung under the one
     * that stalled, for the rest of the session. False when there is no
     * held stream to judge by, or the picture is already at the lightest
     * rung worth showing — a connection that can't hold that won't be
     * fixed by another swap.
     */
    fun stepDownVideo(videoId: String): Boolean {
        val servedKbps = videoKbps[videoId] ?: return false
        if (servedKbps <= VIDEO_STEP_FLOOR_KBPS) return false
        videoStepCaps[videoId] = (servedKbps * 55 / 100).coerceAtLeast(VIDEO_STEP_FLOOR_KBPS)
        forgetVideo(videoId)
        return true
    }

    /**
     * The video side of the InnerTubeX engine. The clients that keep audio
     * playing under a bot flag carry PoTokens, and their extraction includes
     * the music video; the plain client walk has neither advantage, so this
     * is asked first and the walk only when it finds nothing. Probed and
     * excluded exactly like its audio streams.
     */
    private suspend fun innerTubeXVideo(
        videoId: String,
        maxKbps: Int = Int.MAX_VALUE,
        cap: Int = VideoQuality.AUTO,
    ): InnerTubeXResolver.Extracted? {
        val skip = mutableSetOf<String>()
        // A size chosen is asked for as it is, by literal height: an upright clip's 720p is
        // 1280 tall. Auto is never taller than 1080p: a phone shows no more of it, and a 4K
        // picture (13 Mbps) stalled with nothing more arriving. One over the connection's
        // ceiling is asked for again, shorter: it went to the walk instead, whose clients
        // googlevideo then refused, and no picture came at all.
        val offers = videoOffers[videoId].orEmpty()
        val heights = ArrayDeque<Int?>(
            (if (cap > VideoQuality.AUTO) listOf(cap) else VIDEO_HEIGHTS).map { VideoQuality.heightCap(offers, it) },
        )
        var height = heights.removeFirst()
        repeat(INNERTUBEX_ATTEMPTS + VIDEO_HEIGHTS.size) {
            val found = try {
                withTimeoutOrNull(INNERTUBEX_TIMEOUT_MS) { InnerTubeXResolver.extractVideo(videoId, skip, height) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Errors as well as exceptions: third-party code, and a
                // linkage error here must not take the track down with it.
                TrackLog.w(TAG, "InnerTubeX video failed for $videoId: ${e.javaClass.simpleName}: ${e.message}")
                return null
            } ?: return null
            rememberOffers(videoId, found)
            if (!VideoDecoders.canPlay(found.mimeType, found.width, found.height)) {
                // A picture this phone has no decoder for: the walk below ranks the formats
                // itself and keeps to the ones it can show.
                TrackLog.w(TAG, "InnerTubeX video for $videoId is ${found.mimeType} at ${found.width}x${found.height}, which this phone can't decode")
                return null
            }
            val rung = VideoQuality.rungOf(found.width, found.height)
            if (cap > VideoQuality.AUTO && rung > cap && videoOffers[videoId].orEmpty().any { VideoQuality.rungOf(it.width, it.height) in 1..cap }) {
                // Taller than the size chosen, though a smaller one is offered: the walk picks by size.
                TrackLog.d(TAG, "InnerTubeX video for $videoId is ${rung}p, over the ${cap}p chosen; the walk picks instead")
                return null
            }
            if (probe(found.url, expectVideo = true) == Probe.OK) {
                if (found.kbps > maxKbps) {
                    // Playable, but heavier than the asking connection can
                    // feed: not a refusal, so the client keeps its standing.
                    // The same engine is asked for a shorter picture; past the
                    // shortest, the caller falls back to the walk, whose ladder
                    // is ranked under the same ceiling.
                    height = heights.removeFirstOrNull()
                    if (height == null) {
                        TrackLog.d(TAG, "InnerTubeX video for $videoId at ${found.kbps} kbps is over the ${maxKbps} kbps ceiling; the walk picks instead")
                        return null
                    }
                    TrackLog.d(TAG, "InnerTubeX video for $videoId at ${found.kbps} kbps is over the ${maxKbps} kbps ceiling; asking for ${height}p")
                    return@repeat
                }
                TrackLog.d(TAG, "InnerTubeX served video for $videoId via ${found.clientName} at ${found.kbps} kbps, ${rung}p")
                holdVideo(videoId, found.url, found.kbps, cap)
                return found
            }
            InnerTubeXResolver.exclude(videoId, found.profileId)
            skip += found.profileId
        }
        return null
    }

    // ---- Quality upgrade ------------------------------------------------------

    /** The stream each track started on, so a better one can be recognised. */
    private val served = ConcurrentHashMap<String, Stream>()
    private val sourceEngines = ConcurrentHashMap<String, String>()
    private val upgradeInfo = ConcurrentHashMap<String, Pair<Stream, String>>()
    fun engineFor(videoId: String, upgraded: Boolean = false): String? =
        if (upgraded) upgradeInfo[videoId]?.second else sourceEngines[videoId]
    fun bitrateFor(videoId: String, upgraded: Boolean = false): Int? =
        (if (upgraded) upgradeInfo[videoId]?.first else served[videoId])?.kbps

    /** Better streams found while a track played, ready for the swap. */
    private val upgrades = ConcurrentHashMap<String, Resolved>()

    private fun Stream.score(): Double =
        if ("opus" in mimeType.lowercase(Locale.ROOT)) kbps * OPUS_EFFICIENCY else kbps.toDouble()

    /** A lossy alternative must beat the actual YouTube rendition and respect its network ceiling. */
    fun worthExternalUpgrade(videoId: String, kbps: Int): Boolean {
        if (kbps > AppSettings.effectiveAudioQuality.maxKbps) return false
        val current = served[videoId] ?: return false
        if (upgrades.containsKey(videoId)) return false // Do not replace a pinned Premium upgrade.
        return kbps - current.score() >= UPGRADE_MIN_GAIN
    }

    /** What an account was asked: whose it was, the quality allowed, and the score of the stream to beat. */
    private data class UpgradeAsk(val account: Int, val maxKbps: Int, val score: Double)

    /** Songs the account had nothing better for, with what was asked. */
    private val noUpgrade = ConcurrentHashMap<String, UpgradeAsk>()

    /**
     * Looks for a clearly better copy of [videoId] than the one it started on:
     * the signed-in account's own formats (Premium's 256 kbps Opus and AAC
     * only come that way) and, when the start was AAC, InnerTubeX's Opus.
     * "Clearly" is [UPGRADE_MIN_GAIN] in AAC-equivalent kbps, so a swap is
     * always one you can hear. Every candidate is probed like any stream.
     *
     * An answer of "nothing better" is remembered while the app runs, for the stream it was about:
     * a song on repeat asked again at the start of every play.
     *
     * @return true when an upgrade is pinned for [resolveUpgrade].
     */
    suspend fun findUpgrade(videoId: String, force: Boolean = false): Boolean = withContext(TrackLog.about(videoId)) {
        val current = served[videoId] ?: return@withContext false
        if (upgrades[videoId]?.let { SystemClock.elapsedRealtime() - it.at < URL_TTL_MS } == true) return@withContext true
        val maxKbps = AppSettings.effectiveAudioQuality.maxKbps
        val ask = UpgradeAsk(Innertube.cookie.hashCode(), maxKbps, current.score())
        if (!force && noUpgrade[videoId] == ask) return@withContext false
        var answered = false
        val candidates = buildList {
            runCatching { authenticatedWebRemixStream(videoId, ::rankForPlayback) }.getOrNull()?.let { answered = true; add(it to "YouTube Music · your account") }
            if ("opus" !in current.mimeType.lowercase(Locale.ROOT)) innerTubeXStream(videoId, maxKbps)?.let { add(it to "YouTube Music") }
        }.filter { it.first.kbps <= maxKbps && it.first.url != current.url }
        val selected = candidates.maxByOrNull { it.first.score() }
        val gain = if (selected == null) 0.0 else selected.first.score() - current.score()
        if (selected == null || !force && gain < UPGRADE_MIN_GAIN || gain <= 0) {
            // Only what the account answered: a request that failed is asked again next time.
            if (answered) noUpgrade[videoId] = ask
            return@withContext false
        }
        val best = selected.first
        TrackLog.d(TAG, "upgrade for $videoId: ${current.kbps} kbps ${current.mimeType} -> ${best.kbps} kbps ${best.mimeType}")
        upgrades[videoId] = Resolved(best.url, SystemClock.elapsedRealtime())
        upgradeInfo[videoId] = selected
        UpgradedTracks.add(videoId)
        true
    }

    /**
     * The URL for an upgraded track: the pinned one while it's fresh,
     * otherwise a new search, otherwise the normal stream.
     */
    suspend fun resolveUpgrade(videoId: String): String {
        upgrades[videoId]?.takeIf { SystemClock.elapsedRealtime() - it.at < URL_TTL_MS }?.let { return it.url }
        if (served[videoId] == null) resolve(videoId)
        if (findUpgrade(videoId, force = true)) upgrades[videoId]?.let { return it.url }
        return resolve(videoId)
    }

    /**
     * Forgets [videoId]'s upgrade after its better stream failed in play, so
     * the track goes back to, and stays on, the stream it started on.
     */
    fun dropUpgrade(videoId: String) {
        upgrades.remove(videoId)
        upgradeInfo.remove(videoId)
        UpgradedTracks.remove(videoId)
    }

    /** Kbps and codec the current stream started on, for the menu's "Upgrade quality" row. */
    fun servedLabel(videoId: String): String? = served[videoId]?.let { "${it.kbps} kbps ${if ("opus" in it.mimeType) "Opus" else "AAC"}" }

    /**
     * A track this app cannot play, for a reason that will read the same in ten
     * seconds — an age gate no session gets past, a takedown, a region block.
     *
     * Its own type because everything above the resolver has to be able to tell
     * it apart from a failure worth retrying, and the layers in between are
     * ExoPlayer's: a load error carries whatever exception it was given and
     * nothing else, so the distinction has to travel in the type. See
     * [PlaybackService][com.opentune.playback.PlaybackService]'s load-error
     * policy and `recoverFrom`.
     */
    class PermanentlyUnplayableException(reason: String) : IOException(reason)

    /**
     * Tracks that have already failed for a reason retrying cannot fix, and
     * until when.
     *
     * This is the single change that turns the observed failure — a track that
     * sits in BUFFERING for minutes on end, hammering youtubei — back into a
     * failure that happens once. Nothing above this object retries *less* than
     * three deep: ExoPlayer's own load-error policy retries the source, this
     * service's `recoverFrom` retries the player, and read-ahead resolves the
     * same track again on its own schedule. Against a permanent refusal every
     * one of those is a full client walk plus a triple extraction — measured in
     * the report at roughly twenty-seven walks and fifty youtubei requests in a
     * 2m41s window, for a track whose answer was settled by the first one.
     *
     * Entries expire rather than being permanent, because the reasons behind
     * them do: an age gate stops mattering the moment the listener signs in
     * (see [forgetUnplayable], called from the login flow), and Google's region
     * and bot verdicts are measured in hours, not sessions. Ten minutes is the
     * same budget [STAND_DOWN_MS] uses, for the same reason — long enough that
     * the storm cannot re-form, short enough that a listener who fixes the
     * cause does not have to restart the app.
     */
    private val unplayable = ConcurrentHashMap<String, Verdict>()

    private class Verdict(val reason: String, val at: Long)

    private fun unplayableReason(videoId: String): String? {
        val entry = unplayable[videoId] ?: return null
        if (SystemClock.elapsedRealtime() - entry.at < UNPLAYABLE_TTL_MS) return entry.reason
        unplayable.remove(videoId)
        return null
    }

    private fun rememberUnplayable(videoId: String, reason: String) {
        if (unplayable.size > MAX_REMEMBERED) unplayable.clear()
        unplayable[videoId] = Verdict(reason, SystemClock.elapsedRealtime())
    }

    /**
     * Forget every verdict recorded above.
     *
     * Signing in is the one event that can turn an age-gated track playable,
     * and signing out the one that can turn it back — so both have to clear
     * this, or the listener who signs in specifically to play a track is told
     * for the next ten minutes that it still cannot be played. The stand-downs
     * go with it: a client refused while anonymous is owed a fresh hearing now
     * that there is a session to send.
     */
    fun onSessionChanged() {
        unplayable.clear()
        standDownUntil.clear()
        refusalsByClient.clear()
        walkDownloads.clear()
        downloadMisses.set(0)
        preferred = null
        upgrades.clear()
        late.newSession()
        InnerTubeXResolver.onSessionChanged()
    }

    private const val UNPLAYABLE_TTL_MS = 10 * 60 * 1000L

    /**
     * One walk per videoId at a time.
     *
     * [AudioCache]'s read-ahead resolves the queued track before it is
     * reached, to warm the cache; if the queue advances faster than that
     * walk finishes, playback calls [resolve] for the same track a second
     * time before the first walk has populated [recent]. Left alone, that is
     * two full client walks in flight for the same track at once, each
     * paying for the other's requests — round trips measured elsewhere in
     * this file at ~250ms stretched past 3s under exactly this contention.
     * A second caller for a videoId already being resolved waits on the
     * first walk instead of starting its own.
     *
     * Parented to [resolverScope] rather than the caller's own coroutine, so
     * that a caller giving up on its own timeout — see
     * [PlaybackService][com.opentune.playback.PlaybackService] —
     * cancels only its own wait, not the walk a second caller may still be
     * waiting on. Being parented elsewhere is also why the walk has to be told
     * whose it is — [TrackLog.about] — rather than inheriting it: this is the
     * single largest producer of lines in the log, and every one of them was
     * previously filed against whatever happened to be playing while the walk
     * ran, which for read-ahead is the track before this one.
     */    private suspend fun coalescedResolve(videoId: String): Stream {
        inFlight[videoId]?.let { return it.await() }
        // Started lazily so that losing the race below costs nothing: the walk
        // that gets discarded has not run a line, so cancelling it fires no
        // requests and leaves no half-finished deferred behind.
        val walk = resolverScope.async(TrackLog.about(videoId), start = CoroutineStart.LAZY) {
            resolveUncached(videoId)
        }
        val running = inFlight.putIfAbsent(videoId, walk)
        if (running != null) {
            walk.cancel()
            return running.await()
        }
        // Unregistered by the walk's own completion rather than by the awaiter,
        // which is the difference between coalescing and only appearing to.
        //
        // This used to be `try { deferred.await() } finally { inFlight.remove }`,
        // and the finally is the bug: the walk is parented to [resolverScope]
        // precisely so a caller giving up does not kill it, so a caller that
        // gives up — which is every read-ahead resolve the queue moves past, and
        // every [PlaybackService] resolve that hits its own timeout — took the
        // still-running walk out of the map on its way out. The next caller then
        // found nothing in flight and started a second full walk against the
        // same videoId, which is exactly what the logs show: two overlapping
        // resolves for one track, 4472ms and 4620ms, 2.8s of them concurrent,
        // each paying for the other's round trips. The doc comment above
        // promised one walk per videoId and the finally guaranteed the opposite.
        walk.invokeOnCompletion { inFlight.remove(videoId, walk) }
        walk.start()
        return walk.await()
    }

    private val inFlight = ConcurrentHashMap<String, Deferred<Stream>>()

    private val resolverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The two ways to a stream that [resolveUncached] switches between. */
    enum class Engine(val label: String) { OWN("YouTube Music · backup"), INNERTUBEX("YouTube Music") }

    /**
     * The engine the next track starts on. InnerTubeX by default, as it picks
     * Opus and carries YouTube's loudness figure; after it fails, the walk
     * leads until [ENGINE_RETRY_MS] has passed, then InnerTubeX gets its turn
     * back.
     */
    @Volatile
    private var engine = Engine.INNERTUBEX
        get() {
            if (field == Engine.OWN && SystemClock.elapsedRealtime() - switchedAt > ENGINE_RETRY_MS) field = Engine.INNERTUBEX
            return field
        }

    private var switchedAt = 0L

    /** InnerTubeX still at work on a song the other engine has served by now. */
    private val late = LateAttempt { lead(Engine.OWN) }

    private fun onEngineWorked(e: Engine, videoId: String) {
        if (e == Engine.INNERTUBEX) late.inTime() else late.gaveUp()
        lead(e)
        served(e, videoId)
    }

    /** The next track starts on [e]. */
    private fun lead(e: Engine) {
        if (engine != e) {
            TrackLog.d(TAG, "switching to ${e.label}")
            switchedAt = SystemClock.elapsedRealtime()
        }
        engine = e
    }

    private fun served(e: Engine, videoId: String) {
        sourceEngines[videoId] = e.label
        NerdStats.onEngine(e.label)
    }

    /**
     * Asks InnerTubeX for a stream and probes it like any other URL. A client
     * variant whose URL fails the probe is excluded and the next one asked,
     * up to [INNERTUBEX_ATTEMPTS] times. Any failure is a null, so the other
     * engine gets its turn.
     */
    private suspend fun innerTubeXStream(videoId: String, maxKbps: Int, requireM4a: Boolean = false): Stream? {
        val skip = mutableSetOf<String>()
        repeat(INNERTUBEX_ATTEMPTS) {
            val found = try {
                withTimeoutOrNull(INNERTUBEX_TIMEOUT_MS) { InnerTubeXResolver.extract(videoId, maxKbps, skip, requireM4a) }
            } catch (e: CancellationException) {
                // InnerTubeX cancels its own requests when another song's lookup changes the
                // visitor id. That's no cancelling of this one: asked again.
                currentCoroutineContext().ensureActive()
                return@repeat
            } catch (e: Throwable) {
                // Errors as well as exceptions: it is third-party code, and a
                // linkage error here must not take the track down with it.
                TrackLog.w(TAG, "InnerTubeX failed for $videoId: ${e.javaClass.simpleName}: ${e.message}")
                return null
            } ?: return null
            if (probe(found.url) == Probe.OK) {
                found.loudnessDb?.let { keepLoudness(videoId, it) }
                TrackLog.d(TAG, "InnerTubeX served $videoId via ${found.clientName} at ${found.kbps} kbps")
                return Stream(found.url, found.kbps, found.mimeType)
            }
            InnerTubeXResolver.exclude(videoId, found.profileId)
            skip += found.profileId
        }
        return null
    }

    /**
     * The headers a media fetch for [url] has to send: InnerTubeX's own for a
     * URL it minted, otherwise the minting client's, read off the URL.
     */
    fun mediaHeadersFor(url: String): Map<String, String> =
        InnerTubeXResolver.headersFor(url) ?: PlayerClient.forStreamUrl(url).mediaHeaders()

    private suspend fun resolveUncached(videoId: String): Stream {
        val resolveStart = SystemClock.elapsedRealtime()
        val stream = try {
            val own: suspend () -> Stream? = {
                timed("$videoId playerStream") { playerStream(videoId, ::rankForPlayback) }
                    ?: timed("$videoId authenticatedWebRemixStream") { authenticatedWebRemixStream(videoId, ::rankForPlayback) }
            }
            val itx: suspend () -> Stream? = {
                timed("$videoId innerTubeXStream") { innerTubeXStream(videoId, AppSettings.effectiveAudioQuality.maxKbps) }
            }
            // Auto switch: whichever engine served the last track goes first,
            // the other is the fallback, and NewPipe's extraction is the last resort.
            // A first engine with no stream after [ENGINE_HEDGE_MS] gets the other asked
            // beside it, rather than only once it has given up. Whichever serves the track
            // leads the next ones, but InnerTubeX that was only slow keeps its lead.
            val firstEngine = engine
            val secondEngine = if (firstEngine == Engine.INNERTUBEX) Engine.OWN else Engine.INNERTUBEX
            fun ask(e: Engine) = if (e == Engine.INNERTUBEX) itx else own
            val session = late.session
            EngineRace.run(
                resolverScope, TrackLog.about(videoId), ENGINE_HEDGE_MS, ask(firstEngine), ask(secondEngine),
                started = { TrackLog.d(TAG, "${firstEngine.label} has no stream for $videoId after ${ENGINE_HEDGE_MS}ms; asking ${secondEngine.label} beside it") },
            )?.let { won ->
                val slow = won.late
                if (slow != null && firstEngine == Engine.INNERTUBEX) {
                    served(secondEngine, videoId)
                    late.letFinish(slow, session)
                } else {
                    slow?.cancel()
                    onEngineWorked(if (won.first) firstEngine else secondEngine, videoId)
                }
                won.value
            }
                ?: run {
                    TrackLog.w(TAG, "every player client and InnerTubeX failed for $videoId; falling back to extraction")
                    timed("$videoId newPipeStream") { newPipeStream(videoId, ::pickForQuality) }
                        .also { onEngineWorked(Engine.OWN, videoId); sourceEngines[videoId] = "NewPipe" }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) {
            // Every strategy above either runs third-party extraction code or
            // drives YouTube's player JavaScript, so any of them can turn out to
            // have been compiled against an API this OS version does not carry.
            // That arrives as an Error, which the clause below does not catch and
            // no caller of this function catches either — ExoPlayer's loader
            // thread least of all, which is where it surfaced as a process kill
            // rather than a failed track. Converted here, at the one point every
            // strategy passes through, so the answer is the same wherever the
            // linkage failure came from.
            TrackLog.w(
                TAG,
                "resolve hit a linkage failure for $videoId after " +
                        "${SystemClock.elapsedRealtime() - resolveStart}ms: ${e.javaClass.name}: ${e.message}",
                e,
            )
            throw IOException("Stream resolution cannot run on this device: $e", e)
        } catch (e: Exception) {
            // The one path out of here that said nothing at all. A resolve that
            // throws is handed to ExoPlayer as a load error, which retries it on
            // a backoff of its own — so the symptom is a track that sits in
            // BUFFERING and walks the clients again every thirty seconds, with
            // no line anywhere naming what actually went wrong. The stack trace
            // is the point: the failure is usually several frames inside
            // NewPipe, where the message alone ("null", commonly) identifies
            // nothing.
            TrackLog.w(
                TAG,
                "resolve failed for $videoId after ${SystemClock.elapsedRealtime() - resolveStart}ms: " +
                        "${e.javaClass.name}: ${e.message}",
                e,
            )
            // Recorded before it is rethrown, so the retries stacked above this
            // — ExoPlayer's, the service's, read-ahead's — are answered from
            // memory instead of each one walking seven clients and extracting
            // three times against a refusal that is never going to soften.
            permanentReason(e)?.let { reason ->
                rememberUnplayable(videoId, reason)
                TrackLog.w(TAG, "$videoId is not playable: $reason; not asking again for 10 minutes")
                throw PermanentlyUnplayableException(reason)
            }
            later.failed(videoId)
            throw e
        }
        later.worked(videoId)
        TrackLog.d(TAG, "TIMING $videoId total resolve: ${SystemClock.elapsedRealtime() - resolveStart}ms")
        return stream
    }

    /** Logs how long [block] took, whatever it returns — a timing probe, not a control flow change. */
    private suspend inline fun <T> timed(label: String, block: suspend () -> T): T {
        val start = SystemClock.elapsedRealtime()
        return block().also { TrackLog.d(TAG, "TIMING $label: ${SystemClock.elapsedRealtime() - start}ms") }
    }

    /**
     * Tried after [playerStream] and before extraction, and only when there is
     * a session to send: [PlayerClient.WEB_REMIX] carrying the signed-in
     * listener's own cookie.
     *
     * The anonymous walk in [playerStream] is refused on sight far more often
     * than not right now — every device client answering "sign in to confirm
     * you're not a bot" to a request that, honestly, isn't signed in. A real
     * session cookie on a browser-shaped client is the one case that isn't an
     * anonymous device pretending otherwise, which is why it is asked at all,
     * rather than left at the reputation an earlier cookie-less attempt earned
     * it — the one that got it dropped from [CLIENTS] entirely.
     *
     * It is asked *after* that walk rather than ahead of it because of what it
     * costs when it doesn't work. WEB_REMIX is a web client, so its formats
     * come back ciphered without exception, so this is the one path that has to
     * solve a signature on every single track — and a signature that cannot be
     * solved is not a cheap no. Ahead of the walk that made every track pay for
     * the most expensive failure available before anything cheaper was tried;
     * behind it, the clients that answer in one round trip get their say first
     * and this is reached only on tracks that were already failing. See
     * [jsPlayerMutex] for what the expensive failure actually was.
     *
     * Anything short of a working URL — no cookie, a refusal, a format that
     * won't unlock, a probe that fails — falls through to null rather than
     * throwing, so a bad guess here never costs more than the one round trip.
     */
    private suspend fun authenticatedWebRemixStream(
        videoId: String,
        select: (JsonObject) -> List<Format>,
    ): Stream? {
        if (Innertube.cookie == null) return null
        // Every format this client returns is ciphered, so with the solver
        // broken there is nothing here but a round trip and a log line. The
        // signed-in device clients in [playerStream] are the route that works.
        if (signatureSolverBroken) return null
        return try {
            timed("$videoId WEB_REMIX ensureVisitorData") { Innertube.ensureVisitorData() }
            val timestamp = timed("$videoId WEB_REMIX getSignatureTimestamp") {
                signatureTimestamp(videoId)
            }
            val response = timed("$videoId WEB_REMIX player()") {
                Innertube.player(videoId, PlayerClient.WEB_REMIX, timestamp, authenticated = true)
            }
            val candidates = select(response)
            if (candidates.isEmpty()) return null
            var format: Format? = null
            var url: String? = null
            timed("$videoId WEB_REMIX streamUrl") {
                for (candidate in candidates) {
                    val unlocked = streamUrl(videoId, candidate)
                        ?.let { patchClientVersion(it, PlayerClient.WEB_REMIX.clientVersion) }
                    if (unlocked != null) {
                        format = candidate
                        url = unlocked
                        break
                    }
                }
            }
            val picked = format ?: return null
            val playable = url ?: return null
            if (timed("$videoId WEB_REMIX probe") { probe(playable) } != Probe.OK) return null
            TrackLog.d(TAG, "resolved $videoId via authenticated WEB_REMIX @ ${picked.kbps}kbps")
            Stream(playable, picked.kbps, picked.mimeType)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.d(TAG, "authenticated WEB_REMIX failed for $videoId: ${e.message}")
            null
        }
    }

    /**
     * A resolved stream: the URL, and what the format behind it turned out to
     * be. Playback only ever needs the URL; a download needs the rest of it to
     * name the file and declare its type.
     */
    class Stream(val url: String, val kbps: Int, val mimeType: String) {

        /**
         * The container these bytes are actually in, which is not always what
         * names them.
         *
         * Nothing here transcodes or remuxes — what googlevideo sends is what
         * lands on disk — so the extension has to describe the bytes rather
         * than the codec inside them. YouTube's Opus is Opus-in-WebM, and the
         * two sources disagree about how to say so: the player endpoint calls
         * it `audio/webm; codecs="opus"` and NewPipe calls it `audio/opus`.
         * Taking the latter at face value would write a WebM file named
         * `.opus`, and an `.opus` file is expected to be Ogg — which is how a
         * perfectly good download ends up refusing to open in half the players
         * on the device.
         *
         * Downloads no longer reach the WebM branch — [resolveForDownload]
         * takes MP4 or nothing — but playback still hands Opus around, and a
         * file an older build already wrote is still a `.webm` this app has to
         * be able to describe.
         */
        val downloadExtension: String
            get() = when {
                "mp4" in mimeType || "m4a" in mimeType -> "m4a"
                else -> "webm"
            }

        /** What the media store should be told this file is. */
        val downloadMimeType: String
            get() = if (downloadExtension == "m4a") "audio/mp4" else "audio/webm"
    }

    /**
     * As [resolve], but for a file being kept rather than a stream being heard:
     * the best format the *download* setting allows, and no connection has a
     * say. Opus-in-WebM is preferred for app-private downloads; exported files
     * require AAC-in-MP4 because Android's Music collection rejects WebM.
     *
     * Every adaptive audio format YouTube offers is either AAC in MP4 or Opus
     * (or Vorbis) in WebM. Android's media store will not mint an audio row for
     * `audio/webm` — measured on-device as
     * `IllegalArgumentException: Unsupported MIME type audio/webm` out of
     * `ContentResolver.insert`, thrown before a single byte has been fetched.
     * App-private storage has no such restriction, so it keeps Opus; an export
     * asks for MP4 from the start instead of discovering the restriction when
     * it creates the destination.
     *
     * There is no "best available" fallback below. A walk that takes another
     * container can no longer fulfil the destination already chosen: WebM
     * cannot be exported through the Music collection, and silently replacing
     * a requested private Opus download with AAC changes its codec. Running out
     * of the required ladder is therefore a failure with a sentence attached.
     *
     * The required format is demanded across *every* client before any of them
     * is allowed to give up, because a per-client walk cannot tell a client
     * without that format from a client that has been refused the track.
     *
     * Nothing here touches [recent]. That cache exists to keep ExoPlayer's
     * re-opens off the network, and its entries are picked under the *playback*
     * ceiling — seeding it from here would hand a capped connection a stream it
     * was capped to avoid, and reading from it would hand a download whatever
     * bitrate playback happened to settle for. Both directions are wrong, and
     * they are wrong independently of what [maxKbps] says.
     *
     * The whole thing is attempted twice, for the case where a client is turned
     * away with "Sign in to confirm you're not a bot": [playerStream] mints a
     * fresh visitor id and retries that one client, but `mintedFreshVisitor` is
     * scoped to a single walk, so a bot check late in the list burns the retry
     * and the new id benefits only the *next* resolve. The second walk is what
     * turns that into one download that works. It is worth knowing what it
     * cannot do: a client whose URL failed to probe was stood down by that
     * failure and is skipped on the way round again, so the second attempt is
     * the same walk minus its refusals, not a clean one. Bot checks it can fix;
     * refusals it cannot.
     *
     * Which is why extraction sits behind both. When every client is refusing
     * — the observed state, with the VR clients bot-checked and iOS minting
     * URLs that 403 — [resolve] still gets audio, because it falls through to
     * NewPipe and re-derives the URL itself. A download reaching the same wall
     * has to do the same thing or it fails while the track it is refusing to
     * save is audibly playing.
     *
     * @param maxKbps the ceiling from
     *   [DownloadQuality][com.opentune.data.settings.DownloadQuality].
     *   Passed in rather than read here so that one download resolves at one
     *   bitrate: a setting changed mid-fetch, or a re-resolve after a refusal
     *   (see [Downloader.fetch][com.opentune.download.Downloader.fetch]),
     *   must not splice two different renditions into one file.
     */
    suspend fun resolveForDownload(
        videoId: String,
        maxKbps: Int,
        requireM4a: Boolean = false,
    ): Stream {
        val stream = downloadStream(videoId, maxKbps, requireM4a)
        val allowed = if (requireM4a) setOf("m4a") else setOf("m4a", "webm")
        check(stream.downloadExtension in allowed) {
            com.opentune.i18n.Tr.f("Can't save {0} — try again", stream.mimeType)
        }
        return stream
    }

    private suspend fun downloadStream(videoId: String, maxKbps: Int, requireM4a: Boolean): Stream =
        withContext(TrackLog.about(videoId)) {
            init

            // Whether any client offered AAC at all, as distinct from whether one
            // could be turned into a working URL. Those are different failures and
            // only one of them is worth telling someone to try again about: a track
            // no client has an MP4 for will not have one in five minutes either,
            // while an MP4 that won't probe is a bad afternoon on Google's side.
            var offered = false

            // The engine the songs play on goes first here too. While YouTube refuses [CLIENTS],
            // walking them first held up a download InnerTubeX had an address for, and swapped
            // the visitor id InnerTubeX was being served with. Not for a low ceiling or for MP4:
            // InnerTubeX only has its best or its smallest to give, and picks Opus.
            leadingFirst(
                leads = !requireM4a && maxKbps >= com.opentune.data.settings.AudioQuality.HIGH.maxKbps && engine == Engine.INNERTUBEX && !downloadsWalkFirst(videoId),
                innerTubeX = {
                    com.opentune.playback.SongFirst.await()
                    innerTubeXStream(videoId, maxKbps, requireM4a)?.also { downloadMisses.set(0) }
                },
                // InnerTubeX has no ceiling of its own: over it, the walk may have a smaller one.
                // A tenth over is still the 160 kbps Opus, whose rate varies.
                fits = { it.downloadExtension == "webm" && it.kbps - it.kbps / 10 <= maxKbps },
                walk = walk@{
                    repeat(DOWNLOAD_ATTEMPTS) { attempt ->
                        if (attempt > 0) delay(DOWNLOAD_RETRY_MS)
                        com.opentune.playback.SongFirst.await()
                        // Fresh each time. Responses are only cached once a client has
                        // answered, and re-deriving a URL from a cached response produces
                        // the same URL that just failed to probe — so carrying the map
                        // across attempts would make every attempt after the first a
                        // no-op.
                        val responses = mutableMapOf<PlayerClient, JsonObject>()
                        playerStream(
                            videoId,
                            { response ->
                                val candidates = if (requireM4a) {
                                    pickAac(response, maxKbps)
                                } else {
                                    pickOpus(response, maxKbps)
                                }
                                candidates.also { if (it.isNotEmpty()) offered = true }
                            },
                            responses,
                        )?.let { return@walk it }
                    }
                    null
                },
                // One track says little; after a few in a row the next don't wait for it to give up again.
                gaveUp = {
                    walkDownloadsFirst(videoId)
                    if (downloadMisses.incrementAndGet() >= REFUSALS_BEFORE_STANDING_DOWN) walkDownloadsFirst(ANY_DOWNLOAD)
                },
            )?.takeIf { !requireM4a || it.downloadExtension == "m4a" }
                ?.let { return@withContext it }

            // Not "try again later" — every client being refused at once is a state
            // that lasts hours, and it is precisely the state [resolve] extracts its
            // way out of. The failsafe changes how the URL is found, not which
            // container the destination can accept.
            val format = if (requireM4a) "MP4" else "Opus"
            TrackLog.w(TAG, "no client or InnerTubeX minted a usable $format URL for $videoId; extracting")
            // One extraction runs at a time: the song being waited for goes first.
            com.opentune.playback.SongFirst.await()
            runCatching {
                newPipeStream(videoId) { candidates ->
                    // Capped the same way as the player-response selection, off
                    // the same setting, or the failsafe would quietly hand back
                    // a rendition the user said they didn't want to keep.
                    val matching = candidates.filter {
                        if (requireM4a) it.second.isM4a else it.second.isWebmOpus
                    }
                    underCeiling(matching, maxKbps)
                        ?.also { offered = true }
                }
            }.onSuccess { return@withContext it }
                .onFailure { TrackLog.w(TAG, "extraction found no $format for $videoId: ${it.message}") }

            if (offered) error("Couldn't reach a downloadable copy just now — try again")
            error("No downloadable audio for this track")
        }

    /**
     * InnerTubeX's stream before the [walk] when it [leads] and the stream [fits], otherwise
     * after it: a stream that didn't fit is still better than none. [gaveUp] is told when it led
     * with nothing and the walk had a stream.
     */
    internal suspend fun <T : Any> leadingFirst(
        leads: Boolean,
        innerTubeX: suspend () -> T?,
        fits: (T) -> Boolean,
        walk: suspend () -> T?,
        gaveUp: () -> Unit,
    ): T? {
        val first = if (leads) innerTubeX() else null
        if (first != null && fits(first)) return first
        val walked = walk() ?: return if (leads) first else innerTubeX()
        if (leads && first == null) gaveUp()
        return walked
    }

    /**
     * The downloads the walk goes first for, and until when: a track's, or all under
     * [ANY_DOWNLOAD]. Apart from [engine], so a download never changes what songs play on.
     */
    private val walkDownloads = ConcurrentHashMap<String, Long>()

    /** Downloads in a row that InnerTubeX had nothing for and the walk did. */
    private val downloadMisses = java.util.concurrent.atomic.AtomicInteger()

    private fun walkDownloadsFirst(key: String) {
        walkDownloads[key] = SystemClock.elapsedRealtime() + ENGINE_RETRY_MS
    }

    internal fun downloadsWalkFirst(videoId: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        walkDownloads.values.removeAll { it <= now }
        return videoId in walkDownloads.keys || ANY_DOWNLOAD in walkDownloads.keys
    }

    /** A download's address was refused after its probe: its next try has the walk first, and skips that client. */
    internal fun onDownloadRefused(url: String, responseCode: Int) {
        if (responseCode in REFUSAL_CODES) InnerTubeXResolver.onRefused(url)?.let(::walkDownloadsFirst)
    }

    /**
     * Walks [CLIENTS] until one produces a URL that actually serves audio.
     *
     * Every step is allowed to fail without taking the attempt with it: a
     * client can be refused the track, hand back formats none of which [select]
     * accepts or none of which can be unciphered, or mint a URL that turns out
     * to be dead. Only running out of clients is a failure.
     *
     * [responses] memoises the player response per client for the caller that
     * walks twice — see [resolveForDownload]. A client that is asked again
     * inside one walk is a bug, not a cost, so the default is a fresh map.
     *
     * @return the validated stream, or null to fall through to [newPipeStream].
     */
    private suspend fun playerStream(
        videoId: String,
        select: (JsonObject) -> List<Format>,
        responses: MutableMap<PlayerClient, JsonObject> = mutableMapOf(),
    ): Stream? {
        // Before anything asks. Without one, the good clients refuse outright
        // and the rest hand back URLs that only *look* like they work — see
        // [Innertube.ensureVisitorData].
        timed("$videoId ensureVisitorData") { Innertube.ensureVisitorData() }

        var timestamp: Int? = null
        var mintedFreshVisitor = false
        // One signed-in retry per client per walk. Without the bound, a client
        // that answers the age gate with the same age gate signed in would be
        // asked twice for every walk, and there are seven of them.
        val triedSignedIn = mutableSetOf<PlayerClient>()

        for (client in clientOrder()) {
            if (isStoodDown(videoId, client)) continue
            val clientStart = SystemClock.elapsedRealtime()
            try {
                // Only fetched once, and only if a client that needs it is
                // reached — it costs a download of YouTube's player JavaScript.
                if (client.needsSignatureTimestamp && timestamp == null) {
                    timestamp = timed("$videoId getSignatureTimestamp") {
                        signatureTimestamp(videoId)
                    } ?: continue
                }

                val response = responses[client] ?: try {
                    timed("$videoId ${client.clientName} player()") { Innertube.player(videoId, client, timestamp) }
                } catch (e: Innertube.UnplayableException) {
                    when {
                        // The fix for the reported bug, and the only one that
                        // makes an age-restricted track actually play.
                        //
                        // The refusal here is "Sign in to confirm your age" (or,
                        // from the iOS and Android clients, "This video may be
                        // inappropriate for some users"), and it is a statement
                        // about the *request*, not the track: the same client
                        // asked again carrying the listener's session is
                        // answered OK. Worth doing on these clients in
                        // particular because they return plain `url` fields — so
                        // this route never touches YouTube's player JavaScript,
                        // which is the thing that is currently broken. Before
                        // this, the only path with a hope of an age-gated track
                        // was [authenticatedWebRemixStream], whose formats are
                        // ciphered without exception, so a track YouTube was
                        // perfectly willing to serve failed on the signature
                        // solve instead. See [onSignatureSolverBroken].
                        e.isAgeGate && Innertube.cookie != null && !triedSignedIn.contains(client) -> {
                            triedSignedIn.add(client)
                            TrackLog.d(
                                TAG,
                                "${client.clientName} wants an age check for $videoId; asking again signed in",
                            )
                            timed("$videoId ${client.clientName} player() signed in") {
                                Innertube.player(videoId, client, timestamp, authenticated = true)
                            }
                        }
                        // A visitor id can be burned while the session around it
                        // is fine, and the only symptom is being called a bot.
                        // Worth one fresh id and one more try, once per resolve.
                        e.looksLikeBotCheck && !mintedFreshVisitor -> {
                            mintedFreshVisitor = true
                            TrackLog.d(TAG, "bot check from ${client.clientName}; minting a fresh visitor id")
                            timed("$videoId ensureVisitorData(refresh)") { Innertube.ensureVisitorData(refresh = true) }
                            timed("$videoId ${client.clientName} player() retry") {
                                Innertube.player(videoId, client, timestamp)
                            }
                        }
                        else -> throw e
                    }
                }
                responses[client] = response

                // Answered, but with nothing this app can use. Logged because
                // the two ways that happens are worth telling apart and the
                // timings alone cannot: a client that offers no acceptable
                // format never reaches [streamUrl], so both cases look
                // identical from outside — a `player()` line and then silence.
                val candidates = select(response)
                if (candidates.isEmpty()) {
                    TrackLog.d(TAG, "${client.clientName} offered no usable format for $videoId")
                    refused(videoId, client)
                    continue
                }
                // Down the ladder rather than one shot at the top of it.
                //
                // [select] used to return a single format, and a format that
                // would not unlock ended the client's turn — which conflates two
                // different things: a client being refused the track, and the
                // one format that happened to win on bitrate being the one whose
                // URL could not be unlocked. A response is routinely a mix, some
                // entries with a plain `url` and some ciphered, and ranking by
                // bitrate alone is blind to which is which — so a broken
                // signature solver threw away whole clients that were offering a
                // perfectly serviceable unciphered rung one step down.
                var format: Format? = null
                var url: String? = null
                timed("$videoId ${client.clientName} streamUrl") {
                    for (candidate in candidates) {
                        val unlocked = streamUrl(videoId, candidate)
                            ?.let { patchClientVersion(it, client.clientVersion) }
                        if (unlocked != null) {
                            format = candidate
                            url = unlocked
                            break
                        }
                    }
                }
                // Stopped because the other engine answered (see [EngineRace]), nothing unlocks: that's no refusal.
                currentCoroutineContext().ensureActive()
                val picked = format
                val playable = url
                if (picked == null || playable == null) {
                    TrackLog.d(
                        TAG,
                        "${client.clientName} offered ${candidates.size} format(s) for $videoId but none " +
                                "could be unlocked (${candidates.joinToString { "${it.mimeType} @ ${it.kbps}kbps" }})",
                    )
                    refused(videoId, client)
                    continue
                }

                val verdict = timed("$videoId ${client.clientName} probe") { probe(playable, expectVideo = picked is Video) }
                TrackLog.d(TAG, "TIMING $videoId ${client.clientName} total: ${SystemClock.elapsedRealtime() - clientStart}ms")
                when (verdict) {
                    Probe.OK -> {
                        TrackLog.d(TAG, "resolved $videoId via ${client.clientName} @ ${picked.kbps}kbps")
                        served(client)
                        preferred = client
                        return Stream(playable, picked.kbps, picked.mimeType)
                    }
                    // The client itself is being refused this track; don't
                    // spend another round trip on it for a while.
                    Probe.REFUSED -> {
                        standDown(videoId, client)
                        refused(videoId, client)
                    }
                    // Nobody answered, so this says nothing about the client —
                    // deliberately not counted as a refusal, or a bad minute on
                    // the connection would stand down clients that are fine.
                    Probe.UNREACHABLE -> Unit
                }
                // Which format was rejected, not just that one was: the same
                // client can mint a good URL for one itag and a dead one for
                // another, so without the format this line cannot tell a track
                // being refused from a codec being refused.
                TrackLog.w(
                    TAG,
                    "${client.clientName} minted an unusable URL for $videoId: " +
                            "$verdict for ${picked.mimeType} @ ${picked.kbps}kbps",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A client turned away with "Please sign in" or "confirm you're
                // not a bot" is not being told something about this track. It is
                // being told something about this app's session, and the answer
                // will be the same for the next track and the one after that —
                // which is exactly what the logs show: the same five clients
                // refusing, every track, for a whole session, while the walk
                // asks all of them again each time.
                //
                // That is worth more than the two seconds it spends. Each pass
                // is roughly ten requests, several of them minting a fresh
                // visitor id, and churning identities at that rate is itself
                // the behaviour Google throttles — measured here as every
                // request in a resolve going four to twenty times slower for a
                // stretch, which is the difference between a track starting in
                // three seconds and in twenty. Standing a refused client down
                // for everything, not just for one video, cuts both the wait
                // and the volume that provokes the throttling.
                //
                // A phrase match is the right test only when it matches, and it
                // is one sentence of Google's wording away from not. On this
                // emulator TVHTML5 is turned away with "The page needs to be
                // reloaded." every track — the same refusal, worded so as to
                // contain none of "bot", "unusual traffic" or "sign in" — and so
                // was asked again for every track of the session. Any refusal
                // therefore also counts toward [refused], which needs no
                // vocabulary because it waits for the repetition instead.
                if (e is Innertube.UnplayableException) {
                    if (e.looksLikeBotCheck) standDownEverywhere(client) else refused(videoId, client)
                }
                TrackLog.w(TAG, "${client.clientName} failed for $videoId: ${e.message}")
            }
        }
        return null
    }

    /**
     * [CLIENTS], led by whichever one last worked.
     *
     * Google's decisions apply to the whole app for as long as they last, not
     * to one track, so the client that served the previous song is overwhelmingly
     * likely to serve this one — and starting there is what keeps the common
     * case at a single round trip.
     */
    private fun clientOrder(): List<PlayerClient> {
        val first = preferred ?: return CLIENTS
        return listOf(first) + CLIENTS.filterNot { it == first }
    }

    @Volatile
    private var preferred: PlayerClient? = null

    // ---- Format selection ---------------------------------------------------

    /** What the client walk needs of a format, audio or video, to unlock it. */
    private interface Format {
        val url: String?
        val signatureCipher: String?
        val kbps: Int
        val mimeType: String
    }

    /** One audio entry of a player response, before its URL has been unlocked. */
    private class Audio(
        override val url: String?,
        override val signatureCipher: String?,
        override val kbps: Int,
        override val mimeType: String,
    ) : Format {
        /**
         * YouTube's Opus is always carried in WebM and its AAC always in MP4 —
         * there is no Opus-in-MP4 on this endpoint — so the container the mime
         * type names is enough to tell the two ladders apart, and the container
         * is the thing a download actually cares about.
         */
        val isAac: Boolean get() = "mp4" in mimeType.lowercase(Locale.ROOT)
        val isOpus: Boolean get() = "opus" in mimeType.lowercase(Locale.ROOT)

        /** Bitrate in AAC-equivalent terms: Opus matches AAC at about two thirds the rate. */
        val qualityScore: Double get() = if (isOpus) kbps * OPUS_EFFICIENCY else kbps.toDouble()
    }

    /**
     * One video entry of a player response, before its URL has been unlocked.
     * [muxed] entries (YouTube's progressive formats) carry their own audio;
     * the rest are video-only and need an audio track merged in to play.
     */
    internal class Video(
        override val url: String?,
        override val signatureCipher: String?,
        override val kbps: Int,
        override val mimeType: String,
        val width: Int,
        val height: Int,
        val muxed: Boolean,
    ) : Format

    private const val OPUS_EFFICIENCY = 1.5

    /** An upgrade has to gain this much, in AAC-equivalent kbps, to be worth a swap. */
    private const val UPGRADE_MIN_GAIN = 64.0

    private fun audioFormats(response: JsonObject): List<Audio> {
        rememberLoudness(response)
        rememberVideo(response)
        // The description carries the song's credits; kept so View credits needs no request of its own.
        com.opentune.data.metadata.SongCreditsRepository.remember(response)
        return audioFormatList(response)
    }

    /**
     * YouTube's loudness figure for each track it answered, in dB relative to
     * its playback reference (positive is louder). Kept for the process's
     * lifetime; [com.opentune.playback.PlaybackService] turns it into one fixed
     * gain per track, the way YouTube itself normalizes.
     */
    private val loudness = ConcurrentHashMap<String, Double>()

    fun loudnessDbFor(videoId: String): Double? = loudness[videoId] ?: LoudnessStore.get(videoId)

    private fun keepLoudness(videoId: String, db: Double) {
        loudness[videoId] = db
        LoudnessStore.put(videoId, db)
    }

    /** The best video format seen for each track, kept for the process's lifetime. */
    private val videos = ConcurrentHashMap<String, Video>()

    /**
     * Whether a probed video URL is already held for [videoId]. A parsed
     * response offering a video format is not enough to light the switch:
     * no URL was ever resolved for it, and resolving one at load time is
     * exactly what failed under load. Only a URL in hand counts.
     */
    fun hasVideo(videoId: String): Boolean =
        VideoAvailability.known(videoId) == true || links.containsKey(videoId) ||
                (videoUrls.containsKey(videoId) && artTracks[videoId] == false)

    /** Whether the video question has a settled answer for [videoId], either way. */
    fun videoKnown(videoId: String): Boolean =
        VideoAvailability.known(videoId) != null || VideoAvailability.knownNoLink(videoId) || videoId in noVideo || links.containsKey(videoId) ||
                (videoUrls.containsKey(videoId) && artTracks[videoId] == false)

    /** The music video linked to [videoId], an art track, when one was found (see [VideoLinks]). */
    fun videoLinkOf(videoId: String): VideoLink? = links[videoId]

    /** Art tracks' music videos, found this session; looked for again after a restart. */
    private val links = ConcurrentHashMap<String, VideoLink>()

    /** Each art track as its watch queue lists it, with its other version there (its music video) where it has one. */
    private val artSongs = ConcurrentHashMap<String, Pair<com.opentune.data.model.Song, com.opentune.data.model.Song?>>()

    /**
     * Looks for the music video of [videoId], an art track: the other version its
     * watch queue pairs it with, else the first few videos a search for it finds.
     * One whose length without its stretches that aren't the song matches the
     * song's, and whose picture resolves, is linked. Null when the search
     * couldn't be made, so nothing is settled.
     */
    private suspend fun linkVideo(videoId: String): Boolean? {
        val (song, paired) = artSongs[videoId] ?: return false
        val songMs = VideoLinks.lengthOf(song).takeIf { it > 0 } ?: return false
        val found = try {
            withContext(Dispatchers.IO) {
                InnertubeParser.parseSearchPage(
                    Innertube.search("${song.title} ${song.artist}", com.opentune.data.model.SearchFilter.VIDEOS.params),
                    includeVideos = true,
                ).rows
            }.mapNotNull { (it as? com.opentune.data.model.SearchResult.Track)?.song }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "Couldn't search for ${song.title}'s music video: ${e.javaClass.simpleName}: ${e.message}")
            if (paired == null) return null
            emptyList()
        }
        val candidates = (listOfNotNull(paired) + found.filter { VideoLinks.sameSong(song, it) }.take(VideoLinks.CANDIDATES))
            .distinctBy { it.videoId }
        for (video in candidates) {
            // The stretches that aren't the song are left out of the picture to keep it in step
            // with the song's audio, whether or not the player skips them in music videos.
            val segments = com.opentune.data.sponsorblock.SponsorBlock.segments(video.videoId, setOf(com.opentune.data.lyrics.LyricsGaps.CATEGORY))
            val link = VideoLinks.check(songMs, video.videoId, VideoLinks.lengthOf(video), segments)
            if (link == null) {
                TrackLog.d(TAG, "${video.videoId} isn't ${song.title}'s music video at its length")
                continue
            }
            if (!link.inOnePiece()) {
                TrackLog.d(TAG, "${video.videoId} leaves out a stretch partway through, which the player can't play over ${song.title}")
                continue
            }
            // Its own title says what it is: a lyric video, a fan edit, a subtitled copy
            // aren't the song's music video. Watch queues pair a song with those too.
            val (title, channel) = aboutVideo(video.videoId) ?: continue
            if (VideoLinks.notTheVideo(song.title, title)) {
                TrackLog.d(TAG, "${video.videoId} isn't ${song.title}'s music video: \"$title\"")
                continue
            }
            // The official music video, or one on the artist's own channel (YouTube Music
            // files an artist's own upload as anyone's): a fan's upload at the song's length
            // is mostly its title over a still picture, and another art track no video at all.
            if (isArtTrack(video.videoId) == null) continue
            val type = videoTypes[video.videoId]
            if (type == ART_TRACK || (type != OFFICIAL_VIDEO && !VideoLinks.byTheArtist(song, channel))) {
                TrackLog.d(TAG, "${video.videoId} isn't ${song.title}'s music video: $type on $channel")
                continue
            }
            if (!videoAvailable(video.videoId)) continue
            // A still picture streams at a trickle: 80 kbps for a whole song's 1080p.
            val kbps = videoKbps[video.videoId]
            if (kbps != null && kbps < STILL_PICTURE_KBPS) {
                TrackLog.d(TAG, "${video.videoId} is a still picture at $kbps kbps, not ${song.title}'s music video")
                continue
            }
            TrackLog.d(TAG, "${song.title} ($videoId) plays over its music video ${video.videoId}, ${link.gaps.size} stretch(es) left out")
            links[videoId] = link
            return true
        }
        return false
    }

    /**
     * Songs asked about as art tracks: true for one, false for anything else. An
     * art track's "video" is the song over a still of its cover, so it has no
     * music video to switch to, though its picture streams resolve like any other.
     */
    private val artTracks = ConcurrentHashMap<String, Boolean>()

    /** YouTube Music's kind of video for each song asked about in [isArtTrack]; empty when it named none. */
    private val videoTypes = ConcurrentHashMap<String, String>()

    /** Whether [videoId] is an art track, asked of YouTube Music once; null when it couldn't be asked. */
    private suspend fun isArtTrack(videoId: String): Boolean? {
        artTracks[videoId]?.let { return it }
        val queue = try {
            withContext(Dispatchers.IO) { Innertube.next(videoId) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            TrackLog.w(TAG, "Couldn't tell whether $videoId is an art track: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        val type = InnertubeParser.musicVideoType(queue, videoId)
        videoTypes[videoId] = type.orEmpty()
        val art = type == ART_TRACK
        if (art) {
            val versions = InnertubeParser.parseWatchQueue(queue, allVersions = true)
            versions.firstOrNull { it.videoId == videoId }?.let { song ->
                val other = com.opentune.data.comments.SongComments.counterpart(queue, videoId)
                artSongs[videoId] = song to other?.let { id -> versions.firstOrNull { it.videoId == id } }
            }
        }
        return art.also { artTracks[videoId] = it }
    }

    private const val ART_TRACK = "MUSIC_VIDEO_TYPE_ATV"
    private const val OFFICIAL_VIDEO = "MUSIC_VIDEO_TYPE_OMV"

    /** Under this, a picture is a still: a moving one, even at 480p, takes several times more. */
    private const val STILL_PICTURE_KBPS = 200

    /**
     * [videoId]'s own title and the channel it's on, as YouTube gives them to anyone who
     * embeds it. YouTube Music's rows tidy the title ("hideaway" for "hideaway (Official
     * Lyric Video)") and credit the artist whoever uploaded it. Null when it couldn't be asked.
     */
    private suspend fun aboutVideo(videoId: String): Pair<String, String>? = try {
        withContext(Dispatchers.IO) {
            val url = "https://www.youtube.com/oembed?format=json&url=https://www.youtube.com/watch?v=$videoId"
            com.opentune.data.Http.client.newCall(okhttp3.Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val o = kotlinx.serialization.json.Json.parseToJsonElement(response.body?.string().orEmpty()) as? kotlinx.serialization.json.JsonObject
                    ?: return@use null
                fun text(key: String) = (o[key] as? kotlinx.serialization.json.JsonPrimitive)?.content
                (text("title") ?: return@use null) to text("author_name").orEmpty()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        TrackLog.w(TAG, "Couldn't look up video $videoId: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    /** Tracks a client walk answered for, none of which offered a playable video. */
    private val noVideo = ConcurrentHashMap.newKeySet<String>()

    /** Video resolves in flight, by video and size, shared by warm-up and prefetch. */
    private val videoFlights = ConcurrentHashMap<String, Deferred<String?>>()

    /**
     * Video stream URLs already resolved, by song. A load opens its stream
     * several times over, and re-walking for every open can fail where the
     * walk that lit the toggle succeeded moments earlier — the player then
     * has no video at all and skips the song. Dropped when googlevideo
     * refuses one (see [onPlaybackRefused]).
     */
    private val videoUrls = ConcurrentHashMap<String, String>()

    /** The bitrate of each held video URL, so [resolveVideo] can tell a held picture is too heavy for the connection now asking and resolve it again under that connection's ceiling. */
    private val videoKbps = ConcurrentHashMap<String, Int>()

    /** Per-song picture ceilings set by a stall step-down (see [stepDownVideo]): a song that kept stopping keeps its lighter picture for the session, whatever the connection's own ceiling says. */
    private val videoStepCaps = ConcurrentHashMap<String, Int>()

    /** The size each held video URL was resolved for ([VideoQuality.AUTO] when absent), so a newly chosen size resolves again. */
    private val videoCaps = ConcurrentHashMap<String, Int>()

    /** The video-only formats each song's picture is offered in, for the quality list. */
    private val videoOffers = ConcurrentHashMap<String, List<VideoOffer>>()

    /**
     * Playback refusals seen for each video and picture size since it was last
     * cleared. The first refusal allows one fresh resolve with the refused
     * client stood down; the second makes the player's own retries fail fast.
     */
    private val videoRefusals = ConcurrentHashMap<String, ConcurrentHashMap<Int, Int>>()

    /** Refusals at the same size before a video waits for an explicit fresh try. */
    private const val VIDEO_REFUSALS_BEFORE_FAIL_FAST = 2

    private fun markVideoRefused(videoId: String, cap: Int) {
        videoRefusals.computeIfAbsent(videoId) { ConcurrentHashMap() }
            .merge(cap, 1) { old, _ -> old + 1 }
    }

    /** The picture heights asked of InnerTubeX in turn when its best is over the connection's ceiling. */
    private val VIDEO_HEIGHTS = listOf(1080, 720, 480)


    /** The lightest picture rung worth showing, in kbps: at or under it a stall step-down has nowhere left to go. */
    private const val VIDEO_STEP_FLOOR_KBPS = 450

    /**
     * Whether [videoId] has a music video worth switching to — meaning a
     * probed URL for it is held, not merely a format offered by some parsed
     * response. When none is held, [checkVideo] resolves one (the PoToken
     * engine first, then the walk). The answer is kept either way, so a
     * song is only ever asked about once.
     */
    suspend fun videoAvailable(videoId: String): Boolean {
        if (videoId in noVideo) return false
        // Settled once, settled for good: the kept answer needs no network.
        VideoAvailability.known(videoId)?.let { return it }
        if (VideoAvailability.knownNoLink(videoId)) return false
        if (!com.opentune.data.isYouTubeId(videoId)) return false
        // An art track's picture is a still of the cover: switching to it showed the
        // cover again, as if the video never loaded. Unasked (offline), nothing is settled.
        when (isArtTrack(videoId)) {
            // Its music video, where one is found, plays over it instead.
            true -> when (linkVideo(videoId)) {
                true -> return true
                false -> {
                    noVideo += videoId
                    VideoAvailability.rememberNoLink(videoId)
                    return false
                }
                null -> return false
            }
            null -> return false
            false -> Unit
        }
        if (videoUrls.containsKey(videoId)) {
            VideoAvailability.remember(videoId, true)
            return true
        }
        // The walk is network work; a caller on the main thread (the player
        // connection is one) would have its probes killed by the platform's
        // main-thread network ban and conclude every video is unusable.
        val found = withContext(Dispatchers.IO) { checkVideo(videoId) }
        // Only a settled answer is kept: a walk that never answered (asked
        // too early, say) leaves nothing behind, here or on disk.
        if (found || videoId in noVideo) VideoAvailability.remember(videoId, found)
        return found
    }

    private suspend fun checkVideo(videoId: String): Boolean {
        // Resolve at the light start size the Video tap asks for, so the held
        // URL is reused by that tap instead of resolving a second time.
        return resolveVideo(videoId, cap = VideoQuality.START) != null
    }

    /** The best video format seen for [videoId], or null when its response offered none. */
    internal fun videoFor(videoId: String): Video? = videos[videoId]

    private fun rememberVideo(response: JsonObject) {
        val id = response["videoDetails"]?.jsonObject?.str("videoId") ?: return
        val pictures = videoFormatList(response).filter { !it.muxed }
        if (pictures.isNotEmpty()) videoOffers[id] = pictures.map { VideoOffer(it.mimeType, it.width, it.height, it.kbps) }
        val best = rankVideoFormats(response).firstOrNull { !it.muxed } ?: return
        videos[id] = best
    }

    /**
     * The sizes an InnerTubeX extraction says [videoId] is offered at, kept
     * for the quality list when no client response has listed its formats.
     * Only heights come back, so each is taken to share the served picture's
     * codec and shape.
     */
    private fun rememberOffers(videoId: String, found: InnerTubeXResolver.Extracted) {
        if (videoOffers[videoId].orEmpty().isNotEmpty()) return
        val heights = (found.availableHeights + found.height).filter { it > 0 }.distinct()
        if (heights.isEmpty()) return
        videoOffers[videoId] = heights.map { h ->
            VideoOffer(found.mimeType, if (found.height > 0) found.width * h / found.height else 0, h)
        }
    }

    private fun rememberLoudness(response: JsonObject) {
        val id = response["videoDetails"]?.jsonObject?.str("videoId") ?: return
        // Some clients leave playerConfig out; the audio formats carry the
        // same figure, which is where InnerTubeX looks next too.
        val db = response["playerConfig"]?.jsonObject?.get("audioConfig")?.jsonObject
            ?.get("loudnessDb")?.jsonPrimitive?.doubleOrNull
            ?: response["streamingData"]?.jsonObject?.get("adaptiveFormats")?.jsonArray
                ?.map { it.jsonObject }
                ?.firstOrNull { it.str("mimeType")?.startsWith("audio/") == true && it["loudnessDb"] != null }
                ?.get("loudnessDb")?.jsonPrimitive?.doubleOrNull
            ?: return
        keepLoudness(id, db)
    }

    private fun audioFormatList(response: JsonObject): List<Audio> =
        response["streamingData"]?.jsonObject
            ?.get("adaptiveFormats")?.jsonArray
            ?.map { it.jsonObject }
            ?.filter { it.str("mimeType")?.startsWith("audio/") == true }
            ?.map {
                Audio(
                    url = it.str("url"),
                    signatureCipher = it.str("signatureCipher") ?: it.str("cipher"),
                    kbps = ((it.str("bitrate")?.toLongOrNull() ?: 0L) / 1000).toInt(),
                    mimeType = it.str("mimeType").orEmpty(),
                )
            }
            ?.filter { it.url != null || it.signatureCipher != null }
            .orEmpty()

    /**
     * Every video entry of [response]: the progressive (muxed) formats from
     * `formats` and the video-only ones from `adaptiveFormats`, in one list.
     * Entries with neither a URL nor a cipher are useless and dropped, the
     * same rule [audioFormatList] applies to audio.
     */
    internal fun videoFormatList(response: JsonObject): List<Video> {
        val data = response["streamingData"]?.jsonObject ?: return emptyList()
        fun entry(it: JsonObject, muxed: Boolean) = Video(
            url = it.str("url"),
            signatureCipher = it.str("signatureCipher") ?: it.str("cipher"),
            kbps = ((it.str("bitrate")?.toLongOrNull() ?: 0L) / 1000).toInt(),
            mimeType = it.str("mimeType").orEmpty(),
            width = it.str("width")?.toIntOrNull() ?: 0,
            height = it.str("height")?.toIntOrNull() ?: 0,
            muxed = muxed,
        )
        val muxed = data["formats"]?.jsonArray?.map { it.jsonObject }
            ?.filter { it.str("mimeType")?.startsWith("video/") == true }
            ?.map { entry(it, muxed = true) }
            .orEmpty()
        val adaptive = data["adaptiveFormats"]?.jsonArray?.map { it.jsonObject }
            ?.filter { it.str("mimeType")?.startsWith("video/") == true }
            ?.map { entry(it, muxed = false) }
            .orEmpty()
        return (muxed + adaptive).filter { it.url != null || it.signatureCipher != null }
    }

    /**
     * [response]'s video formats in the order they are worth attempting:
     * muxed first (they play through the existing single-stream pipeline),
     * tallest first within each kind, unciphered ahead of ciphered on a tie —
     * the same preference [rankByQuality] gives audio.
     */
    internal fun rankVideoFormats(response: JsonObject): List<Video> =
        videoFormatList(response).sortedWith(
            compareByDescending<Video> { it.muxed }
                .thenByDescending { it.height }
                .thenByDescending { it.url != null },
        )

    /**
     * [response]'s video-only formats in the order they are worth attempting
     * on a connection that sustains at most [maxKbps]: the heaviest it allows
     * first, the rest under it descending, then anything over it cheapest
     * first — a rung over budget still beats no picture, and the cheapest
     * such rung is the least wrong. [rankByQuality]'s ladder, for pictures.
     */
    private fun rankVideoForPlayback(response: JsonObject, maxKbps: Int, cap: Int = VideoQuality.AUTO): List<Video> {
        val pictures = videoFormatList(response).filter { !it.muxed }
        // Only formats this phone can decode at their size; all of them if it seems to decode none,
        // since then the codec list is what's wrong.
        val playable = pictures.filter { VideoDecoders.canPlay(it.mimeType, it.width, it.height) }.ifEmpty { pictures }
        val order = compareByDescending<Video> { it.url != null }
        // A size the listener chose: by size, not bitrate. Sorted unciphered-first beforehand,
        // so a tie keeps that order.
        if (cap > VideoQuality.AUTO) {
            return VideoQuality.rankForCap(playable.sortedWith(order), cap, { VideoQuality.rungOf(it.width, it.height) }, { it.kbps })
        }
        // Auto: no taller than 1080p, as InnerTubeX is asked.
        val auto = playable.filter { VideoQuality.rungOf(it.width, it.height) <= VIDEO_HEIGHTS.first() }.ifEmpty { playable }
        val (within, over) = auto.partition { it.kbps <= maxKbps }
        return within.sortedWith(compareByDescending<Video> { it.kbps }.then(order)) +
                over.sortedWith(compareBy<Video> { it.kbps }.then(order))
    }

    /**
     * What playback wants, best first: the formats the connection's ceiling
     * allows, in the order they are worth trying.
     *
     * A list rather than a single pick because unlocking can fail per format —
     * see [playerStream] and [streamUrl].
     */
    private fun rankForPlayback(response: JsonObject): List<Audio> =
        rankByQuality(audioFormats(response), AppSettings.effectiveAudioQuality.maxKbps)

    /**
     * [candidates] in the order they are worth attempting: the highest at or
     * under [maxKbps] first and the rest of the ladder descending from it, then
     * anything above the ceiling ascending — because a rung over budget still
     * beats no audio at all, and the cheapest such rung is the least wrong.
     *
     * Unciphered formats are preferred within a bitrate tie, and moved ahead of
     * ciphered ones outright once the signature solver has been found broken:
     * a ciphered format is then not merely more expensive, it is unplayable, and
     * ordering it first would spend the client's turn on a certainty. See
     * [onSignatureSolverBroken].
     */
    private fun rankByQuality(candidates: List<Audio>, maxKbps: Int): List<Audio> {
        val order = compareByDescending<Audio> { it.url != null }
        val (withinBudget, overBudget) = candidates.partition { it.kbps <= maxKbps }
        // Ranked by how good it sounds, not by the raw bitrate: Opus is the
        // better codec, and YouTube's Opus is variable-rate, so its figure
        // often reads a little under AAC 140's while sounding clearly better.
        // AAC 256 (Premium's 141) still outranks Opus 160.
        val ranked = withinBudget.sortedWith(compareByDescending<Audio> { it.qualityScore }.then(order)) +
                overBudget.sortedWith(compareBy<Audio> { it.kbps }.then(order))
        return if (signatureSolverBroken) ranked.sortedWith(order) else ranked
    }

    /**
     * What an app-private download wants: Opus at the download setting's own
     * ceiling. Exported downloads use [pickAac] instead.
     *
     * The ceiling comes in as an argument rather than being read here, and it is
     * a different setting from the one [rankForPlayback] reads. The quality
     * ceilings budget a *stream* — bytes spent again on every replay of a track
     * being listened to — and a file saved to the device is the opposite case:
     * paid for once, kept, played from disk forever after. Capping a permanent
     * artefact at whichever network happened to be in hand would bake a
     * temporary decision into it, so a download is capped by a decision made
     * about downloads, or not at all.
     */
    private fun pickOpus(response: JsonObject, maxKbps: Int): List<Audio> =
        rankByQuality(audioFormats(response).filter { it.isOpus }, maxKbps)

    /** AAC-in-MP4 is required when a download is exported through MediaStore.Audio. */
    private fun pickAac(response: JsonObject, maxKbps: Int): List<Audio> =
        rankByQuality(audioFormats(response).filter { it.isAac }, maxKbps)

    private fun JsonObject.str(key: String): String? = this[key]?.jsonPrimitive?.content

    /**
     * Highest stream at or under the ceiling set for the connection in use; if
     * everything is above it (e.g. Low on a track that only has 130kbps+), take
     * the cheapest available rather than failing.
     */
    private fun <T> pickForQuality(candidates: List<Pair<Int, T>>): T? =
        underCeiling(candidates, AppSettings.effectiveAudioQuality.maxKbps)

    /**
     * Highest of [candidates] at or under [maxKbps]; if everything is above it
     * — Standard on a track whose AAC ladder starts at 256, say — the cheapest
     * available, because a rung over budget still beats no audio at all.
     */
    private fun <T> underCeiling(candidates: List<Pair<Int, T>>, maxKbps: Int): T? {
        if (candidates.isEmpty()) return null
        val withinBudget = candidates.filter { it.first <= maxKbps }
        return (withinBudget.maxByOrNull { it.first } ?: candidates.minByOrNull { it.first })
            ?.second
    }

    // ---- Unlocking ----------------------------------------------------------

    /** The playable URL behind a format, or null if it can't be unlocked. */
    private suspend fun streamUrl(videoId: String, format: Format): String? {
        val direct = format.url
        if (direct != null) return deobfuscate(videoId, direct)

        val cipher = format.signatureCipher ?: return null
        // Asked before the library is, because the library's answer is a cached
        // exception and its cost is a log line per format per walk rather than
        // any real work. See [signatureSolverBroken].
        if (signatureSolverBroken) return null
        val params = cipher.split("&")
            .mapNotNull { part ->
                val i = part.indexOf('=').takeIf { it > 0 } ?: return@mapNotNull null
                URLDecoder.decode(part.substring(0, i), "UTF-8") to
                        URLDecoder.decode(part.substring(i + 1), "UTF-8")
            }
            .toMap()

        val base = params["url"] ?: return null
        val signature = params["s"] ?: return null
        // Which query parameter the solved signature belongs in; YouTube has
        // changed the name before, so it travels alongside rather than assumed.
        val into = params["sp"] ?: "signature"
        val solved = runCatching {
            jsPlayerManager { YoutubeJavaScriptPlayerManager.deobfuscateSignature(videoId, signature) }
        }.getOrElse {
            TrackLog.w(TAG, "signature cipher failed: ${it.message}")
            if (it.isUnparseablePlayer()) onSignatureSolverBroken(it)
            return null
        }
        val separator = if ("?" in base) "&" else "?"
        return deobfuscate(videoId, "$base$separator$into=$solved")
    }

    /**
     * Whether NewPipe cannot read the current `base.js` at all, as opposed to
     * having failed to solve one particular signature.
     *
     * The wording is the only thing that distinguishes them, which is
     * unsatisfying and still worth acting on: "Could not parse deobfuscation
     * function" is thrown before this app's input is looked at, so it says
     * nothing about the track and everything about the pair of (this extractor
     * release, whatever player YouTube is currently serving).
     *
     * Matched narrowly on purpose. A false positive here costs every ciphered
     * format for the rest of the process — the ANDROID client and WEB_REMIX
     * both — so a broad "could not parse" would trade one track's failure for a
     * session's, which is the wrong way round. Every player-JS parse failure
     * NewPipe raises names the function or the script it could not read.
     */
    private fun Throwable.isUnparseablePlayer(): Boolean {
        val text = generateSequence(this) { it.cause?.takeIf { c -> c !== it } }
            .mapNotNull { it.message }
            .joinToString(" ")
            .lowercase(Locale.ROOT)
        return "deobfuscation function" in text ||
                "player js" in text ||
                "player javascript" in text ||
                "javascript base url" in text
    }

    /**
     * NewPipe cannot solve signatures against the player YouTube is currently
     * serving, so nothing that depends on solving one is worth attempting again
     * this process.
     *
     * This is the actual root cause of the report, and the reason it looks like
     * an age-restriction bug when it isn't. Ordinary tracks never reach a
     * signature at all: the device clients at the top of [CLIENTS] hand back
     * plain `url` fields, so a broken solver is invisible on everything that
     * plays. An age-restricted track is the one case where every unciphered
     * client is refused and the *only* remaining route —
     * [authenticatedWebRemixStream] — is ciphered without exception, so the
     * broken solver is fatal exactly there and nowhere else. Hence "other songs
     * played fine", and hence clearing caches and restarting not helping: the
     * parse failure is deterministic, and NewPipe caches even the failed parse's
     * exception (see [jsPlayerMutex]).
     *
     * Recorded as a flag rather than acted on, because there is nothing to do
     * about it in this file beyond not paying for it repeatedly. What makes the
     * track play regardless is [playerStream]'s authenticated retry, which gets
     * an *unciphered* URL out of a device client and never touches this path.
     * Bumping NewPipeExtractor is not the fix: no release through v0.26.5
     * addresses this parse failure, and the last upstream fix in this area
     * shipped in 2025.
     */
    private fun onSignatureSolverBroken(cause: Throwable) {
        if (signatureSolverBroken) return
        signatureSolverBroken = true
        TrackLog.w(
            TAG,
            "this NewPipe release cannot read YouTube's current player JavaScript " +
                    "(${cause.message}); ciphered formats are unavailable for the rest of this session — " +
                    "signed-in device clients are the only route to an age-restricted track",
        )
    }

    @Volatile
    private var signatureSolverBroken = false

    /**
     * Transform the `n` parameter when present. If deobfuscation itself fails
     * we still return the original URL — a throttled stream beats no stream,
     * and [probe] gets the final say on whether it plays at all.
     */
    private suspend fun deobfuscate(videoId: String, url: String): String {
        val needsWork = url.toHttpUrlOrNull()?.queryParameter("n")?.isNotBlank() == true
        if (!needsWork) return url
        return runCatching {
            jsPlayerManager { YoutubeJavaScriptPlayerManager.getUrlWithThrottlingParameterDeobfuscated(videoId, url) }
        }.getOrElse {
            TrackLog.w(TAG, "n-param deobfuscation failed: ${it.message}")
            url
        }
    }

    /**
     * Guards every call into [YoutubeJavaScriptPlayerManager].
     *
     * Its player-JS cache — the parsed code, the deobfuscation function, and
     * even a *failed* parse's exception — lives in static fields with no
     * synchronization, shared by the whole process. This app resolves more
     * than one track at once by design (a track playing while its successor
     * pre-caches — see [AudioCache][com.opentune.playback.AudioCache]),
     * so two resolves can enter these calls together; the library was never
     * written for that, and serializing access is what keeps concurrent
     * resolves from corrupting that shared state.
     *
     * A failure here is passed straight out, and deliberately so. An earlier
     * version answered one by calling [clearAllCaches] and running the block
     * again, on the reasoning that the library caches a *failed* parse's
     * exception and replays it forever, so one bad parse would otherwise be
     * permanent for the process. Measured, that cure was far worse than the
     * disease, for two reasons that only show up on a device:
     *
     *  - The failure this app actually sees — "Could not parse deobfuscation
     *    function" against a `base.js` this NewPipe release doesn't understand
     *    — is deterministic. Re-fetching the script and parsing it again cannot
     *    end differently, so the retry only ever bought a second failure, at
     *    5s to 55s a time, holding this mutex while every concurrent resolve
     *    queued behind it.
     *  - [clearAllCaches] is all-or-nothing. It throws away the parsed player
     *    JS that the *working* paths depend on — the `n` parameter transform
     *    that [newPipeStream] runs for every format it extracts — along with
     *    the one broken function. So the price of the retry was charged twice:
     *    once here, and again on the fallback that was about to succeed, which
     *    went from 2.7s warm to 49.8s against the cache this had just emptied.
     *
     * Left alone, the cached exception makes the failure free — it is what
     * turns a broken signature solve into the ~0ms no it should always have
     * been, and what lets the walk move on to something that works. The cost
     * of not clearing is that a parse which failed for a reason that has since
     * passed stays failed until the process restarts; that is a real loss, and
     * a much smaller one than a fifty-second track.
     */
    private val jsPlayerMutex = Mutex()

    private suspend fun <T> jsPlayerManager(block: () -> T): T = jsPlayerMutex.withLock { block() }

    /**
     * YouTube's current player revision, as the number a client quotes to prove
     * it is running that player.
     *
     * Named and shared rather than fetched at each of the three call sites,
     * because there is now a fourth kind of caller that is nothing to do with
     * streaming: [PlaybackTracker] needs one to be issued a tracking block at
     * all, and it has no business knowing that the value comes from parsing
     * YouTube's player JavaScript.
     *
     * Memoised for the process. It is a property of YouTube's deployment, not of
     * a track — the videoId is passed only because NewPipe's API takes one, to
     * decide which player script to fetch — and it changes on the order of days,
     * against a first parse that costs seconds.
     */
    suspend fun signatureTimestamp(videoId: String): Int? {
        cachedSignatureTimestamp?.let { return it }
        return runCatching {
            jsPlayerManager { YoutubeJavaScriptPlayerManager.getSignatureTimestamp(videoId) }
        }
            .onFailure { TrackLog.w(TAG, "no signature timestamp: ${it.message}") }
            .getOrNull()
            ?.also { cachedSignatureTimestamp = it }
    }

    @Volatile
    private var cachedSignatureTimestamp: Int? = null

    /**
     * Align the URL's `cver` with the client that actually asked.
     *
     * The player response fills it in from the request, but a signature or `n`
     * transform can be solved against player JavaScript of a different vintage,
     * and googlevideo answers a version it doesn't expect with a 403.
     */
    private fun patchClientVersion(url: String, clientVersion: String): String =
        if ("cver=" in url) url.replace(Regex("cver=[^&]+"), "cver=$clientVersion") else url

    // ---- Validation ---------------------------------------------------------

    private enum class Probe {
        /** Served media bytes; safe to play and to cache. */
        OK,

        /** Answered, but refused this request — the client is the problem. */
        REFUSED,

        /** Never got an answer worth interpreting; blame nothing in particular. */
        UNREACHABLE,
    }

    /**
     * Read the end of a URL before trusting it.
     *
     * This is the whole difference between a track that fails and a track that
     * fails *visibly and instantly*. A URL that 403s is indistinguishable from
     * a good one until something reads from it; hand it to ExoPlayer and the
     * failure surfaces as a track that spins and never starts.
     *
     * The range has to be as large as the real fetch will ask for, not a token
     * one. A URL minted for a session Google has reservations about serves
     * small ranges to anybody — enough to pass a small probe — and then refuses
     * the multi-megabyte ranges actual listening is made of with a 403.
     * [PROBE_RANGE_BYTES] matches the chunk size the player and read-ahead
     * fetch with, so a grudging URL fails here instead of on the playback path.
     * Sixteen kilobytes of the answer still have to actually arrive, so a
     * response that stalls after its headers is a failure too.
     *
     * The headers are the ones the media fetch will really use — see
     * [PlayerClient.forStreamUrl] — so this tests the request that matters
     * rather than a more favourable version of it.
     */
    private fun probe(url: String, expectVideo: Boolean = false): Probe {
        val builder = okhttp3.Request.Builder().url(url)
            .header("Range", "bytes=0-${PROBE_RANGE_BYTES - 1}")
        mediaHeadersFor(url).forEach { (name, value) ->
            builder.header(name, value)
        }
        return try {
            prober.newCall(builder.build()).execute().use { response ->
                when {
                    response.code in REFUSAL_CODES -> Probe.REFUSED
                    response.code !in 200..299 && response.code != 416 -> Probe.UNREACHABLE
                    // A refusal dressed as a success: an error page, or the
                    // consent/captcha interstitial, rather than audio.
                    response.header("Content-Type")?.let { it.startsWith("audio/") || (expectVideo && it.startsWith("video/")) } != true -> Probe.REFUSED
                    // Headers can arrive long before a body that never does —
                    // exactly the shaping this whole path exists to sidestep.
                    // Insisting on the bytes is the point: a trickle that
                    // yields its first byte and stalls is a failure too.
                    response.body?.source()?.request(PROBE_READ_BYTES) != true -> Probe.UNREACHABLE
                    else -> Probe.OK
                }
            }
        } catch (e: Exception) {
            TrackLog.w(TAG, "probe failed: ${e.message}")
            Probe.UNREACHABLE
        }
    }

    private val REFUSAL_CODES = setOf(403, 404, 410)

    /**
     * The probe's own client: the app's, but on a short leash.
     *
     * [Http.client]'s 30-second read timeout is right for a stream being
     * consumed as it arrives and far too patient for a yes/no question —
     * waiting it out is indistinguishable from the stall being tested for.
     * Built from the shared client, so the connection pool and DNS are the
     * same ones the real fetch will use.
     */
    private val prober by lazy {
        Http.client.newBuilder()
            .callTimeout(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
    }

    private const val PROBE_TIMEOUT_SECONDS = 6L

    /**
     * How much the probe asks for, in one range.
     *
     * Has to match what the real fetch asks for ([ChunkedDataSource] and
     * [AudioCache] both fetch two-megabyte ranges), or a URL that grudges real
     * listening-sized requests — while still serving token ones — sails through
     * the probe and dies on the playback path instead.
     */
    private const val PROBE_RANGE_BYTES = 2L * 1024 * 1024

    /** How much of the answer must actually arrive, to catch a stalled body. */
    private const val PROBE_READ_BYTES = 16L * 1024

    // ---- Clients stood down -------------------------------------------------

    /**
     * Clients refused a given track, and until when.
     *
     * A refusal is rarely about the track alone — it usually means Google has
     * stopped answering that identity — but it is recorded per track because
     * that is the granularity it can be observed at. Keyed the same way it is
     * looked up, so a stale entry costs one retry rather than a lasting hole.
     */
    private val standDownUntil = ConcurrentHashMap<String, Long>()

    private const val STAND_DOWN_MS = 10 * 60 * 1000L

    private fun key(videoId: String, client: PlayerClient) =
        "$videoId|${client.clientName}@${client.clientVersion}"

    private fun standDown(videoId: String, client: PlayerClient) {
        standDownUntil[key(videoId, client)] = SystemClock.elapsedRealtime() + STAND_DOWN_MS
    }

    private fun isStoodDown(videoId: String, client: PlayerClient): Boolean =
        isStoodDown(key(videoId, client)) || isStoodDown(key(client))

    private fun isStoodDown(k: String): Boolean {
        val until = standDownUntil[k] ?: return false
        if (until > SystemClock.elapsedRealtime()) return true
        standDownUntil.remove(k)
        return false
    }

    /**
     * Which tracks each client has been refused since it last served one.
     *
     * [standDownEverywhere] is the right answer for a client that has stopped
     * being served, and reading the refusal is the hard part: Google says no in
     * whatever words it likes, and only some of them are recognisable. So this
     * does not try to read it. A client asked for one track and refused has
     * told us about that track; a client asked for three different tracks and
     * refused all three, without serving anything in between, has told us about
     * itself — whatever the wording. Videos rather than a count because one
     * track can put the same client through this twice (see [resolveForDownload],
     * which walks for AAC and then for anything), and two refusals of the same
     * track are one piece of evidence.
     */
    private val refusalsByClient = ConcurrentHashMap<String, MutableSet<String>>()

    /**
     * How much evidence is enough. Low, because the cost of being wrong is
     * bounded by [STAND_DOWN_MS] and the cost of being slow is paid on every
     * track: three tracks of the walk, then the rest of the ten minutes going
     * straight to what works.
     */
    private const val REFUSALS_BEFORE_STANDING_DOWN = 3

    /** A client answered about [videoId], and the answer was no use. */
    private fun refused(videoId: String, client: PlayerClient) {
        val refusedTracks = refusalsByClient.computeIfAbsent(key(client)) {
            ConcurrentHashMap.newKeySet<String>()
        }
        refusedTracks.add(videoId)
        if (refusedTracks.size >= REFUSALS_BEFORE_STANDING_DOWN) {
            // Cleared as it escalates, so that when the stand-down expires the
            // client is owed a fresh [REFUSALS_BEFORE_STANDING_DOWN] tracks
            // rather than being stood down again by the first one.
            refusalsByClient.remove(key(client))
            standDownEverywhere(client)
        }
    }

    /**
     * A client served a track, so what came before it was about those tracks
     * rather than about the client.
     */
    private fun served(client: PlayerClient) {
        refusalsByClient.remove(key(client))
    }

    /**
     * A client refused the session rather than the track — see [playerStream].
     *
     * Shares [standDownUntil] and its expiry with the per-track case, under a
     * key naming no video. The expiry is the whole reason this is safe to do
     * app-wide: Google's decisions here last hours but not forever, so one
     * track every [STAND_DOWN_MS] pays for a full walk and finds out whether
     * the client is being served again, while the rest go straight to what
     * works.
     */
    private fun standDownEverywhere(client: PlayerClient) {
        val k = key(client)
        if (!isStoodDown(k)) {
            TrackLog.d(TAG, "${client.clientName} is refusing this session; standing it down app-wide")
        }
        standDownUntil[k] = SystemClock.elapsedRealtime() + STAND_DOWN_MS
        // The walk starts from whichever client last worked; a client that is
        // now being skipped everywhere must not be that one.
        if (preferred == client) preferred = null
    }

    private fun key(client: PlayerClient) = "*|${client.clientName}@${client.clientVersion}"

    /**
     * A URL that [probe] cleared has been refused while actually playing.
     *
     * Everything above assumes a URL that served bytes once will keep serving
     * them, and mostly that holds. When it doesn't, nothing here would ever
     * find out: [probe] runs before playback and not again, so a client that
     * goes bad mid-session stays [preferred], and [recent] keeps handing back
     * the same dead URL for the rest of its TTL. Every following track then
     * fails the same way, and the app can only be talked out of it by being
     * restarted — which is the one symptom users actually report.
     *
     * So the refusal is fed back: forget the URL, stand the client down for
     * that track, and give up the preference so the next resolve starts from
     * the top of [CLIENTS] rather than from the client that just failed.
     *
     * Called from the playback path — see
     * [ChunkedDataSource][com.opentune.playback.ChunkedDataSource].
     */
    fun onPlaybackRefused(url: String, responseCode: Int) {
        if (responseCode !in REFUSAL_CODES) return
        // Only googlevideo's URLs say anything about a [PlayerClient]. Anything
        // else — a module's stream URL, a downloaded file — carries no `c`
        // parameter, and [PlayerClient.forStreamUrl] answers IOS for a URL it
        // can't read rather than nothing. So without this, a Tidal URL
        // answering 404 stands down the client that mints most of YouTube's,
        // and the next YouTube track pays for a failure on a different server.
        if (url.toHttpUrlOrNull()?.host?.endsWith("googlevideo.com") != true) return
        // A refused video URL is dropped too, so the next play re-resolves it
        // instead of failing on the same dead address.
        val refusedVideos = videoUrls.filterValues { it == url }.keys.map { videoId ->
            videoId to (videoCaps[videoId] ?: VideoQuality.AUTO)
        }
        refusedVideos.forEach { (videoId, _) -> forgetVideo(videoId) }
        // A URL InnerTubeX minted is its refusal, not one of [CLIENTS]': it
        // excludes that client variant, and the next track starts on our walk.
        InnerTubeXResolver.onRefused(url)?.let { videoId ->
            recent.remove(videoId)
            if (engine == Engine.INNERTUBEX) {
                engine = Engine.OWN
                switchedAt = SystemClock.elapsedRealtime()
            }
            if (refusedVideos.isNotEmpty()) {
                refusedVideos.forEach { (id, cap) -> markVideoRefused(id, cap) }
                TrackLog.w(TAG, "Video $videoId refused in playback; will retry once without the refused client")
            }
            return
        }
        val client = PlayerClient.forStreamUrl(url)
        // Keyed by videoId, and the fetch only knows the googlevideo URL it was
        // handed; the map is a latency cache of a few dozen entries, so finding
        // the way back costs nothing worth measuring.
        recent.entries.firstOrNull { it.value.url == url }?.key?.let { videoId ->
            recent.remove(videoId)
            standDown(videoId, client)
        }
        if (refusedVideos.isNotEmpty()) {
            // A walk-minted video URL can pass its probe and still be refused when
            // the player opens it. Stand that client down for this video and allow
            // one fresh resolve before the player's retries fail fast.
            refusedVideos.forEach { (videoId, cap) ->
                standDown(videoId, client)
                markVideoRefused(videoId, cap)
            }
            TrackLog.w(TAG, "${client.clientName} video URL refused in playback; standing it down for ${refusedVideos.joinToString { it.first }}")
        }
        // Independent of that lookup on purpose: standing down the preference
        // is what breaks the loop, and it must still happen if the URL has
        // already aged out of the cache.
        if (preferred == client) {
            TrackLog.w(TAG, "${client.clientName} refused a URL it had already served; standing it down")
            preferred = null
        }
    }

    // ---- Failsafe -----------------------------------------------------------

    /**
     * NewPipe's full extractor, kept for the case where every player client has
     * been turned away — it re-derives everything itself and is updated
     * upstream when YouTube changes, so it works when nothing else does.
     *
     * Last rather than first because of what it costs: it scrapes the watch
     * page, which is the request Google shapes hardest, and a shaped response
     * can hold this call open for the better part of a minute. Worth waiting
     * out when the alternative is silence; not worth paying for every track.
     *
     * Driven through [StreamExtractor][org.schabi.newpipe.extractor.stream.StreamExtractor]
     * directly rather than through `StreamInfo.getInfo`, which is the obvious
     * call and the expensive one. `getInfo` assembles everything a video page
     * has — it drives forty-odd extractor methods, among them `getVideoStreams`
     * and `getVideoOnlyStreams`, and YouTube answers those with twenty to
     * thirty formats whose `n` parameter each has to be transformed by running
     * YouTube's player JavaScript. This app then discards every one of them and
     * keeps the audio. Fetching the page and asking only for [audioStreams]
     * pays that transform four or five times instead: measured on-device at
     * 49.8s against 2.3s for the same track over the same connection.
     */
    private suspend fun newPipeStream(
        videoId: String,
        select: (List<Pair<Int, AudioStream>>) -> AudioStream?,
    ): Stream {
        var failure: Exception? = null
        repeat(EXTRACTION_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(EXTRACTION_RETRY_MS * attempt)
            try {
                return extractStream(videoId, select)
            } catch (e: CancellationException) {
                throw e
            } catch (e: LinkageError) {
                // Not a failed extraction — a method or class the extractor was
                // compiled against that this OS version does not have, which is
                // the same answer every time and so is not worth the remaining
                // attempts. It reaches here as an Error rather than an Exception,
                // and an Error let past this point does not fail the track: it
                // unwinds through ExoPlayer's loader thread, where nothing is
                // catching it, and takes the process with it. That is what a
                // NoSuchMethodError out of NewPipe's URL codec did on every
                // Android below 13 — see the note in the vendored
                // `org.schabi.newpipe.extractor.utils.Utils`. Reported as an
                // Exception so the layers above treat it as the load failure it
                // is, with the type name kept because the message alone ("No
                // static method ...") reads like nothing.
                throw IOException("Extractor cannot run on this device: $e", e)
            } catch (e: Exception) {
                // A verdict about the content, not about this minute. There was
                // no classification here at all, so the most expensive retry in
                // the app was spent on the one class of failure that cannot
                // benefit from it: an age-restricted track threw
                // AgeRestrictedContentException, which extends
                // ContentNotAvailableException extends ParsingException extends
                // Exception, landed in this clause, and was granted all three
                // attempts with 1s and 2s backoffs — each one re-fetching the
                // watch page and holding [extractionGate] against every other
                // resolve in the process while it did. Three identical refusals
                // per walk, and the walk itself repeated. Named and rethrown on
                // the first one instead.
                permanentReason(e)?.let { reason ->
                    TrackLog.w(TAG, "extraction will not succeed for $videoId: $reason")
                    throw e
                }
                // Worth another go rather than worth giving up on: the common
                // failure here is a shaped or cut-off watch page, which is a
                // fact about this minute rather than about the track, and this
                // is the last thing standing between the listener and silence.
                TrackLog.w(
                    TAG,
                    "extraction attempt ${attempt + 1} of $EXTRACTION_ATTEMPTS failed for $videoId: ${e.message}",
                )
                failure = e
            }
        }
        throw failure ?: IllegalStateException("Track unavailable: no audio streams")
    }

    /**
     * Why [e] means "never", or null if it only means "not just now".
     *
     * The distinction is the difference between one failed track and a request
     * storm, and it is not available from the exception hierarchy: NewPipe files
     * a takedown, a region block and a truncated watch page under the same
     * [ParsingException] ancestry, so a `catch (e: Exception)` treats "this
     * video does not exist" exactly like "the page arrived cut in half". Every
     * retry in this app sat downstream of that conflation.
     *
     * Kept as a message rather than a boolean because the message is what the
     * listener eventually sees, and "This video is age-restricted" is a
     * different thing to be told than `ERROR_CODE_IO_UNSPECIFIED`.
     */
    private fun permanentReason(e: Throwable): String? = when (e) {
        is PermanentlyUnplayableException -> e.message ?: "This track cannot be played"
        // The whole reason this function exists — see [newPipeStream].
        is AgeRestrictedContentException ->
            if (Innertube.cookie == null) {
                "This track is age-restricted. Sign in to YouTube to play it."
            } else {
                "YouTube will not serve this age-restricted track to this app."
            }
        is GeographicRestrictionException -> "This track isn't available in your country"
        is UnsupportedContentInCountryException -> "This track isn't available in your country"
        is PaidContentException -> "This track is paid content"
        is YoutubeMusicPremiumContentException -> "This track needs YouTube Music Premium"
        is PrivateContentException -> "This track is private"
        is AccountTerminatedException -> "The channel behind this track was terminated"
        is SoundCloudGoPlusContentException -> "This track needs SoundCloud Go+"
        is Innertube.UnplayableException ->
            when {
                // An age gate is only permanent once the session that could get
                // past it has been tried and refused. Signed out it is a
                // sentence with an action attached, and [resolve] must not cache
                // it in a way that survives the listener taking that action —
                // hence [onSessionChanged].
                e.isAgeGate ->
                    if (Innertube.cookie == null) {
                        "This track is age-restricted. Sign in to YouTube to play it."
                    } else {
                        null
                    }
                e.isPermanent -> e.message
                else -> null
            }
        // ExoPlayer and the coroutine machinery both wrap freely, and the
        // classification has to survive being wrapped or it never fires: the
        // failure that reaches [resolveUncached] arrives as whatever the last
        // layer chose to throw it as.
        else -> e.cause?.takeIf { it !== e }?.let(::permanentReason)
    }

    /** How many times the watch page is worth asking for before giving up. */
    private const val EXTRACTION_ATTEMPTS = 3

    /** Multiplied by the attempt number, so the wait grows if the first retry doesn't take. */
    private const val EXTRACTION_RETRY_MS = 1000L

    /**
     * One extraction at a time, across the whole app.
     *
     * Extraction is not the network-bound step it looks like. Fetching the
     * watch page is the small part; the expensive part is running YouTube's
     * player JavaScript through Rhino to transform each format's `n`
     * parameter, which is CPU work on a phone against static state NewPipe
     * shares process-wide. Run concurrently it does not share out, it
     * collapses — measured on-device at 1.8s alone, 16.2s with two in flight
     * (both finishing within 35ms of each other, which is the tell), and 30.3s
     * with three. Read-ahead is what puts three or four in flight: the track
     * being waited on plus [AudioCache][com.opentune.playback.AudioCache]'s
     * queue warm-up, every one of them an extraction now that no player client
     * is being served.
     *
     * So they are queued rather than raced. Serialised, three cost about two
     * seconds each in turn instead of thirty seconds each at once, and the one
     * a listener is actually waiting on is behind at most one other — see
     * `QUEUE_LOOKAHEAD`, kept at one for exactly this reason. The bound on how
     * long a single holder can keep the gate is [EXTRACTOR_TIMEOUT_SECONDS].
     */
    private val extractionGate = Mutex()

    private suspend fun extractStream(
        videoId: String,
        select: (List<Pair<Int, AudioStream>>) -> AudioStream?,
    ): Stream = extractionGate.withLock {
        withContext(Dispatchers.IO) {
            val waited = SystemClock.elapsedRealtime()
            val extractor = ServiceList.YouTube.getStreamExtractor(
                "https://www.youtube.com/watch?v=$videoId",
            )
            extractor.fetchPage()
            val candidates = extractor.audioStreams
                // Progressive only — DASH/HLS entries carry a manifest, not a URL.
                .filter {
                    !it.content.isNullOrBlank() &&
                            it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP
                }
            val stream = select(candidates.map { it.averageBitrate to it })
                ?: error("Track unavailable: no audio streams")
            TrackLog.d(
                TAG,
                "NewPipe picked ${stream.format?.name} @ ${stream.averageBitrate}kbps " +
                        "(extraction held the gate ${SystemClock.elapsedRealtime() - waited}ms)",
            )
            // stream.content is already playable, not raw: YoutubeStreamExtractor
            // resolves the signature cipher and the `n` parameter itself while
            // building audioStreams, through the same YoutubeJavaScriptPlayerManager
            // this file also calls directly. Running it through deobfuscate() again
            // was a second, redundant trip through that same machinery on every
            // fallback — real latency (and a second chance to hit whatever's
            // currently failing it) spent solving something already solved.
            Stream(
                url = stream.content,
                kbps = stream.averageBitrate,
                mimeType = stream.mime,
            )
        }
    }

    /**
     * The container, which is all NewPipe's mime type reports.
     *
     * `MediaFormat.WEBMA_OPUS` — what YouTube's Opus arrives as — carries the
     * mime type `audio/webm`, identical to the Vorbis-in-WebM entry beside it.
     * Accurate about the bytes, and useless for telling the codec apart, which
     * is what [isM4a] is asked of the format for instead.
     */
    private val AudioStream.mime: String get() = format?.mimeType.orEmpty()

    /**
     * Whether these bytes are AAC in MP4, asked of the format rather than its
     * name.
     *
     * The name would in fact do here — `MediaFormat.M4A` reports `audio/mp4`,
     * the same thing the player endpoint calls it — but the enum is what
     * actually carries the answer, and the sibling case is a standing warning
     * against reading these mime types as codecs: the format that means Opus
     * says `audio/webm`, so a download demanding Opus by name concluded the
     * track hadn't any and fell through, while playback took the very same
     * stream and played it as Opus.
     */
    private val AudioStream.isM4a: Boolean
        get() = format == MediaFormat.M4A

    private val AudioStream.isWebmOpus: Boolean
        get() = format == MediaFormat.WEBMA_OPUS

    // ---- Cache --------------------------------------------------------------

    /**
     * How many bytes the whole track is, or null if the URL doesn't say.
     *
     * Every progressive googlevideo URL carries the figure as `clen`. It is
     * worth reading from there because the alternative is an HTTP request that
     * reaches the end of the resource: a bounded range never reveals the total,
     * so read-ahead would have no way to know when it was finished. Resolving
     * is memoised, so asking costs nothing beyond the first time.
     */
    suspend fun contentLength(videoId: String): Long? =
        resolve(videoId).toHttpUrlOrNull()?.queryParameter("clen")?.toLongOrNull()

    private class Resolved(val url: String, val at: Long)

    /**
     * Stream URLs already resolved, by videoId — and, since [resolve] only ever
     * stores one that has served bytes, already known good rather than merely
     * recent.
     *
     * Google issues them with several hours of validity, so the ceiling here is
     * chosen for a different reason: a URL is tied to the playback session that
     * minted it, and holding one indefinitely means a stale entry survives long
     * enough to fail a play. Twenty minutes covers a track and the seeking
     * around it while staying well inside the window where the URL is good.
     */
    private val recent = ConcurrentHashMap<String, Resolved>()

    /** Whether [videoId]'s address is at hand, so starting it needn't wait for one. */
    fun isFresh(videoId: String): Boolean =
        recent[videoId]?.let { SystemClock.elapsedRealtime() - it.at < URL_TTL_MS } == true

    private const val URL_TTL_MS = 20 * 60 * 1000L

    /** Enough for the queue in hand; this is a latency cache, not a store. */
    private const val MAX_REMEMBERED = 32

    /** See [resolveForDownload]: one walk to burn a stale visitor id, one to use its replacement. */
    private const val DOWNLOAD_ATTEMPTS = 2

    /** Not a video id: every download, in [walkDownloads]. */
    private const val ANY_DOWNLOAD = "*"

    private const val ENGINE_RETRY_MS = 10 * 60 * 1000L

    /** Client variants InnerTubeX may try per track before the other engine is asked. */
    private const val INNERTUBEX_ATTEMPTS = 3

    /** A cold InnerTubeX start (player solve plus BotGuard) runs to several seconds. */
    private const val INNERTUBEX_TIMEOUT_MS = 15_000L

    /**
     * How long the first engine is asked alone before the other is asked beside it. A warm start
     * answers well within it, so asks one engine; a cold one past it has both asked, and plays
     * whichever answers first. A hung first engine used to be waited out in full (InnerTubeX's
     * [INNERTUBEX_TIMEOUT_MS] for an attempt) before the other was asked at all.
     */
    private const val ENGINE_HEDGE_MS = 6_000L

    /** Long enough for a freshly minted visitor id to be worth anything, short enough not to be felt. */
    private const val DOWNLOAD_RETRY_MS = 500L

    private fun remember(videoId: String, url: String) {
        if (recent.size >= MAX_REMEMBERED) {
            val cutoff = SystemClock.elapsedRealtime() - URL_TTL_MS
            recent.entries.removeAll { it.value.at < cutoff }
            if (recent.size >= MAX_REMEMBERED) recent.clear()
        }
        recent[videoId] = Resolved(url, SystemClock.elapsedRealtime())
    }
}
