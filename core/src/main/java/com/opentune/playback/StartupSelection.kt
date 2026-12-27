package com.opentune.playback

import android.net.Uri
import androidx.media3.datasource.DataSpec
import com.opentune.data.lossless.ExternalStreams
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.AudioQuality
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Prefer a cached source or a JioSaavn match, tried before YouTube's own
 * stream is looked up; never wait for FLAC at startup. With JioSaavn on,
 * YouTube is the last resort: the song waits a few seconds for JioSaavn's
 * answer rather than starting on YouTube when it's a little slow.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class StartupSelection(
    private val song: Song,
    private val original: Uri,
    private val maximum: () -> Boolean = { AppSettings.effectiveAudioQuality == AudioQuality.MAX },
    /** Whether lossless is wanted at all, at any quality setting (an add-on can give it). */
    private val losslessWanted: () -> Boolean = { ExternalStreams.allowed(true) },
    /** A stream picked by hand in Search's Add-ons tab for this song, if there is one. */
    private val picked: (String) -> ExternalStreams.Rendition? = { id -> ExternalStreams.cached(id)?.takeIf { it.picked } },
    /** Whether JioSaavn may be tried before YouTube's own stream: whenever external sources are allowed, not only at Max. */
    private val saavnWanted: () -> Boolean = { ExternalStreams.allowed(false) },
    private val lookupBudgetMs: Long = 6_000L,
    private val findJioSaavn: suspend (Song, Long) -> ExternalStreams.Rendition? = ExternalStreams::findJioSaavn,
    /**
     * Whether this song may start on a lossless file now: the one playing, or one of the next two
     * readied ahead with Preload upcoming songs on. Any other song opened early starts on YouTube
     * or JioSaavn, and its FLAC is fetched once it plays.
     */
    private val losslessNow: () -> Boolean = { true },
    /** Whether the connection was too slow for lossless lately. */
    private val tooSlow: () -> Boolean = ExternalStreams::slowHold,
    /** Whether all of a file is on the phone, so it plays whatever the connection does. */
    private val keptWhole: (ExternalStreams.Rendition) -> Boolean = { false },
    private val cached: (String) -> ExternalStreams.Rendition? = ExternalStreams::cached,
) {
    private val mutex = Mutex()
    @Volatile var selected: Uri? = null
        private set
    suspend fun resolve(spec: DataSpec): DataSpec = mutex.withLock {
        currentCoroutineContext().ensureActive()
        if (selected == null) {
            // A lossless file already found starts the song whenever lossless is on, not only at Max,
            // but only the song playing now or one readied ahead for it: any other opened early waits until it plays.
            // A stream picked by hand in Search starts the song whatever the quality setting.
            val now = losslessNow()
            val ready = picked(song.videoId)?.takeIf { it.mimeType == null && (now || !it.lossless) }
                ?: if (now && (maximum() || losslessWanted())) cached(song.videoId)?.takeIf { it.mimeType == null && it.lossless && (!tooSlow() || keptWhole(it)) } else null
            // The song starts on YouTube only if JioSaavn has no match or is slower than the budget; the lookup itself
            // carries on (see ExternalStreams.findJioSaavn) and the upgrade switches to it when it answers.
            val rendition = ready ?: if (maximum() || saavnWanted()) try {
                val lookup = ExternalStreams.background.async { findJioSaavn(song, song.durationMillis()) }
                withTimeoutOrNull(lookupBudgetMs) { lookup.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } else null
            selected = rendition?.let { externalStreamUri(song.videoId, it.key) } ?: original
            com.opentune.data.DebugLog.d("StartupSelection", "${song.videoId} starts on " + when {
                rendition != null -> rendition.label
                !now && (maximum() || losslessWanted()) -> "YouTube for now: opened ahead of time, not readied in lossless, so its lossless file waits until it plays"
                maximum() || saavnWanted() -> "YouTube: JioSaavn had no match within ${lookupBudgetMs / 1000}s"
                else -> "YouTube: external sources are off for this quality setting"
            })
        }
        spec.withUri(selected!!)
    }
}

internal fun startupToken(uri: Uri): String? = if (videoIdOf(uri) != null) uri.getQueryParameter("startup") else null
internal fun withoutStartup(uri: Uri): Uri = uri.buildUpon().clearQuery().apply {
    uri.queryParameterNames.filterNot { it == "startup" }.forEach { name ->
        uri.getQueryParameters(name).forEach { appendQueryParameter(name, it) }
    }
}.build()
internal fun youtubeFallbackUri(id: String, upgraded: Boolean = false): Uri = streamUri(id, upgraded).buildUpon().appendQueryParameter("fallback", "youtube").build()

/**
 * [uri] as a settled audio address: its startup token is gone and a plain
 * YouTube address carries the `fallback=youtube` mark, so rebuilding the item
 * plays that same stream instead of starting a new [StartupSelection].
 */
internal fun settledAudioUri(uri: Uri): Uri {
    val direct = withoutStartup(uri)
    if (videoIdOf(direct) == null) return direct
    if (externalStreamKeyOf(direct) != null) return direct
    if (direct.getQueryParameter("fallback") != null) return direct
    return direct.buildUpon().appendQueryParameter("fallback", "youtube").build()
}

/**
 * The audio address video mode should use for [id], given the [stashed] item
 * that was playing, its [selected] stream (null while still choosing), and a
 * [cached] external rendition as fallback. It never returns a startup-tagged
 * URI, so switching to video keeps the same audio stream without another
 * [StartupSelection] or its JioSaavn lookup wait.
 */
internal fun videoAudioUri(
    id: String,
    stashed: Uri?,
    selected: Uri?,
    cached: ExternalStreams.Rendition?,
): Uri {
    if (stashed != null) {
        if (selected != null && externalStreamKeyOf(selected) != null) return settledAudioUri(selected)
        cached?.let { return externalStreamUri(id, it.key) }
        return settledAudioUri(selected ?: stashed)
    }
    cached?.let { return externalStreamUri(id, it.key) }
    return settledAudioUri(trackUri(id))
}



