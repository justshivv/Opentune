package com.opentune.playback

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.opentune.data.Http
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.lossless.ExternalStreams
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient

/**
 * Where songs are read from: an `opentune://track/<id>` item through the
 * song cache and, on a miss, [resolveTrack]; files, content:// and direct
 * http (a song on your own server) straight from the platform source, and
 * `telegram://` songs through TDLib ([TelegramDataSource]).
 *
 * [PlaybackService]'s player reads through these, and so do short-lived
 * players elsewhere (the music behind Wrapped), so they play songs exactly
 * as the main player does and share its cache.
 */
@OptIn(UnstableApi::class)
class SongSources(context: Context) {
    // The same OkHttp client Innertube and the stream resolver use — a
    // stream URL is bound to the connection context of the request that
    // minted it, so a separate HTTP stack here risks a 403 on playback.
    // No fixed User-Agent: [resolveTrack] sends the minting client's own.
    private val refusing = RefusalReportingDataSource.Factory(OkHttpDataSource.Factory(songClient(Http.client)))
    // An add-on's file that answers HTTP 429 is waited on and asked again, and one that
    // refuses its link gets a new link from the add-on, rather than the song falling back.
    // A request the player has stopped reading is ended, and the rest asked for when it reads
    // on (see HangUpWhenIdle): below the resolver, so it's the same address, the same file.
    private val http = DataSource.Factory {
        HangUpWhenIdle(RenewingDataSource(refusing.createDataSource(), renew = ExternalStreams::refreshLinkFor, patient = ExternalStreams::isAddonLink))
    }
    private val resolving = ResolvingDataSource.Factory(http, ::resolveTrack)
    // A FLAC from an external source is fetched in pieces, each as playback nears it (see
    // ChunkedDataSource); YouTube's own streams are read as before.
    private val pieces = DataSource.Factory {
        ChunkedDataSource(resolving.createDataSource()) { spec -> externalStreamKeyOf(spec.uri) != null }
    }

    val cached: CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(AudioCache.get(context))
        .setUpstreamDataSourceFactory(pieces)
        .setCacheKeyFactory { spec -> cacheKeyOf(spec.uri) ?: spec.key ?: spec.uri.toString() }
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    // Files, content:// and direct http (a song on your own server, a station, an audiobook,
    // a podcast episode from its feed) go straight to the platform source, its http side on the
    // app's one OkHttp client. Named as the app: some podcast hosts (Buzzsprout among them)
    // refuse OkHttp's own "okhttp/…" agent, so their episodes wouldn't play. A request that
    // brings its own User-Agent keeps it.
    // Songs from Telegram stream through TDLib (see TelegramDataSource), in front of the rest.
    val direct: DataSource.Factory = TelegramRoutingDataSource.Factory(
        TelegramDataSource.Factory(),
        DefaultDataSource.Factory(
            context,
            OkHttpDataSource.Factory(Http.client).setDefaultRequestProperties(mapOf("User-Agent" to DIRECT_AGENT)),
        ),
    )

    val routing: DataSource.Factory = SchemeRoutingDataSource.Factory(streams = cached, local = direct)
}

/**
 * [base] with less patience for YouTube's media servers: they answer at once or not at all, and
 * thirty seconds on a connection that went silent is longer than the song has buffered. An
 * add-on's server may need its time, so it keeps [base]'s. Same connections, see [Http].
 */
internal fun songClient(base: OkHttpClient, silenceMs: Int = 8_000): OkHttpClient = base.newBuilder()
    .addInterceptor { chain ->
        val patience = if (chain.request().url.host.endsWith(".googlevideo.com")) chain.withReadTimeout(silenceMs, TimeUnit.MILLISECONDS) else chain
        patience.proceed(chain.request())
    }
    .build()

/** Swaps an `opentune://track/<id>` spec for the stream URL it stands for, with the headers that URL needs. */
@OptIn(UnstableApi::class)
internal fun resolveTrack(dataSpec: DataSpec): DataSpec {
    val videoId = videoIdOf(dataSpec.uri) ?: return dataSpec
    val url = try {
        runBlocking {
            val losslessKey = externalStreamKeyOf(dataSpec.uri)
            when {
                losslessKey != null -> ExternalStreams.resolve(videoId, losslessKey)
                isVideoOnlyUri(dataSpec.uri) -> StreamResolver.resolveVideo(videoId, videoHeightOf(dataSpec.uri))
                    ?: throw IllegalStateException("No video stream for $videoId")
                isUpgradedUri(dataSpec.uri) -> StreamResolver.resolveUpgrade(videoId)
                else -> StreamResolver.resolve(videoId)
            }
        }
    } catch (e: IOException) {
        throw e
    } catch (e: Exception) {
        throw IOException(e.message ?: com.opentune.i18n.Tr.f("Couldn't resolve a stream for {0}", videoId), e)
    }
    // googlevideo expects the media request to look like the client that
    // minted the URL; these are also the headers StreamResolver probed with.
    return dataSpec.withUri(url.toUri())
        .withAdditionalHeaders(if (externalStreamKeyOf(dataSpec.uri) != null) emptyMap() else StreamResolver.mediaHeadersFor(url))
}

/**
 * Tells [StreamResolver] when googlevideo refuses a URL it handed out, so
 * the cached URL is dropped and the next attempt resolves a new one, and when
 * one opens so a successful play clears any earlier video refusal count.
 * After a timeout it closes the connections nobody is using, the silent one among
 * them, so the player's next try, which comes at once, opens a new one.
 */
@OptIn(UnstableApi::class)
internal class RefusalReportingDataSource(
    private val upstream: HttpDataSource,
) : DataSource by upstream {
    // Passed on by hand: Kotlin's `by` skips DataSource's Java default for this one, which
    // answers an empty map, and the FLAC's length in Content-Range went missing (see ChunkedDataSource).
    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun open(dataSpec: DataSpec): Long = try {
        upstream.open(dataSpec).also { StreamResolver.onPlaybackOpened(dataSpec.uri.toString()) }
    } catch (e: HttpDataSource.InvalidResponseCodeException) {
        StreamResolver.onPlaybackRefused(dataSpec.uri.toString(), e.responseCode)
        throw e
    } catch (e: HttpDataSource.HttpDataSourceException) {
        throw e.also(::dropSilent)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = try {
        upstream.read(buffer, offset, length)
    } catch (e: HttpDataSource.HttpDataSourceException) {
        throw e.also(::dropSilent)
    }

    private fun dropSilent(e: HttpDataSource.HttpDataSourceException) {
        // An open's timeout comes wrapped in others, a read's doesn't.
        if (generateSequence<Throwable>(e) { it.cause }.none { it is SocketTimeoutException }) return
        // Its own is in use until it's closed; closing twice is harmless.
        runCatching { upstream.close() }
        Http.client.connectionPool.evictAll()
    }

    class Factory(private val upstream: HttpDataSource.Factory) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            RefusalReportingDataSource(upstream.createDataSource())
    }
}

/**
 * Sends streamed tracks through the cache and resolver, and anything else
 * (local `content://` files) straight to the platform data source, so local
 * files neither fill the cache nor go looking for a YouTube stream.
 */
@OptIn(UnstableApi::class)
internal class SchemeRoutingDataSource(
    private val streams: DataSource,
    private val local: DataSource,
) : DataSource {
    private var active: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        streams.addTransferListener(transferListener)
        local.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val target = if (videoIdOf(dataSpec.uri) != null) streams else local
        active = target
        return target.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        active?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): Uri? = active?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = active?.responseHeaders.orEmpty()

    override fun close() {
        active?.close()
        active = null
    }

    class Factory(
        private val streams: DataSource.Factory,
        private val local: DataSource.Factory,
    ) : DataSource.Factory {
        override fun createDataSource(): DataSource =
            SchemeRoutingDataSource(streams.createDataSource(), local.createDataSource())
    }
}

/** The agent direct streams are fetched with: the app's name, as podcast and radio hosts expect. */
internal const val DIRECT_AGENT = "NepTune/1.0 (Android; podcast and radio player)"
