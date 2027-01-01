package com.opentune.playback

import com.opentune.data.connect.meant
import com.opentune.data.lossless.Draining
import com.opentune.data.lossless.ExternalStreams
import com.opentune.data.lossless.LosslessHold
import com.opentune.data.lossless.SourceRegistry
import com.opentune.data.lossless.SourceTier
import com.opentune.data.model.artworkAt
import com.opentune.data.model.durationMillis
import kotlinx.coroutines.ensureActive

import android.app.ActivityManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.LoudnessEnhancer
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.car.app.connection.CarConnection
import androidx.core.net.toUri
import androidx.lifecycle.Observer
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommands
import androidx.media3.session.LibraryResult
import com.opentune.data.radio.Radio
import com.opentune.data.podcasts.Podcasts
import com.opentune.data.sponsorblock.SponsorBlock
import android.os.Bundle
import androidx.media3.session.SessionResult
import androidx.media3.session.SessionCommand
import androidx.media3.session.CommandButton
import androidx.media3.session.SessionError
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.guava.future
import com.opentune.data.DebugLog as Log
import com.opentune.data.download.spokenDownload
import com.opentune.data.isYouTubeId
import com.opentune.data.subsonic.Subsonic
import com.opentune.data.listenbrainz.ListenBrainz
import com.opentune.data.download.Downloads
import com.opentune.data.lastfm.LastFm
import com.opentune.data.library.LibraryStore
import com.opentune.data.library.SongRef
import com.opentune.data.NerdStats
import com.opentune.data.LoudnessReport
import com.opentune.data.LoudnessState
import com.opentune.data.history.History
import com.opentune.data.local.LocalMusic
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.reco.Recommendations
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.NotificationControls
import com.opentune.data.settings.bitPerfectMode
import com.opentune.data.settings.CrossfeedChoice
import com.opentune.data.settings.EffectsQuality
import com.opentune.data.settings.EngineSettings
import com.opentune.data.settings.ReplayGainChoice
import com.opentune.playback.dsp.ChorusParams
import com.opentune.playback.dsp.CompressorParams
import com.opentune.playback.dsp.CrossfeedMode
import com.opentune.playback.dsp.CrossfeedParams
import com.opentune.playback.dsp.DelayParams
import com.opentune.playback.dsp.DeviceTier
import com.opentune.playback.dsp.DspAudioProcessor
import com.opentune.playback.dsp.DspParams
import com.opentune.playback.dsp.GateParams
import com.opentune.playback.dsp.MixerParams
import com.opentune.playback.dsp.ReplayGain
import com.opentune.playback.dsp.ReplayGainMode
import com.opentune.playback.dsp.ReplayGainTags
import com.opentune.playback.dsp.SaturationParams
import com.opentune.playback.dsp.StemPlacement
import com.opentune.playback.dsp.StemRoomParams
import com.opentune.playback.dsp.StemTier
import com.opentune.playback.dsp.StereoParams
import com.opentune.playback.dsp.StudioRackParams
import com.opentune.playback.dsp.TptFilterParams
import com.opentune.playback.dsp.TransientParams
import com.opentune.playback.dsp.UtilityParams
import com.opentune.playback.dsp.roomParams
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import androidx.media3.common.Tracks
import android.content.IntentFilter
import android.content.BroadcastReceiver
import android.media.audiofx.AudioEffect
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

/**
 * Foreground media session hosting playback, the queue, autoplay, the audio
 * chain and listening history.
 *
 * Data path: an `opentune://track/<id>` item is looked up in [AudioCache]
 * first, by video id; only on a miss is it resolved through [StreamResolver]
 * and fetched. Local files (`content://`) skip both.
 *
 * Audio path: decoder → [DspAudioProcessor] (EQ, tone, balance, widening,
 * levelling, limiter) → ExoPlayer's silence skipping and speed/pitch → output.
 */
@OptIn(UnstableApi::class)
class PlaybackService : MediaLibraryService() {

    private var mediaSession: MediaLibrarySession? = null

    /** What Android Auto and other media browsers can browse; see [CarLibrary]. */
    private val car by lazy {
        CarLibrary(this, background = scope, onRowsChanged = { parent, count ->
            mediaSession?.notifyChildrenChanged(parent, count, null)
        })
    }
    private var carConnection: CarConnection? = null
    private var carConnectionType = CarConnection.CONNECTION_TYPE_NOT_CONNECTED
    private val carConnectionObserver = Observer<Int> { type ->
        if (carConnectionType != type) {
            carConnectionType = type
            refreshButtons()
        }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** What the car was last told of how the song playing sounds (see [describeForCar]). */
    private var carQuality: String? = null

    /** How the song playing sounds, while a car is connected; not of a song cast, which the device may get in another format. */
    private fun carQualityOf(player: Player): String? =
        if (carConnectionType == CarConnection.CONNECTION_TYPE_NOT_CONNECTED || castMirror?.active == true) null
        else CarQuality.of(player.currentTracks)

    /** Tells the session of a change in it. Others that read the session may show it too, but only with a car connected. */
    private fun describeForCar() {
        val player = mediaSession?.player as? FadingSessionPlayer
        val now = player?.let(::carQualityOf)
        if (now == carQuality) return
        carQuality = now
        player?.redescribe()
    }

    private var castMirror: CastMirror? = null
    /** The phone's own player; the session's, except while a Music Assistant speaker has the queue. */
    private var localPlayer: ExoPlayer? = null
    /** The session's player while a Music Assistant speaker has the queue. */
    private var maPlayer: MusicAssistantPlayer? = null
    // Repeat-all normally discards hand-queued rows behind the cursor. These never played.
    private val skippedOnSpeaker = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MediaItem, Boolean>())
    /** What the session had before the speaker took the queue (the phone's player, as the session wraps it), to give back. */
    private var phoneShown: Player? = null
    /** Ends the cast if the Music Assistant speaker goes away, or can't be used any more. */
    private var maGone: Job? = null
    private var radioJob: Job? = null
    private var radioSeed: String? = null
    /** The radio job is waiting before its next round, so a connection coming back can start it at once. */
    private var radioWaiting = false

    /** Seeds whose radio added nothing new; asking again would only repeat that. */
    private val exhaustedSeeds = mutableSetOf<String>()

    /** Every track queued since the service started, for "don't repeat songs". */
    private val sessionIds = mutableSetOf<String>()

    /** AutoPlay's songs taken out of the queue when the music moved on (see [adaptQueue]); not queued again this session. */
    private val droppedAutoplay = mutableSetOf<String>()
    /** The song the next radio leads with after AutoPlay's songs were replaced; then cleared. */
    private var restyleLead: Song? = null
    private var lastRestyleAt = 0L

    /** The item a failed load was last retried for, and how many times. See [recover]. */
    private var retried: Pair<String, Int> = "" to 0

    private var soundEffects: SoundEffects? = null
    private val dsp = DspAudioProcessor().apply { reportsPlan = true }
    /** The same effects, for the bridge player that carries a song across a quality swap. */
    private val bridgeDsp = DspAudioProcessor()
    /** And for the crossfade's tail, which plays out the old song while the next one comes in. */
    private val tailDsp = DspAudioProcessor()
    private var audioManager: AudioManager? = null
    private val startupSelections = ConcurrentHashMap<String, StartupSelection>()
    private val startupTokens = java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis())

    private var discordJob: Job? = null

    /** Shortly after the player settles (a skip fires several events at once), the card is brought up to date. */
    private fun tellDiscord(p: Player) {
        // Always recorded, account or not: the card design page's live
        // example reads the same state, paused from the first moment.
        discordJob?.cancel()
        discordJob = scope.launch {
            delay(DISCORD_SETTLE_MS)
            val item = p.currentMediaItem
            val song = item?.toSong()
            com.opentune.data.discord.DiscordRpc.update(
                song?.let {
                    com.opentune.data.discord.DiscordRpc.NowPlaying(
                        videoId = it.videoId,
                        title = it.title,
                        artist = it.artist,
                        album = it.albumName,
                        artworkUrl = it.thumbnailUrl.artworkAt(com.opentune.data.model.CARD_ART_PX),
                        durationMs = p.duration.takeIf { d -> d > 0 } ?: 0L,
                        positionMs = p.currentPosition,
                        rate = p.playbackParameters.speed,
                        playing = p.isPlaying,
                        quality = discordQuality(p),
                    )
                },
            )
        }
    }

    /**
     * The playing stream's quality for the Discord card, in the quality badge's own
     * terms: "Lossless · 16-bit · 44.1 kHz" for a lossless stream, the bitrate and
     * rate otherwise; null while the format isn't known. Bit depth is a
     * lossless-only figure, as on the format sheet.
     */
    private fun discordQuality(p: Player): String? {
        // The format getters live on ExoPlayer, not on the Player interface.
        val format = (p as? ExoPlayer)?.audioFormat ?: return null
        val flac = LosslessAudioPolicy.streamInfo(format)
        val info = AudioFormatInfo(
            codec = (format.codecs ?: format.sampleMimeType?.substringAfter('/'))?.uppercase(),
            mime = format.sampleMimeType,
            bitrateKbps = format.bitrate.takeIf { b -> b > 0 }?.div(1000),
            sampleRateHz = flac?.rate ?: format.sampleRate.takeIf { r -> r > 0 },
            channels = flac?.channels ?: format.channelCount.takeIf { c -> c > 0 },
            bitDepth = flac?.bits ?: when (format.pcmEncoding) {
                C.ENCODING_PCM_8BIT -> 8
                C.ENCODING_PCM_16BIT -> 16
                C.ENCODING_PCM_24BIT -> 24
                C.ENCODING_PCM_32BIT -> 32
                else -> null
            },
        )
        // The badge's lossless test: a bitrate no lossy codec reaches, or a lossless codec.
        val lossless = (info.bitrateKbps ?: 0) >= 700 ||
                info.codec?.let { c -> DISCORD_LOSSLESS_CODECS.any { c.contains(it, ignoreCase = true) } } == true
        val parts = buildList {
            if (lossless) {
                add("Lossless")
                info.bitDepth?.let { add("$it-bit") }
            } else {
                bestKbps(info, MeasuredBitrate.kbps.value, null)?.takeIf { it > 0 }?.let { add("$it kbps") }
            }
            info.sampleRateHz?.let { add(discordKhz(it)) }
        }
        return parts.joinToString(" · ").ifEmpty { null }
    }

    /** A sample rate in Hz as "44.1 kHz" or "96 kHz", trimming a trailing ".0". */
    private fun discordKhz(hz: Int): String =
        String.format(java.util.Locale.ROOT, "%.1f", hz / 1000.0).removeSuffix(".0") + " kHz"

    private fun selectedUri(uri: Uri): Uri = startupToken(uri)?.let { startupSelections[it]?.selected } ?: uri

    /**
     * Puts the playing song [id] onto its music video, or back onto its audio, where it stands.
     * Nothing happens unless [id] is the song playing, nor onto a video with music videos off.
     */
    private fun switchVideo(id: String, on: Boolean) {
        if (on && !AppSettings.playback.value.videoModeEnabled) return
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem ?: return
        if (item.mediaId != id) return
        // A switch to the mode already showing is not a switch: it
        // must not even touch the remembered rendition, let alone
        // build the item again.
        val alreadyVideo = item.localConfiguration?.uri?.let { isVideoUri(it) || isVideoOnlyUri(it) } == true
        if (on == alreadyVideo) return
        // An explicit tap asks to try the video again after a refused playback attempt.
        if (on) StreamResolver.clearVideoRefusal(id)
        val uri = if (on) {
            videoAudioStash = id to (item.localConfiguration?.uri ?: trackUri(id))
            videoModeSongId = id
            videoStreamUri(id, height = com.opentune.data.innertube.VideoQuality.START)
        } else {
            if (videoModeSongId == id) videoModeSongId = null
            audioUriFor(id).also { if (videoAudioStash?.first == id) videoAudioStash = null }
        }
        if (item.localConfiguration?.uri == uri) return
        // A rendition swap like the quality switch's own: the position
        // and play state are carried across by hand, because replacing
        // the playing item drops the playhead to its start.
        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        val playing = player.isPlaying
        stepUpJob?.cancel()
        // The picture turned on is the same listen: counted as a new one, the first part read as a skip.
        if (on) markSwap(id)
        player.swapStream(index, item.buildUpon().setUri(uri).setMimeType(null).build())
        if (position > 0) player.seekTo(index, position)
        if (playing) player.play()
        if (on) {
            updateExternalStats()
            stepUpVideo(id)
        }
    }

    /** [id] is about to be put on another stream: its transition isn't a new listen. */
    private fun markSwap(id: String) {
        swappingTo = id
        // If the player updates the item in place there's no transition to clear this.
        scope.launch { delay(4_000); if (swappingTo == id) swappingTo = null }
    }

    private var stepUpJob: Job? = null

    /**
     * After the light start plays, climb to the listener's chosen size. The size is looked up, and its
     * opening fetched, first: the picture and the sound both stop while it loads. Nothing is swapped when
     * it turns out to be the picture already playing.
     */
    private fun stepUpVideo(id: String) {
        stepUpJob?.cancel()
        stepUpJob = scope.launch {
            delay(8_000)
            val start = com.opentune.data.innertube.VideoQuality.START
            val chosen = videoHeightFor(id)
            if (chosen == start) return@launch
            fun current(): MediaItem? = (mediaSession?.player as? ExoPlayer)?.currentMediaItem?.takeIf { item ->
                val uri = item.localConfiguration?.uri
                item.mediaId == id && videoModeSongId == id && uri != null && (isVideoUri(uri) || isVideoOnlyUri(uri)) && videoStepOf(uri) == 0 &&
                        videoHeightOf(uri) == start
            }
            if (current() == null) return@launch
            val better = withContext(Dispatchers.IO) {
                runCatching {
                    val playing = StreamResolver.resolveVideo(id, start)
                    StreamResolver.clearVideoRefusal(id)
                    val next = StreamResolver.resolveVideo(id, chosen)
                    if (next == null || samePicture(playing, next)) return@runCatching false
                    preloadCache?.takeIf { unmeteredAndFree() }?.let { factory ->
                        val spec = androidx.media3.datasource.DataSpec.Builder().setUri(videoOnlyUri(id, height = chosen)).setPosition(0).setLength(VIDEO_WARM_BYTES).build()
                        runCatching { androidx.media3.datasource.cache.CacheWriter(factory.createDataSource(), spec, null, null).cache() }
                    }
                    true
                }.getOrDefault(false)
            }
            val item = current()
            if (!better || item == null || crossfade?.blending == true || videoHeightFor(id) != chosen) return@launch
            val player = mediaSession?.player as? ExoPlayer ?: return@launch
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            val playing = player.isPlaying
            markSwap(id)
            player.swapStream(index, item.buildUpon().setUri(videoStreamUri(id, height = chosen)).build())
            if (position > 0) player.seekTo(index, position)
            if (playing) player.play()
        }
    }

    /**
     * The one address a song's audio plays from, whichever mode shows it:
     * the rendition it was on when video mode took over, else the best
     * external rendition on record for it, else its plain track address.
     */
    private fun audioUriFor(id: String): Uri {
        val stashed = videoAudioStash?.takeIf { it.first == id }?.second
        val token = stashed?.let(::startupToken)
        val selected = if (token != null) startupSelections[token]?.selected else stashed
        return videoAudioUri(id, stashed, selected, ExternalStreams.cached(id)?.let {
            if (it.lossless && !it.picked && ExternalStreams.slowHold()) ExternalStreams.saavnFor(id) else it
        })
    }

    /**
     * Puts the current song back onto its video item when something rebuilt
     * it plain while the user had it in video mode. The video item's audio
     * side is built from audioUriFor, so the heal restores the upgrade as
     * well as the picture; position and play state are carried across like
     * the switch's own swap, and the swap is marked so the transition it
     * causes is not mistaken for a new listen or a new start.
     */
    /**
     * Resolves the playing song's picture ahead of time, quietly, so switching
     * to video finds its address ready instead of asking then, and caches its
     * opening so the switch starts from the phone instead of the network.
     * Waits until the app is on screen, where the switch is: a song played with it hidden costs
     * no lookup. Skipped on metered or saving links, and only [VIDEO_WARM_BYTES] of the
     * picture are cached rather than the whole file. Nothing about playback
     * changes.
     */
    private fun warmVideoPicture(id: String): Job? {
        if (!AppSettings.playback.value.videoModeEnabled || !isYouTubeId(id) || !unmeteredAndFree()) return null
        return scope.launch(Dispatchers.IO) {
            AppOnScreen.awaitShown()
            runCatching {
                if (!unmeteredAndFree()) return@runCatching
                val start = com.opentune.data.innertube.VideoQuality.START
                StreamResolver.resolveVideo(id, start)
                // And the picture's opening into the cache, so the switch
                // starts from the phone instead of the network.
                val factory = preloadCache ?: return@runCatching
                val spec = androidx.media3.datasource.DataSpec.Builder()
                    .setUri(videoOnlyUri(id, height = start)).setPosition(0)
                    .setLength(VIDEO_WARM_BYTES).build()
                androidx.media3.datasource.cache.CacheWriter(factory.createDataSource(), spec, null, null).cache()
            }
        }
    }

    /** The pictures being readied, or waiting for the app to be on screen: this song's and the next one's. */
    private var videoWarmth: List<Job> = emptyList()

    private fun healVideoMode() {
        val id = videoModeSongId ?: return
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem ?: return
        if (item.mediaId != id) return
        val uri = item.localConfiguration?.uri ?: return
        if (isVideoUri(uri) || isVideoOnlyUri(uri)) return
        if (crossfade?.blending == true) return
        healingVideoTo = id
        val index = player.currentMediaItemIndex
        val position = player.currentPosition
        val playing = player.isPlaying
        StreamResolver.clearVideoRefusal(id)
        player.swapStream(index, item.buildUpon().setUri(videoStreamUri(id, height = videoHeightFor(id))).build())
        if (position > 0) player.seekTo(index, position)
        if (playing) player.play()
    }

    /**
     * [item] pointed at exactly the stream the main player chose for it, so a
     * second player plays the same file (and reads it from the cache) rather
     * than choosing again; null while the choice is still being made.
     */
    private fun sameStream(item: MediaItem): MediaItem? {
        val raw = item.localConfiguration?.uri ?: return null
        val token = startupToken(raw)
        if (token != null && startupSelections[token]?.selected == null) return null
        var uri = withoutStartup(selectedUri(raw))
        val id = videoIdOf(uri)
        if (id != null && isYouTubeId(id) && !Podcasts.isEpisode(id) && externalStreamKeyOf(uri) == null && uri.getQueryParameter("fallback") == null) {
            uri = uri.buildUpon().appendQueryParameter("fallback", "youtube").build()
        }
        return item.buildUpon().setUri(uri).build()
    }

    /** The stream to read [item]'s sound from for a mix: the one chosen, or its plain address before that. */
    private fun analysisUri(item: MediaItem): Uri? = item.localConfiguration?.uri?.let { withoutStartup(selectedUri(it)) }

    override fun onCreate() {
        com.opentune.data.AppInUse.started.value = true
        // A start with no opening ahead of it (a media button, the widget,
        // another device handing this one a song) must not leave the
        // deferred startup work waiting on an opening that is not coming:
        // the resolver and its neighbours are in that queue. When the
        // opening did begin, this does nothing and the gate keeps its hold.
        // Nor on a new install: Android's Bluetooth looks into every media app
        // as it's installed, which starts this service with nothing to play,
        // and the whole queue then ran over the app's first opening. There the
        // gate's own fallback opens it seconds later if the app isn't opened.
        if (com.opentune.data.settings.AppSettings.ui.value.welcome != com.opentune.data.settings.WelcomeState.DUE) {
            com.opentune.data.OpeningGate.openForBackgroundStart()
        }
        super.onCreate()
        val context: Context = this
        // What Dolby this device can decode or pass on, before any add-on is asked for it.
        DolbyOutput.refresh(context)
        PlaybackHooks.notificationProvider?.invoke(context)?.let { setMediaNotificationProvider(it) }
        // The app died last time while the phone's DAC or jack was being opened exclusively
        // (a crash in AAudio can't be caught): that output goes back to Android's own, so the
        // app doesn't close again each time music starts.
        com.opentune.playback.nativeout.AAudioGuard.start(noBackupFilesDir) {
            AppSettings.updatePlayback {
                if (it.bitPerfectOutput == com.opentune.data.settings.BitPerfectOutput.BUILT_IN ||
                    it.bitPerfectOutput == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK
                ) it.copy(bitPerfectOutput = com.opentune.data.settings.BitPerfectOutput.OFF) else it
            }
        }
        // Android 12 and later refuse a media notification's foreground start from the
        // background: a song another device hands this phone with the app closed played
        // with no notification at all. Then a plain one says so and opens the player.
        setListener(object : Listener {
            override fun onForegroundServiceStartNotAllowedException() = PlayingHereNotice.show(context, mediaSession?.player?.currentMediaItem?.mediaMetadata)
        })

        val songSources = SongSources(context)
        val cached = songSources.cached
        preloadCache = cached
        val direct = songSources.direct
        // Each song asks the load control every quarter megabyte, so its limits hold (see FineLoadingSources).
        val sources = FineLoadingSources(songSources.routing)
        val qualitySources = object : MediaSource.Factory by sources {
            override fun createMediaSource(mediaItem: MediaItem): MediaSource {
                val input = mediaItem.localConfiguration?.uri ?: return sources.createMediaSource(mediaItem)
                if (videoIdOf(input) == null) return sources.createMediaSource(mediaItem)
                // Most of a queue: a song's bare address, with nothing in it to read.
                val bare = input.encodedQuery == null
                val addonKey = if (bare) null else externalStreamKeyOf(input)
                val addon = addonKey?.let { ExternalStreams.get(mediaItem.mediaId, it) }?.takeIf { it.addonId != null }
                if (addon != null) {
                    val http = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(com.opentune.data.addons.AddonHttp.mediaClient)
                    val plain = androidx.media3.datasource.DefaultDataSource.Factory(context, http)
                    // A link that won't open (expired, refused) is swapped for a new one from the same
                    // add-on and opened again, so the song stays on its FLAC instead of falling back.
                    // A request the player has stopped reading is ended, and the rest asked for when it reads on.
                    val renewing = androidx.media3.datasource.DataSource.Factory {
                        HangUpWhenIdle(RenewingDataSource(plain.createDataSource(), renew = { failed -> ExternalStreams.refreshLink(mediaItem.mediaId, addon.key, failed) }))
                    }
                    val resolving = androidx.media3.datasource.ResolvingDataSource.Factory(renewing) { spec ->
                        // Re-check enablement/output before each manifest or segment request.
                        val resolved = ExternalStreams.resolve(mediaItem.mediaId, addon.key)
                        if (externalStreamKeyOf(spec.uri) != null) spec.withUri(android.net.Uri.parse(resolved)) else spec
                    }
                    // Kept in the song cache under the add-on stream's own address (not the
                    // short-lived URL it resolves to), so an upgrade can be fetched ahead
                    // by a silent player and then played from what's already here.
                    // In pieces, each asked for only as playback nears it (see ChunkedDataSource).
                    val pieces = androidx.media3.datasource.DataSource.Factory { ChunkedDataSource(resolving.createDataSource()) { true } }
                    val data = androidx.media3.datasource.cache.CacheDataSource.Factory()
                        .setCache(AudioCache.get(context))
                        .setUpstreamDataSourceFactory(pieces)
                        .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    return FineLoadingSources(data).createMediaSource(mediaItem.buildUpon().setMimeType(addon.mimeType).build())
                }
                val uri = if (bare) input else withoutStartup(input)
                val id = videoIdOf(uri) ?: return sources.createMediaSource(mediaItem)
                if (!bare && isVideoUri(uri)) {
                    // Video mode: the song's own audio on the rendition it is on
                    // (see audioUriFor — an upgraded song keeps its upgrade under
                    // the picture), chosen by this same factory so its usual
                    // source choice applies, with the picture-only stream laid
                    // over it. One item to the queue and the seek bar; two
                    // streams underneath, started together.
                    val audioSide = this.createMediaSource(mediaItem.buildUpon().setUri(audioUriFor(id)).build())
                    val picture = mediaItem.buildUpon().setUri(videoOnlyUri(id, videoStepOf(uri), videoHeightOf(uri))).build()
                    // An art track's picture is its linked music video, without the stretches of it
                    // that aren't the song, so the two run in step; cut where the song ends.
                    val link = StreamResolver.videoLinkOf(id)
                    val videoSide = if (link == null) sources.createMediaSource(picture) else linkedPicture(sources, picture, link)
                    // The picture side leads: a merged source publishes its
                    // first source's item as the playing one, and the player
                    // reads video mode off that item's address — led by the
                    // audio side, the item would read as a plain song and the
                    // switch would settle straight back off.
                    return androidx.media3.exoplayer.source.MergingMediaSource(
                        /* adjustPeriodTimeOffsets = */ false,
                        /* clipDurations = */ link != null && link.pictureMs() >= link.songMs,
                        videoSide, audioSide,
                    )
                }
                if (!isYouTubeId(id) || Podcasts.isEpisode(id) || !bare && (externalStreamKeyOf(uri) != null ||
                    uri.getQueryParameter("fallback") == "youtube")) return sources.createMediaSource(mediaItem)
                if (bare || !isVideoOnlyUri(uri)) mediaItem.offlineCopy()?.let { return sources.createMediaSource(it) }
                val token = "s${startupTokens.incrementAndGet()}"
                val tagged = uri.buildUpon().appendQueryParameter("startup", token).build()
                // Lossless for the song playing now, and for the next two readied ahead with Preload
                // upcoming songs on (see prefetchAhead): any other song ExoPlayer opens early starts on
                // YouTube or JioSaavn, and its FLAC is fetched once it plays (scheduleUpgrade).
                val selection = StartupSelection(mediaItem.toSong(), uri, losslessNow = { nowPlayingId.let { it == null || it == id } || id in losslessAhead },
                    keptWhole = { keptWhole(externalStreamUri(id, it.key)) })
                // Selection wraps the cache, so external audio never enters a YouTube cache entry.
                val choosing = ResolvingDataSource.Factory(cached) { spec ->
                    startupSelections[token] = selection
                    val resolved = runBlocking { selection.resolve(spec) }
                    scope.launch {
                        updateExternalStats(); applyLoudness()
                        if (selection.selected?.let(::externalStreamKeyOf) == null) lookAgainPreloaded(token, mediaItem)
                    }
                    resolved
                }
                return FineLoadingSources(SchemeRoutingDataSource.Factory(choosing, direct))
                    .createMediaSource(mediaItem.buildUpon().setUri(tagged).build())
            }
        }

        // The main player and the bridge decode the same way: the bridge used to
        // take the phone's default FLAC decoder, which some phones can't play
        // add-on FLAC with, so the swap to it failed and the song stayed on YouTube.
        fun renderersFor(effects: DspAudioProcessor, exclusive: Boolean, allowFloat: Boolean = true, meterLevels: Boolean = false) = object : DefaultRenderersFactory(context) {
            // The main player measures its song's bitrate from the audio (see MeasuredBitrate); the others don't.
            override fun buildAudioRenderers(
                context: Context,
                extensionRendererMode: Int,
                mediaCodecSelector: androidx.media3.exoplayer.mediacodec.MediaCodecSelector,
                enableDecoderFallback: Boolean,
                audioSink: AudioSink,
                eventHandler: android.os.Handler,
                eventListener: androidx.media3.exoplayer.audio.AudioRendererEventListener,
                out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>,
            ) {
                if (!exclusive) super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
                else out.add(MeasuringAudioRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink))
                // Dolby Digital and Dolby Digital Plus (Atmos's 5.1 or 7.1 bed) on phones with no
                // Dolby decoder of their own. After the platform's renderer, so the phone's own
                // decoder, or passing the stream to a receiver over HDMI, still comes first.
                out.add(androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer(eventHandler, eventListener, audioSink))
            }
            init {
                setEnableDecoderFallback(true)
                setMediaCodecSelector { mime, secure, tunneling ->
                    val selector = if (mime == "audio/flac") androidx.media3.exoplayer.mediacodec.MediaCodecSelector.PREFER_SOFTWARE
                    else androidx.media3.exoplayer.mediacodec.MediaCodecSelector.DEFAULT
                    selector.getDecoderInfos(mime, secure, tunneling).filterNot {
                        mime == "audio/flac" && LosslessAudioPolicy.unsafeFlacDecoder(it.name)
                    }
                }
            }
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = com.opentune.playback.dsp.PrecisionAudioSink(
                // The effects run in the precision sink, on float samples, not in Media3's chain.
                // Float is always allowed through; the precision sink decides, song by song, whether to use it.
                DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(true)
                    .setAudioProcessorChain(DefaultAudioSink.DefaultAudioProcessorChain(emptyArray(), quietSilenceSkipper(), androidx.media3.common.audio.SonicAudioProcessor()))
                    .apply {
                        // Only the main player takes the DAC exclusively: the bridge opening its
                        // own output would switch the DAC under the song that's playing.
                        // OpenTune's own bit-perfect outputs first (USB driver, exclusive built-in DAC),
                        // then Android 14's USB path, then Android's usual output.
                        if (exclusive) setAudioOutputProvider(com.opentune.playback.nativeout.NativeOutputProvider(ExclusiveUsbOutputProvider(
                            androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider.Builder(context).build())))
                    }
                    .build(),
                effects,
                // Float where asked for, and for an exclusive USB DAC whenever the song has more
                // than 16 bits: float carries 24-bit samples exactly, and they go out whole.
                // Not while the song is stretched in time: Media3 changes speed and pitch, skips
                // silence and nudges a listening room's sync only on 16-bit output, and on float
                // it quietly plays at normal speed. The effects still run on float before that.
                floatWanted = { source ->
                    allowFloat && !stretching() && (
                            AppSettings.playback.value.floatOutput ||
                                    ((BitPerfectUsb.wanted || com.opentune.playback.nativeout.NativeOutputProvider.mode.let {
                                        it == com.opentune.data.settings.BitPerfectOutput.USB_DIRECT || it == com.opentune.data.settings.BitPerfectOutput.BUILT_IN ||
                                                it == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK
                                    }) && source != C.ENCODING_PCM_16BIT && source != C.ENCODING_PCM_8BIT)
                            )
                },
                meterLevels = meterLevels,
            )
        }
        val renderers = renderersFor(dsp, exclusive = true, meterLevels = true)

        // Start as soon as a little audio is in: the defaults wait for 2.5 s,
        // which is video-sized caution. A stream starts after half a second buffered
        // and a local file after a quarter second.
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMsForStreaming(30_000, FAR_BUFFER_MS, 500, 2_000)
            .setBufferDurationsMsForLocalPlayback(5_000, FAR_BUFFER_MS, 250, 500)
            // The byte ceiling decides, not the time one: a whole song at CD
            // quality, a couple of minutes at 24-bit/96 kHz, so a fetched track is
            // fetched once and seeks within it are instant. 8 MB held only about
            // 15 s of hi-res FLAC, and any dip in the connection stalled it.
            .setTargetBufferBytes(FAR_BUFFER_BYTES)
            // However heavy the stream, at least the minimum time ahead is held.
            .setPrioritizeTimeOverSizeThresholds(true)
            .setBackBuffer(BACK_BUFFER_MS, true)
            .build()

        val player = ExoPlayer.Builder(context, renderers)
            .setMediaSourceFactory(qualitySources)
            .setLoadControl(
                LossyHoldBack(loadControl, LOSSY_AHEAD_MS * 1_000L, FLAC_AHEAD_MS * 1_000L,
                    // JioSaavn's isn't one; a stream no longer on record is taken for one.
                    flac = { item -> item.localConfiguration?.uri?.let { externalStreamKeyOf(selectedUri(it)) }
                        ?.let { ExternalStreams.get(item.mediaId, it)?.lossless != false } == true },
                    flacStartUs = FLAC_START_AHEAD_MS * 1_000L,
                    playing = { nowPlayingId },
                    whole = { wholeFlacAhead },
                    // Data saver: the song a couple of minutes ahead, the next its first seconds,
                    // and half a minute while paused. Each hold ends the request under it at once.
                    saving = com.opentune.data.DataPolicy::saving,
                    onHold = HangUpWhenIdle.Watch::held,
                ) { lossyHeldBack?.isActive == true },
            )
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .setSpatializationBehavior(
                        if (AppSettings.playback.value.systemSpatialAudio) C.SPATIALIZATION_BEHAVIOR_AUTO
                        else C.SPATIALIZATION_BEHAVIOR_NEVER
                    )
                    .build(),
                /* handleAudioFocus= */ true,
            )
            .setHandleAudioBecomingNoisy(true)
            // On a watch, music waits for Bluetooth headphones rather than playing from its
            // speaker, unless the person allowed that. Other devices are unaffected.
            .setSuppressPlaybackOnUnsuitableOutput(PlaybackHooks.watchSpeakerAllowed?.invoke() != true)
            .build()
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioMimeTypes("audio/flac", "audio/alac", "audio/raw").build()
        // A silent, never-playing copy of the player for upgrades: it loads the
        // better stream from where the song is, through the same sources and
        // so into the same cache, and the swap then reads what it fetched.
        auditionPlayer = {
            ExoPlayer.Builder(context, renderersFor(bridgeDsp, exclusive = false))
                .setMediaSourceFactory(qualitySources)
                .setLoadControl(
                    DefaultLoadControl.Builder()
                        .setBufferDurationsMsForStreaming((AUDITION_AHEAD_MS + 10_000).toInt(), (AUDITION_AHEAD_MS + 20_000).toInt(), 500, 1_000)
                        .setPrioritizeTimeOverSizeThresholds(true)
                        .build(),
                )
                .build()
                .apply { volume = 0f; playWhenReady = false }
        }
        player.addListener(playerListener)
        player.addAnalyticsListener(PipelineTelemetry)
        player.addAnalyticsListener(periodWatch)
        player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onBandwidthEstimate(eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime, totalLoadTimeMs: Int, totalBytesLoaded: Long, bitrateEstimate: Long) {
                // A switch's own player and a blend's share the meter, and hold its connection open with nothing left to fetch.
                if (!PlaybackRequests.switchingStream && crossfade?.blending != true) LosslessHold.now.fetched(totalBytesLoaded, totalLoadTimeMs.toLong())
            }
        })
        // Where the song is being heard, for pictures that move with
        // the sound; read on the main thread, where the player lives.
        // The stem room delays the sound by its sorting window; the
        // heard position stands that far behind the player's clock.
        PlaybackRequests.heardPosition = { (player.currentPosition - stemLatencyMs).coerceAtLeast(0L) }
        PlaybackRequests.playing = { player.isPlaying && transportFades?.shownPlayWhenReady() != false }
        publishSongPlaying()

        val effects = SoundEffects(player)
        soundEffects = effects
        scope.launch { AppSettings.sound.collect(effects::apply) }
        scope.launch {
            combine(AppSettings.equalizer, AppSettings.sound, AppSettings.playback, BitPerfectUsb.status, volumeTick) { _, _, _, _, _ -> Unit }
                .collect { applyDspParams() }
        }
        scope.launch {
            AppSettings.playback.map { it.skipSilence }.distinctUntilChanged().collect {
                // Silenced while casting, the phone would take every song for silence and race through it.
                player.skipSilenceEnabled = it && castMirror?.active != true
            }
        }
        scope.launch {
            AppSettings.playback.map { it.notificationControls }.distinctUntilChanged().collect { refreshButtons() }
        }
        networkWatch()
        // Data saver coming on or off (the network, Android's Data Saver, the setting): what's
        // readied ahead follows at once. The player's buffer asks it each time, so needs nothing.
        scope.launch(Dispatchers.Main) { com.opentune.data.DataPolicy.now.drop(1).collect { updatePreload() } }
        PreloadPlanner.attach(preloadHost)
        // Turning autoplay back on near the end of the queue should fetch now,
        // not at the next track change.
        scope.launch {
            AppSettings.playback.map { it.autoplay to it.recommender }.distinctUntilChanged().collect {
                radioJob?.cancel()
                radioSeed = null
                exhaustedSeeds.clear()
                extendQueueIfNeeded()
            }
        }
        scope.launch {
            combine(
                AppSettings.playback.map { it.pauseListeningHistory to it.listeningHistoryTarget }.distinctUntilChanged(),
                com.opentune.data.account.AccountStore.accounts.map { list -> list.firstOrNull { it.active }?.id }.distinctUntilChanged(),
            ) { policy, account -> policy to account }.distinctUntilChanged().drop(1).collect {
                // Never backfill time heard while paused, or report it to a different account.
                historyGeneration++
                historyWork.cancel()
                historyWork = SupervisorJob(scope.coroutineContext[Job])
                resetAccountSync()
            }
        }
        scope.launch { trackListening(player) }
        scope.launch {
            AppSettings.playback.map { listOf(it.losslessStreaming, it.losslessWifiOnly, it.losslessOffSpeaker, it.losslessHiRes, it.dolbyAtmos, it.jioSaavnQuality, it.qobuzRelayUrl, it.wifiQuality, it.mobileQuality) }
                .distinctUntilChanged().collect { recheckExternal(player) }
        }
        scope.launch {
            AppSettings.playback.map { Triple(it.loudnessNormalization, it.normalizeOnSpeaker, it.volumeLevel) }.distinctUntilChanged().collect { applyLoudness() }
        }
        // A stream's audio reaching the meter (after the service last looked, on a skip): Signal
        // Path says it's being measured.
        scope.launch {
            StreamLoudness.heard.drop(1).collect {
                if (player.currentMediaItem?.let(::playingRendition) is PlayingRendition.External) applyLoudness()
            }
        }
        // A stream's figure kept (a play of it just finished, repeat one starting it again) or read
        // in at start: the song playing may have one now.
        scope.launch {
            StreamLoudness.revision.drop(1).collect {
                if (player.currentMediaItem?.let(::playingRendition) is PlayingRendition.External) applyLoudness()
            }
        }
        scope.launch {
            AppSettings.playback.map { listOf(it.preloadUpcoming, it.preloadBoostOnWifi, it.losslessPreload, it.preloadMore, it.preloadMoreCount) }.distinctUntilChanged().collect { (preload) ->
                preload as Boolean
                updatePreload(player)
                // Off, nothing more is looked up or fetched for songs ahead; on again, they're readied now.
                if (preload) prefetchAhead() else stopReadyingAhead()
            }
        }

        scope.launch { runSleepTimer(player) }
        scope.launch {
            AppSettings.playback.map { it.systemEffects }.distinctUntilChanged().collect { openEffectSession(player.audioSessionId) }
        }
        // The Discord card follows the song, its place and whether it's playing.
        player.addListener(object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_PLAYBACK_PARAMETERS_CHANGED, Player.EVENT_MEDIA_METADATA_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_TIMELINE_CHANGED,
                    )
                ) tellDiscord(p)
            }
        })
        tellDiscord(player)
        // While a song plays, the card is re-anchored on a slow beat: Discord
        // runs its bar from the last timestamps it was given, and over a long
        // song those would otherwise drift from the player's own place.
        scope.launch {
            while (true) {
                delay(DISCORD_REANCHOR_MS)
                if (player.isPlaying) tellDiscord(player)
            }
        }
        crossfade = Crossfade(
            scope = scope,
            main = player,
            newTail = {
                // 16-bit, so the tempo matching a mix asks of it is heard (float output ignores speed).
                val tail = ExoPlayer.Builder(context, renderersFor(tailDsp, exclusive = false, allowFloat = false))
                    .setMediaSourceFactory(qualitySources)
                    .setAudioAttributes(
                        AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
                        /* handleAudioFocus= */ false,
                    )
                    .build()
                // Silence skipped as the main player skips it: otherwise the song coming in played
                // its quiet intro as a gap the main player wouldn't have, and at the hand-over the
                // two copies, one skipping and one not, drifted apart and a moment was heard twice.
                tail.skipSilenceEnabled = AppSettings.playback.value.skipSilence
                tailDsp.bassGain = 1f
                tailDsp.restGain = 1f
                // Its silence heard as it's decoded, as the main player's is: a blend never fades
                // the outgoing song out over the next one's silent start.
                tailDsp.meter = true
                // Its own audio session, with the loudness gain of the song it carries in: the
                // same gain the main player gives that song, so the level holds at the hand-over.
                val session = androidx.media3.common.util.Util.generateAudioSessionIdV21(context)
                tail.setAudioSessionId(session)
                var enhancer: LoudnessEnhancer? = null
                val level = {
                    val mb = tail.currentMediaItem?.let(::loudnessMbFor)
                    blendLoudness = tail.currentMediaItem?.mediaId?.let { it to (mb ?: 0) }
                    if (mb != null) {
                        val e = enhancer ?: runCatching { LoudnessEnhancer(session) }.getOrNull()?.also { enhancer = it }
                        e?.let { runCatching { it.setTargetGain(mb); it.enabled = true } }
                    } else {
                        enhancer?.let { runCatching { it.enabled = false } }
                    }
                    Unit
                }
                val effects = AppSettings.playback.value.systemEffects && effectSession != C.AUDIO_SESSION_ID_UNSET
                if (effects) sendBroadcast(
                    Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                        .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, session)
                        .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                        .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC),
                )
                Crossfade.Tail(
                    tail,
                    bass = { b, r ->
                        tailDsp.bassGain = b
                        tailDsp.restGain = r
                    },
                    level = level,
                    silentMs = { tailDsp.meterRate.takeIf { it > 0 }?.let { rate -> tailDsp.silentFrames * 1000 / rate } ?: 0L },
                    heardSilentMs = { tailDsp.heardSilentMs },
                ) {
                    tail.release()
                    // The hand-over (if there was one) has applied the song's level by now; a blend
                    // called off leaves nothing behind for the song when it plays later.
                    val carried = blendLoudness
                    scope.launch { delay(LOUDNESS_HAND_OVER_MS); if (blendLoudness === carried) blendLoudness = null }
                    tailDsp.bassGain = 1f
                    tailDsp.restGain = 1f
                    runCatching { enhancer?.release() }

                    if (effects) sendBroadcast(
                        Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
                            .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, session)
                            .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName),
                    )
                }
            },
            sameStream = ::sameStream,
            analysisUri = ::analysisUri,
            analyzer = com.opentune.playback.mix.MixAnalyzer(
                performance = { AppSettings.playback.value.automixPerformance },
                // How each song read for a blend sounds, kept for the queue's choices (see QueueEngine).
                heard = { uri, traits ->
                    videoIdOf(uri)?.takeUnless { Podcasts.isEpisode(it) }?.let { com.opentune.data.reco.SongTraitStore.add(it, traits) }
                },
                reader = { uri, network ->
                    val id = videoIdOf(uri)
                    if (id == null) listOf(direct)
                    else buildList {
                        // The song cache first: what's been played or preloaded is there.
                        for (key in listOfNotNull(cacheKeyOf(uri), uri.toString()).distinct()) {
                            add(
                                androidx.media3.datasource.cache.CacheDataSource.Factory()
                                    .setCache(AudioCache.get(context))
                                    .setCacheKeyFactory { key }
                                    .setUpstreamDataSourceFactory(null),
                            )
                        }
                        // Then the network, into the same cache, YouTube's stream or a FLAC alike: the end
                        // of the song playing (a FLAC is fetched only two minutes ahead, so
                        // its end often isn't in yet when it's read) and the next song's first half minute
                        // (under Data saver only its first 10 s are fetched ahead). The player then plays
                        // those bytes from the cache.
                        if (network && !Podcasts.isEpisode(id)) add(cached)
                    }
                },
            ).also { mixAnalyzer = it },
            mainBass = { b, r ->
                dsp.bassGain = b
                dsp.restGain = r
            },

            // Only a swap under way holds a mix back; a search for a better stream doesn't.
            busy = { swapRamping || swappingTo != null },
            silentMs = { dsp.meterRate.takeIf { it > 0 }?.let { rate -> dsp.silentFrames * 1000 / rate } ?: 0L },
            heardSilentMs = { dsp.heardSilentMs },
            levelled = { a, b -> loudnessMbFor(a) != null && loudnessMbFor(b) != null },
            durationOf = { it.toSong().durationMillis() },
            beforeMix = {
                if (upgradeJob?.isActive == true && !swapRamping && swappingTo == null) {
                    upgradeJob?.cancel()
                    NerdStats.onUpgrade(null)
                }
            },
            held = { castMirror?.active == true },
        ).also { it.start() }
        // Fades on pause, play and skip: only where this app sets the volume itself.
        val fades = TransportFades(
            scope, player,
            canFade = {
                !BitPerfectUsb.active && castMirror?.active != true && crossfade?.blending != true &&
                        !swapRamping && swappingTo == null
            },
            blend = { target, ms, fallback -> crossfade?.blendSkip(target, ms, fallback) == true },
        )
        transportFades = fades
        // A pause or play press reaches the pictures at the
        // press itself, not when the fade finishes moving the
        // raw player.
        fades.onIntentChanged = { publishSongPlaying() }
        // Only a mix listens for the song's silences: with mixing off, nothing measures the sound.
        scope.launch {
            AppSettings.playback.map { it.automix || it.crossfadeSeconds > 0 }.distinctUntilChanged().collect { dsp.meter = it }
        }
        scope.launch { restPictureOffScreen(player, AppOnScreen.shown) }
        // Casting: the device follows this player while one is connected; a Music Assistant
        // speaker takes the queue over instead, and the session shows the speaker (handOff).
        castMirror = CastMirror(context, player, scope)
        localPlayer = player
        scope.launch {
            com.opentune.cast.Cast.session.map { it?.receiver }.distinctUntilChanged().collect { r ->
                if (r is com.opentune.cast.MusicAssistant) {
                    castMirror?.detach(resume = false)
                    handOff(r)
                } else {
                    handBack()
                    if (r != null) castMirror?.attach(r) else castMirror?.detach()
                    player.skipSilenceEnabled = AppSettings.playback.value.skipSilence && castMirror?.active != true
                    describeForCar()
                }
            }
        }
        scope.launch {
            com.opentune.data.addons.AddonStore.revision.collect { revision ->
                // Searched again at once, the misses forgotten, but quietly: not as if asked from the menu.
                // A song already on a verified FLAC from an add-on still allowed is left on it: asking
                // every add-on again moments after they answered only got them rate limiting.
                if (revision > 0 && !playingAllowedLossless()) scheduleUpgrade(force = true, asked = false, quiet = true)
            }
        }
        scope.launch { PlaybackRequests.upgrade.collect { scheduleUpgrade(force = true) } }
        scope.launch { PlaybackRequests.revert.collect { scheduleRevert() } }
        scope.launch { PlaybackRequests.videoMode.collect { (id, on) -> switchVideo(id, on) } }
        // Another video size chosen: the playing video item is built again on it where it
        // stands, with the song's audio on the same rendition (see audioUriFor), the way a
        // stall step-down rebuilds it.
        scope.launch {
            PlaybackRequests.videoQuality.collect { id ->
                val player = mediaSession?.player as? ExoPlayer ?: return@collect
                val item = player.currentMediaItem ?: return@collect
                if (item.mediaId != id) return@collect
                val uri = item.localConfiguration?.uri ?: return@collect
                if (!isVideoUri(uri) && !isVideoOnlyUri(uri)) return@collect
                autoVideoOnly.remove(id)
                val height = videoHeightFor(id)
                if (videoHeightOf(uri) == height) return@collect
                val index = player.currentMediaItemIndex
                val position = player.currentPosition
                val playing = player.playWhenReady
                swappingTo = id
                launch { delay(4_000); if (swappingTo == id) swappingTo = null }
                StreamResolver.clearVideoRefusal(id)
                player.swapStream(index, item.buildUpon().setUri(videoStreamUri(id, height = height)).build())
                if (position > 0) player.seekTo(index, position)
                player.prepare()
                if (playing) player.play()
            }
        }
        scope.launch { guardQuality() }
        scope.launch { guardBuffer() }
        // A stream picked in Search's Add-ons tab that came in after its song had started.
        scope.launch {
            PlaybackRequests.picked.collect { id ->
                val player = mediaSession?.player as? ExoPlayer ?: return@collect
                if (player.currentMediaItem?.mediaId != id) return@collect
                val rendition = ExternalStreams.cached(id)?.takeIf { it.picked } ?: return@collect
                val uri = player.currentMediaItem?.localConfiguration?.uri ?: return@collect
                if (externalStreamKeyOf(selectedUri(uri)) == rendition.key) return@collect
                upgradeJob?.cancel()
                shortStalls.clear()
                swapToUpgrade(player, id, externalStreamUri(id, rendition.key))
            }
        }
        // A higher-quality FLAC from an add-on that answered after the search had picked one:
        // once any switch already under way is done, the song moves onto it the same seamless way.
        scope.launch {
            ExternalStreams.improved.collect { id ->
                val player = mediaSession?.player as? ExoPlayer ?: return@collect
                if (player.currentMediaItem?.mediaId != id) return@collect
                upgradeJob?.join()
                if (player.currentMediaItem?.mediaId != id || id == tooSlowFor || castMirror?.active == true) return@collect
                val better = ExternalStreams.cached(id)?.takeIf { it.lossless && losslessWanted() } ?: return@collect
                val playing = player.currentMediaItem?.localConfiguration?.uri ?: return@collect
                // A better stream answering late never takes a song out of
                // video mode: the user picked the picture over the upgrade.
                if (isVideoUri(playing) || isVideoOnlyUri(playing)) return@collect
                val existing = externalStreamKeyOf(selectedUri(playing))?.let { ExternalStreams.get(id, it) }
                if (existing?.key == better.key) return@collect
                if (existing?.lossless == true && com.opentune.data.addons.AddonResolver.qualityScore(better.bits, better.sampleRate, better.codec) <=
                    com.opentune.data.addons.AddonResolver.qualityScore(existing.bits, existing.sampleRate, existing.codec)) return@collect
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) return@collect
                // Not asked for from the menu: "upgrading" goes once it's done, not left up from the last ask.
                upgradeAsked = false
                if (swapToUpgrade(player, id, externalStreamUri(id, better.key), quiet = true)) updateExternalStats()
            }
        }

        audioManager = getSystemService(AudioManager::class.java)?.also { am ->
            BitPerfectUsb.init(am)
            com.opentune.playback.nativeout.UsbDirect.init(this)
            am.registerAudioDeviceCallback(deviceCallback, null)
            am.registerAudioPlaybackCallback(otherAudioCallback, null)
        }
        com.opentune.playback.nativeout.NativeOutputProvider.onBitPerfectDsp = bitPerfectDspHook
        scope.launch {
            AppSettings.playback.map { it.preferUsbDac }.distinctUntilChanged().collect { applyPreferredDevice() }
        }
        scope.launch {
            AppSettings.playback.map { Triple(it.bitPerfectUsb, it.bitPerfectOutput, it.floatOutput) }.distinctUntilChanged().collect { applyBitPerfect(reopen = true) }
        }
        scope.launch {
            // The direct driver's DAC became usable (Android said yes to it, or it was plugged in):
            // the song playing moves onto it now, instead of staying on Android's mixer until the next.
            var before: com.opentune.playback.nativeout.UsbDirect.Status? = null
            com.opentune.playback.nativeout.UsbDirect.status.collect { now ->
                val rebuild = UsbRoutePolicy.rebuildOnDirectStatus(
                    before, now, com.opentune.playback.nativeout.NativeOutputProvider.mode,
                )
                before = now
                if (rebuild) rebuildOutput(force = true)
            }
        }
        scope.launch {
            // Speed or pitch moved off normal (or back), skip silence turned on or off, a room joined
            // or left: the output is set up again, so the song changes over at once rather than at the next.
            combine(AppSettings.sound, AppSettings.playback, com.opentune.data.together.Together.room) { _, _, _ -> stretching() }
                .distinctUntilChanged().drop(1).collect { rebuildOutput() }
        }
        scope.launch {
            // SponsorBlock turned on, or what it skips changed: for what's playing too, not only the next one.
            AppSettings.playback.map { it.sponsorBlock to it.sponsorBlockCategories }
                .distinctUntilChanged().drop(1).collect { watchSegments(mediaSession?.player?.currentMediaItem) }
        }
        registerReceiver(volumeReceiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), VOLUME_RECEIVER_FLAGS)

        val sessionActivity = PendingIntent.getActivity(
            this,
            0,
            com.opentune.data.AppHooks.openApp(this),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        mediaSession = MediaLibrarySession.Builder(this, FadingSessionPlayer(player, fades, described = { metadata ->
            carQualityOf(player)?.let { CarQuality.note(metadata, it, packageName) } ?: metadata
        }) { mediaSession?.controllerForCurrentRequest != null }, sessionCallback)
            .setSessionActivity(sessionActivity)
            .apply { PlaybackHooks.sessionArtwork?.let { setBitmapLoader(it(this@PlaybackService)) } }
            .build()
        carConnection = CarConnection(this).also { it.type.observeForever(carConnectionObserver) }
        // Another of the person's devices playing (Connect): the notification shows and controls that one.
        scope.launch {
            com.opentune.data.connect.Connect.controlling.collect {
                showRemote(it, sessionActivity)
                refreshButtons()
            }
        }
        // On the watch, controlling another device keeps Connect going with the app closed, so its
        // media controls (tile, wrist raise, headphone buttons) still reach that device.
        if (PlaybackHooks.keepRemote) scope.launch {
            com.opentune.data.connect.Connect.controlling.map { it?.state?.playing == true }.distinctUntilChanged().collect { on ->
                remotePlaying = on
                publishSongPlaying()
                keepConnect(on || keepsLocal())
            }
        }
        // Turned on or off in Your devices while music plays.
        scope.launch {
            com.opentune.data.connect.Connect.keepInBackground.drop(1).collect { keepConnect(keepsLocal() || remotePlaying) }
        }
        // Earlier versions posted the song as a Live Update on its own channel. That's
        // gone; clear the channel so it doesn't linger in the phone's settings.
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            getSystemService(android.app.NotificationManager::class.java)?.run {
                cancel(7_160)
                deleteNotificationChannel("live_update")
            }
        }
        // Likes changed anywhere (the app, the widget) show on the heart at once.
        scope.launch { LibraryStore.liked.collect { refreshButtons() } }
        scope.launch { CarQueue.changes.collect { refreshButtons() } }
        scope.launch {
            combine(
                History.records,
                com.opentune.data.history.ListenedCollections.plays,
                Podcasts.progress,
                com.opentune.data.audiobooks.Audiobooks.progress,
            ) { _, _, _, _ -> Unit }.collectLatest {
                // Stores restore separately on startup and often change together during a transition.
                delay(350)
                val session = mediaSession ?: return@collectLatest
                if (session.getSubscribedControllers(CarLibrary.RECENT).isEmpty()) return@collectLatest
                car.notifyRecents { count ->
                    if (mediaSession !== session || session.getSubscribedControllers(CarLibrary.RECENT).isEmpty()) return@notifyRecents false
                    session.notifyChildrenChanged(CarLibrary.RECENT, count, null)
                    true
                }
            }
        }
        // Kept ready off the main thread for planning the queue (see planQueue) and for a tap on Shuffle.
        scope.launch(Dispatchers.Default) {
            combine(History.records, LibraryStore.liked, AppSettings.playback.map { it.preloadUpcoming }.distinctUntilChanged()) { records, liked, wanted ->
                Triple(records, liked, wanted)
            }.conflate().collect { (records, liked, wanted) ->
                if (wanted) PreloadHistory.of(records, liked) { liked.mapTo(HashSet()) { it.videoId } }
                com.opentune.data.reco.ListenerProfile.current(records, liked)
            }
        }
        scope.launch { skipDisliked(player) }
        scope.launch { dropExplicit(player) }

        restoreQueue(player)
        scope.launch { readdressQueue(player) }
        scope.launch { keepQueueSaved(player) }
        scope.launch { releaseWhenIdle(player) }
    }

    /**
     * Paused for a while, the player is stopped: it stops buffering ahead, lets go of its
     * decoders and connections, and the checks in this service have nothing to do. The queue
     * and the position stay, the session still shows it paused, and Play prepares it again. Left prepared, a paused player kept
     * fetching audio and the app stayed busy in the background for hours after listening.
     */
    private suspend fun releaseWhenIdle(player: ExoPlayer) {
        playWhenReadyFlow(player).collectLatest { wanted ->
            if (wanted) return@collectLatest
            delay(IDLE_RELEASE_MS)
            val state = player.playbackState
            if (!player.playWhenReady && (state == Player.STATE_READY || state == Player.STATE_BUFFERING)) {
                Log.i(TAG, "Paused for ${IDLE_RELEASE_MS / 60_000} minutes; stopping the player until Play")
                upgradeJob?.cancel()
                // While a speaker has the queue, the session shows the speaker and the phone's own waits in phoneShown.
                ((phoneShown ?: mediaSession?.player) as? FadingSessionPlayer)?.rest() ?: player.stop()
            }
        }
    }

    /**
     * A song disliked anywhere (the app, the notification, a car) stops being
     * heard: if it's playing it's skipped, and the copies of it still to come
     * leave the queue. Songs already played stay, so going back still works.
     */
    private suspend fun skipDisliked(player: ExoPlayer) {
        var before: Set<String>? = null
        LibraryStore.disliked.collect { now ->
            val fresh = before?.let { now - it }.orEmpty()
            before = now
            if (fresh.isEmpty()) return@collect
            // A guest's queue mirrors the host's: it asks the host to skip, and changes nothing here.
            if (com.opentune.data.together.Together.room.value?.following == true) {
                if (player.currentMediaItem?.mediaId in fresh) com.opentune.data.together.Together.intercept(com.opentune.data.together.Together.Control.Next)
                return@collect
            }
            val current = player.currentMediaItemIndex
            for (i in player.mediaItemCount - 1 downTo current + 1) {
                if (player.getMediaItemAt(i).mediaId in fresh) player.removeMediaItem(i)
            }
            if (player.currentMediaItem?.mediaId in fresh && !com.opentune.data.together.Together.intercept(com.opentune.data.together.Together.Control.Next)) {
                if (player.hasNextMediaItem()) player.seekToNextMediaItem() else player.pause()
            }
        }
    }

    /**
     * With explicit songs hidden, they leave the queue however they came into it (the car, a
     * widget, another device, the queue from last time), and as they're switched off.
     */
    private suspend fun dropExplicit(player: ExoPlayer) {
        var pending: Job? = null
        player.addListener(object : Player.Listener {
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED || pending?.isActive == true) return
                // After this callback, not inside it: the queue changes under it otherwise.
                pending = scope.launch(Dispatchers.Main) { player.removeExplicit(from = 0) }
            }
        })
        // Also as a guest leaves the room whose queue this was.
        combine(AppSettings.library.map { it.hideExplicit }, com.opentune.data.together.Together.room.map { it?.following == true }) { hide, guest -> hide to guest }
            .distinctUntilChanged().collect {
                player.removeExplicit(from = 0)
                maPlayer?.let { speaker ->
                    speaker.removeExplicit(from = speaker.currentMediaItemIndex + 1)
                    skipExplicit(speaker)
                }
            }
    }

    /**
     * A speaker keeps the songs it has played, and can go back to one or come round to it: an
     * explicit one is skipped as it plays, while those are hidden. Paused on one, it waits for Play.
     */
    private fun skipExplicit(speaker: MusicAssistantPlayer) {
        if (speaker !== maPlayer || !hidesExplicit() || !speaker.playWhenReady || speaker.currentMediaItem?.isExplicit != true) return
        if (speaker.hasNextMediaItem() && (0 until speaker.mediaItemCount).any { !speaker.getMediaItemAt(it).isExplicit }) speaker.seekToNextMediaItem()
        else speaker.pause()
    }

    /** A guest's queue mirrors the host's. */
    private fun hidesExplicit() = AppSettings.library.value.hideExplicit && com.opentune.data.together.Together.room.value?.following != true

    /** Takes the explicit songs from [from] on out of the queue, if they're hidden. */
    private fun Player.removeExplicit(from: Int) {
        if (!hidesExplicit()) return
        var end = mediaItemCount
        while (end > from) {
            var start = end
            while (start > from && getMediaItemAt(start - 1).isExplicit) start--
            if (start < end) removeMediaItems(start, end)
            end = start - 1
        }
    }

    /**
     * Puts back the queue from last time, paused where it was left and not
     * prepared: nothing is fetched until play is pressed.
     */
    private fun restoreQueue(player: ExoPlayer) {
        if (player.mediaItemCount > 0) return
        val saved = QueueStore.load() ?: return
        // A station's address comes from the ones kept on the phone, read after the opening otherwise.
        if (saved.songs.any { Radio.isRadio(it.videoId) }) Radio.ensure(this)
        val items = saved.songs.mapIndexed { i, ref ->
            ref.toSong().copy(queueTier = saved.tiers?.getOrNull(i) ?: QueueTier.CONTEXT, queueSource = saved.source).toMediaItem()
                .let { item -> placeAfterRestart(saved, i)?.let(item::atListPosition) ?: item }
        }
        // A saved queue with no songs in it has no index to start at.
        if (items.isEmpty()) return
        player.setMediaItems(items, saved.index.coerceIn(items.indices), saved.positionMs.coerceAtLeast(0))
        restoredEpisode = items[saved.index.coerceIn(items.indices)].mediaId
        if (saved.shuffle && saved.mixed) CarQueue.restored(items, player.currentMediaItemIndex, saved.order)
        else player.shuffleModeEnabled = saved.shuffle
        player.repeatMode = saved.repeat
    }

    /**
     * The queue is put back before the downloads and Telegram's songs have been read: a downloaded
     * song would stream, and a Telegram one had no address and failed. Once they're in, those songs
     * get the address they should have had.
     */
    private suspend fun readdressQueue(player: ExoPlayer) {
        val read = kotlinx.coroutines.CompletableDeferred<Unit>()
        com.opentune.data.OpeningGate.afterOpening { com.opentune.data.Core.afterStartup { read.complete(Unit) } }
        read.await()
        // Telegram reads its songs a moment later still.
        repeat(READDRESS_TRIES) {
            if (!readdress(player)) return
            delay(1_000)
        }
    }

    /** Whether a song is still without an address. */
    private fun readdress(player: ExoPlayer): Boolean {
        var missing = false
        for (index in 0 until player.mediaItemCount) {
            val item = player.getMediaItemAt(index)
            val uri = item.localConfiguration?.uri ?: continue
            val fresh = newAddress(item.mediaId, uri)
            if (fresh == Uri.EMPTY) { missing = true; continue }
            if (fresh == null) continue
            val next = item.buildUpon().setUri(fresh).build()
            if (index != player.currentMediaItemIndex) { player.replaceMediaItem(index, next); continue }
            // The song itself only while it hasn't started: one playing is left as it is.
            if (player.playbackState != Player.STATE_IDLE) continue
            val position = player.currentPosition
            markSwap(item.mediaId)
            player.swapStream(index, next)
            player.seekTo(index, position)
            if (player.playWhenReady) player.prepare()
        }
        return missing
    }

    /**
     * With the whole queue on repeat, songs queued by hand play once: when a
     * song of the list comes round, the ones already played leave.
     */
    private fun dropPlayedHandQueued() {
        val player = mediaSession?.player ?: return
        if (player.repeatMode != Player.REPEAT_MODE_ALL || player.shuffleModeEnabled) return
        val tiers = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).queueTier }
        val played = QueueTimeline.playedUser(tiers, player.currentMediaItemIndex).filter { player.getMediaItemAt(it) !in skippedOnSpeaker }
        QueueTimeline.runs(played).forEach { player.removeMediaItems(it.first, it.last + 1) }
    }

    /**
     * Saves the queue a few seconds after it changes, and the place of a song playing on once a
     * minute (see [QueueStore.due]); the service saves it once more when it closes.
     */
    private suspend fun keepQueueSaved(player: ExoPlayer) {
        var last: QueueStore.Saved? = null
        var touched = true
        var savedAt = 0L
        val watch = object : Player.Listener {
            override fun onEvents(p: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                        Player.EVENT_IS_PLAYING_CHANGED, Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                    )
                ) touched = true
            }
        }
        player.addListener(watch)
        // With no song to move, the player says nothing of it.
        val shuffles = scope.launch { CarQueue.changes.collect { touched = true } }
        try {
            while (true) {
                delay(QUEUE_SAVE_MS)
                if (!QueueStore.due(touched, player.isPlaying, SystemClock.elapsedRealtime() - savedAt)) continue
                touched = false
                savedAt = SystemClock.elapsedRealtime()
                if (player.mediaItemCount == 0) {
                    // The player was emptied — dismissed, or the queue cleared:
                    // forget the saved queue, or the next start brings it back.
                    if (last != null) {
                        last = null
                        withContext(Dispatchers.IO) { QueueStore.clear() }
                    }
                    continue
                }
                val saved = savedQueue(player)
                if (saved == last) continue
                last = saved
                withContext(Dispatchers.IO) { QueueStore.save(saved) }
            }
        } finally {
            shuffles.cancel()
            player.removeListener(watch)
        }
    }

    /** The queue as [QueueStore] keeps it: the songs, each one's part of the queue, the place, shuffle and repeat. */
    private fun savedQueue(player: Player): QueueStore.Saved {
        // Only the songs that will be kept are read: this runs on the main thread after every song.
        val kept = QueueStore.window(player.mediaItemCount, player.currentMediaItemIndex)
        val items = kept.map { player.getMediaItemAt(it) }
        val index = player.currentMediaItemIndex - kept.first
        val tiers = items.map { it.queueTier }
        return QueueStore.Saved(
            items.map { SongRef.of(it.toSong()) }, index, player.currentPosition,
            source = items.getOrNull(index)?.queueSource ?: items.firstNotNullOfOrNull { it.queueSource },
            tiers = tiers.takeIf { t -> t.any { it != QueueTier.CONTEXT } },
            shuffle = player.shuffleModeEnabled || CarQueue.shuffling(player),
            mixed = !player.shuffleModeEnabled && CarQueue.shuffling(player),
            order = CarQueue.order()?.let { ids -> if (items.size == player.mediaItemCount) ids else items.mapTo(HashSet()) { it.mediaId }.let { here -> ids.filter { it in here } } },
            places = items.map { it.albumSpot.run { trackNumber?.takeIf { n -> n > 0 } ?: listPosition } }.takeIf { p -> p.any { it != null } },
            repeat = player.repeatMode,
        )
    }

    /**
     * Pauses at the time the sleep timer names, or at the end of the current
     * track (ExoPlayer's own pause-at-end, so it lands on the boundary).
     */
    private suspend fun runSleepTimer(player: ExoPlayer) {
        SleepTimer.state.collectLatest { state ->
            player.pauseAtEndOfMediaItems = state is SleepTimer.State.EndOfTrack
            try {
                when (state) {
                    is SleepTimer.State.At -> {
                        // Winding down: the volume eases away over the last few minutes.
                        val fadeMs = SleepTimer.fadeMsFor(state.endsAtMs - state.startedAtMs)
                        while (true) {
                            val left = state.endsAtMs - System.currentTimeMillis()
                            if (left <= 0) break
                            if (AppSettings.playback.value.sleepWindDown && left < fadeMs) {
                                val f = 1f - left.toFloat() / fadeMs
                                com.opentune.playback.dsp.DspAudioProcessor.masterGain = SleepTimer.gainAt(f)
                                SleepTimer.setWindDown(f)
                                delay(200)
                            } else {
                                // Wind-down turned off partway through the fade: the volume comes back.
                                if (com.opentune.playback.dsp.DspAudioProcessor.masterGain != 1f) {
                                    com.opentune.playback.dsp.DspAudioProcessor.masterGain = 1f
                                    SleepTimer.setWindDown(0f)
                                }
                                delay(minOf(left - fadeMs, 1_000L).coerceAtLeast(50))
                            }
                        }
                        // Handed to a speaker, the music is there; the phone's own player is only waiting.
                        maPlayer?.pause()
                        player.pause()
                        SleepTimer.cancel()
                    }
                    SleepTimer.State.EndOfTrack -> {
                        while (true) {
                            val speaker = maPlayer
                            if (speaker != null) {
                                if (pauseAfterSong(speaker) { maPlayer === speaker }) break else continue
                            }
                            // The last seconds of the song fade out, then pauseAtEndOfMediaItems pauses.
                            val stopped = scope.launch { playWhenReadyFlow(player).first { !it } }
                            // A timer turned off or changed first takes its watch on the player with it.
                            try {
                                while (stopped.isActive) {
                                    val left = player.duration - player.currentPosition
                                    if (AppSettings.playback.value.sleepWindDown && player.duration > 0 && left in 0 until END_FADE_MS) {
                                        val f = 1f - left.toFloat() / END_FADE_MS
                                        com.opentune.playback.dsp.DspAudioProcessor.masterGain = SleepTimer.gainAt(f)
                                        SleepTimer.setWindDown(f)
                                    } else if (com.opentune.playback.dsp.DspAudioProcessor.masterGain != 1f) {
                                        // Out of the last seconds again (a skip to the next song, a seek back, wind-down
                                        // turned off): full volume. The fade held where it was, and the song skipped to
                                        // played through as quietly as the last one had got.
                                        com.opentune.playback.dsp.DspAudioProcessor.masterGain = 1f
                                        SleepTimer.setWindDown(0f)
                                    }
                                    delay(200)
                                }
                            } finally {
                                stopped.cancel()
                            }
                            // Paused only because a speaker took the queue: the timer goes with it.
                            if (maPlayer == null) break
                        }
                        SleepTimer.cancel()
                    }
                    SleepTimer.State.Off -> Unit
                }
            } finally {
                com.opentune.playback.dsp.DspAudioProcessor.masterGain = 1f
                SleepTimer.setWindDown(0f)
            }
        }
    }

    /** Emits playWhenReady, now and on every change. */
    private fun playWhenReadyFlow(player: Player) = callbackFlow {
        trySend(player.playWhenReady)
        val l = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { trySend(playWhenReady) }
        }
        player.addListener(l)
        awaitClose { player.removeListener(l) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        mediaSession

    /**
     * A second session, only while another of the person's devices plays
     * (Connect): the notification, the lock screen and headphone buttons show
     * and control that device through it. The app keeps talking to [mediaSession].
     */
    private var remoteSession: MediaSession? = null
    private var remotePlayer: ConnectRemotePlayer? = null

    /** A remote session's removal waiting for this phone's own player to start; see [showRemote]. */
    private var remoteLeaving: kotlinx.coroutines.Job? = null

    private fun showRemote(device: com.opentune.data.connect.Device?, sessionActivity: PendingIntent) {
        remoteLeaving?.cancel()
        remoteLeaving = null
        if (device == null) {
            if (remoteSession == null) return
            // Playback handed to this phone: its own song takes the notification while the
            // other device's still holds the service in the foreground. Removed first, the
            // service left the foreground, and from the background Android won't let it back,
            // so the phone played with no notification until the app was opened. The hand-over
            // and the phone's own start come in either order, so the other device's session
            // waits a moment for the phone's player to be meant to play.
            remoteLeaving = scope.launch {
                val started = kotlinx.coroutines.withTimeoutOrNull(HAND_OVER_WAIT_MS) {
                    while (mediaSession?.player?.let { it.playWhenReady && it.mediaItemCount > 0 } != true) kotlinx.coroutines.delay(100)
                    true
                } == true
                dropRemote(started)
            }
            return
        }
        val player = remotePlayer ?: ConnectRemotePlayer().also { remotePlayer = it }
        player.device = device
        val session = remoteSession
        if (session == null) {
            val buttons = remoteButtons(device)
            remoteSession = MediaSession.Builder(this, player)
                .setId("connect")
                .apply { PlaybackHooks.sessionArtwork?.let { setBitmapLoader(it(this@PlaybackService)) } }
                .setSessionActivity(sessionActivity)
                .setCallback(remoteCallback)
                .setMediaButtonPreferences(buttons)
                .build()
                .also {
                    lastRemoteButtons = it to buttons
                    addSession(it)
                }
        } else {
            refreshRemoteButtons(session)
        }
    }

    private fun remoteButtons(device: com.opentune.data.connect.Device?): List<CommandButton> {
        val state = device?.state
        val liked = state?.track?.id?.let(LibraryStore::isLiked) == true
        val repeat = when (state?.repeat) {
            "all" -> Player.REPEAT_MODE_ALL
            "one" -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        return mediaButtons(liked, state?.shuffle == true, repeat)
    }

    private val remoteCallback = object : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon()
                .add(LIKE_COMMAND)
                .add(SHUFFLE_COMMAND)
                .add(REPEAT_COMMAND)
                .build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(commands)
                .setMediaButtonPreferences(remoteButtons(remotePlayer?.device))
                .build()
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            val device = remotePlayer?.device
            when (customCommand.customAction) {
                ACTION_LIKE -> device?.state?.track?.let { t ->
                    LibraryStore.setLiked(t.toSong(), !LibraryStore.isLiked(t.id))
                }
                ACTION_SHUFFLE -> com.opentune.data.connect.Connect.toggleShuffle()
                ACTION_REPEAT -> com.opentune.data.connect.Connect.cycleRepeat()
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            refreshRemoteButtons(session)
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }
    }

    /** The other device's session goes; [handOver] when this phone's own song is meant to play. */
    private fun dropRemote(handOver: Boolean) {
        val session = remoteSession ?: return
        val local = mediaSession
        remoteSession = null
        lastRemoteButtons = null
        // Into the foreground on the phone's own song while the other session still holds it there.
        if (handOver && local != null) super.onUpdateNotification(local, true)
        removeSession(session)
        session.release()
        remotePlayer?.release()
        remotePlayer = null
        // The phone's own song back in the notification.
        local?.let { onUpdateNotification(it, handOver) }
    }

    /** While another device plays, the phone's own paused song doesn't take the notification back. */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (remoteSession != null && session === mediaSession && !startInForegroundRequired) return
        super.onUpdateNotification(session, startInForegroundRequired)
        // The stand-in (see PlayingHereNotice) goes once the real notification is up in the
        // foreground, or once there's nothing playing for it to stand in for.
        val foreground = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && foregroundServiceType != 0
        if (foreground || !session.player.playWhenReady) PlayingHereNotice.cancel(this)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        val player = mediaSession?.player ?: return
        if (AppSettings.playback.value.stopOnTaskRemoved) {
            player.pause()
            player.stop()
            // The Discord session closes here, while the process is certainly
            // alive: a swipe from recents can kill it without onDestroy ever
            // running, and a socket left to die on its own keeps the card up
            // until Discord's heartbeat gives up on it, a minute or more.
            com.opentune.data.discord.DiscordRpc.closeSession()
            stopSelf()
            return
        }
        if (!player.playWhenReady || player.mediaItemCount == 0) {
            com.opentune.data.discord.DiscordRpc.closeSession()
            stopSelf()
        }
    }

    /**
     * Connect with the app closed: while music plays, the service holds a
     * player of its own for it, so the person's other devices still see and
     * control this phone. Let go a while after it stops, so the service can
     * go too.
     */
    private var connectPlayer: PlayerConnection? = null
    private var connectLetGo: kotlinx.coroutines.Job? = null

    private var connectShared = false
    /** This device's own player sounding, and the device it controls playing (see [PlaybackHooks.keepRemote]). */
    private var localPlaying = false
    private var remotePlaying = false

    /**
     * Whether music playing here keeps Connect going with the app closed: always on the watch
     * ([PlaybackHooks.keepRemote]), on a phone only once the person turned it on
     * ([com.opentune.data.connect.Connect.keepInBackground]).
     */
    private fun keepsLocal(): Boolean =
        localPlaying && (PlaybackHooks.keepRemote || com.opentune.data.connect.Connect.keepInBackground.value)

    /**
     * Tells the effect pictures what the song is doing: sounding,
     * loaded and paused, or nothing loaded at all. They settle
     * and stand on pause and resume from the pose reached, so
     * this is published on every change that can move it.
     */
    private fun publishSongPlaying() {
        val p = mediaSession?.player
        SongFirst.playing = p is ExoPlayer && p.playWhenReady && (p.playbackState == Player.STATE_BUFFERING || p.playbackState == Player.STATE_READY)
        SongFirst.waiting(p is ExoPlayer && p.playWhenReady && p.playbackState == Player.STATE_BUFFERING &&
            p.currentMediaItem?.localConfiguration?.uri?.scheme != "file")
        PlaybackRequests.publishSongPlaying(
            when {
                remotePlaying -> true
                p == null || p.currentMediaItem == null -> null
                // Pause is intent, certain at the press: the
                // session already shows it while the fade is
                // still letting the song down. Play is the
                // opposite — a press on a weak connection may
                // only be buffering, so sounding is claimed
                // only when the player really sounds, and
                // buffering stands held until it does.
                !p.playWhenReady -> false
                else -> p.isPlaying
            },
        )
    }

    private fun keepConnect(playing: Boolean) {
        if (playing) {
            connectLetGo?.cancel()
            connectLetGo = null
            if (connectPlayer != null) return
            // The watch shares the one connection its screens, tile and complication use: one is plenty there.
            val shared = PlaybackHooks.sharedPlayer?.invoke(this)
            val p = (shared ?: PlayerConnection(this)).also { connectPlayer = it; connectShared = shared != null }
            scope.launch {
                if (shared == null) p.connect() else p.connected.first { it }
                if (connectPlayer === p) com.opentune.data.connect.Connect.keepWith(p)
            }
        } else if (connectPlayer != null && connectLetGo == null) {
            connectLetGo = scope.launch {
                kotlinx.coroutines.delay(CONNECT_KEEP_MS)
                releaseConnect()
            }
        }
    }

    /** Works the shuffle buttons of the car and the notification; never connected, only for what it does to a queue. */
    private val shuffler = lazy { PlayerConnection(this) }

    private fun releaseConnect() {
        connectLetGo?.cancel()
        connectLetGo = null
        val p = connectPlayer ?: return
        connectPlayer = null
        com.opentune.data.connect.Connect.keepWith(null)
        if (!connectShared) p.disconnect()
    }

    override fun onDestroy() {
        carConnection?.type?.removeObserver(carConnectionObserver)
        carConnection = null
        if (shuffler.isInitialized()) shuffler.value.disconnect()
        if (com.opentune.playback.nativeout.NativeOutputProvider.onBitPerfectDsp === bitPerfectDspHook) {
            com.opentune.playback.nativeout.NativeOutputProvider.onBitPerfectDsp = null
        }
        SongFirst.waiting(false)
        SongFirst.playing = false
        handBack(resume = false)
        // The card comes down with the service, and the session closes with it,
        // now: a socket left to die on its own keeps the card up until Discord's
        // heartbeat gives up on it, the best part of a minute.
        com.opentune.data.discord.DiscordRpc.closeSession()
        PreloadPlanner.detach(preloadHost)
        PlayingHereNotice.cancel(this)
        releaseConnect()
        ExternalStreams.playing(null, null)
        // A stream being measured keeps what was heard of it, written now; nothing names a play after.
        (mediaSession?.player as? ExoPlayer)?.removeAnalyticsListener(periodWatch)
        StreamLoudness.stop()
        // As the queue is saved while it plays, with shuffle, repeat and the songs queued by hand:
        // saved bare here, the last save before the app closed lost them all.
        (mediaSession?.player as? ExoPlayer)?.takeIf { it.mediaItemCount > 0 }?.let { p -> QueueStore.save(savedQueue(p)) }
        com.opentune.data.AppHooks.onPlayerStopped(this)
        transportFades?.release()
        transportFades = null
        crossfade?.release()
        crossfade = null
        castMirror?.detach(resume = false)
        castMirror = null
        closeEffectSession()
        finishListen()
        // The listen just finished, and anything else not yet saved, before the process goes.
        com.opentune.data.Core.flush()
        loudnessEnhancer?.release()
        loudnessEnhancer = null
        audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        audioManager?.unregisterAudioPlaybackCallback(otherAudioCallback)
        resumeCheck?.cancel()
        runCatching { unregisterReceiver(volumeReceiver) }
        networkCallback?.let { cb -> runCatching { getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        networkCallback = null
        BitPerfectUsb.setWanted(false)
        scope.cancel()
        startupSelections.clear()
        soundEffects = null
        remoteSession?.release()
        remoteSession = null
        lastRemoteButtons = null
        remotePlayer?.release()
        remotePlayer = null
        PlaybackRequests.heardPosition = null
        PlaybackRequests.playing = null
        PlaybackRequests.publishSongPlaying(null)
        mediaSession?.run {
            player.removeListener(playerListener)
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    /**
     * The session's callback, for the app's own controller and for media
     * browsers like Android Auto.
     *
     * Items that arrive from a controller may have lost their URI on the way
     * (Media3 only carries it across a binder in some cases), so it's rebuilt
     * from the media id, which always survives. A browser's items carry the
     * list they were shown in; [CarLibrary.resolve] queues that list.
     */
    private val sessionCallback = object : MediaLibrarySession.Callback {
        /**
         * While another of the person's devices plays (Connect), the buttons
         * on headphones, a car or a watch act there, whichever session the
         * system sends them to.
         */
        override fun onMediaButtonEvent(session: MediaSession, controllerInfo: MediaSession.ControllerInfo, intent: Intent): Boolean {
            if (com.opentune.data.connect.Connect.controlling.value == null) return false
            val key = if (android.os.Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT, android.view.KeyEvent::class.java)
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
            } ?: return false
            val act: (() -> Unit) = when (key.keyCode) {
                android.view.KeyEvent.KEYCODE_HEADSETHOOK, android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { { com.opentune.data.connect.Connect.togglePlayPause() } }
                android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> { { if (com.opentune.data.connect.Connect.controlling.value?.state?.meant != true) com.opentune.data.connect.Connect.togglePlayPause() } }
                android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { { if (com.opentune.data.connect.Connect.controlling.value?.state?.meant == true) com.opentune.data.connect.Connect.togglePlayPause() } }
                android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> { { com.opentune.data.connect.Connect.skipNext() } }
                android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { { com.opentune.data.connect.Connect.skipPrevious() } }
                else -> return false
            }
            // Down acts once; up (and held repeats) are taken quietly.
            if (key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0) act()
            return true
        }

        /** The same for transport commands from other apps (Bluetooth, Android Auto); the app's own go through Connect already. */
        override fun onPlayerCommandRequest(session: MediaSession, controller: MediaSession.ControllerInfo, playerCommand: Int): Int {
            val remote = com.opentune.data.connect.Connect.controlling.value
            if (remote == null || controller.packageName == packageName) return SessionResult.RESULT_SUCCESS
            when (playerCommand) {
                Player.COMMAND_PLAY_PAUSE -> com.opentune.data.connect.Connect.togglePlayPause()
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM -> com.opentune.data.connect.Connect.skipNext()
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM -> com.opentune.data.connect.Connect.skipPrevious()
                else -> return SessionResult.RESULT_SUCCESS
            }
            return SessionError.INFO_CANCELLED
        }

        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val carControls = hasCarControls(session, controller)
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session)
                .setAvailableSessionCommands(sessionCommands(carControls))
                .setMediaButtonPreferences(mediaButtons(carControls))
                .build()
        }

        override fun onPostConnect(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (isCarController(session, controller)) refreshButtons()
        }

        override fun onDisconnected(session: MediaSession, controller: MediaSession.ControllerInfo) {
            if (isCarController(session, controller)) refreshButtons(excluding = controller)
        }

        override fun onCustomCommand(
            session: MediaSession,
            controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand,
            args: Bundle,
        ): ListenableFuture<SessionResult> {
            val player = session.player
            when (customCommand.customAction) {
                ACTION_LIKE -> player.currentMediaItem?.toSong()?.let { song ->
                    LibraryStore.setLiked(song, !LibraryStore.isLiked(song.videoId))
                }
                // A speaker has a shuffle of its own, one command rather than its whole queue sent again.
                ACTION_SHUFFLE -> if (player is MusicAssistantPlayer) player.shuffleModeEnabled = !player.shuffleModeEnabled
                    else shuffler.value.toggleShuffle(player)
                CarSeekControls.REPEAT, CarSeekControls.RADIO -> {
                    if (!hasCarControls(session, controller) || player !is ExoPlayer ||
                        com.opentune.data.connect.Connect.controlling.value != null
                    ) return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                    if (customCommand.customAction == CarSeekControls.REPEAT) {
                        player.repeatMode = nextRepeatMode(player.repeatMode)
                    } else {
                        val current = player.currentMediaItem
                        if (current == null || !CarSeekControls.canStartRadio(current)) {
                            return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                        }
                        val song = current.toSong()
                        player.startSingleSong(song, com.opentune.i18n.Tr.f("{0} radio", song.title))
                    }
                }
                CarSeekControls.BACK, CarSeekControls.FORWARD -> {
                    if (!hasCarControls(session, controller) || !canSeekSpokenAudio(player)) {
                        return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
                    }
                    player.seekTo(CarSeekControls.position(
                        player.currentPosition,
                        player.duration,
                        forward = customCommand.customAction == CarSeekControls.FORWARD,
                    ))
                }
                ACTION_REPEAT -> player.repeatMode = nextRepeatMode(player.repeatMode)
                else -> return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
            }
            refreshButtons()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /**
         * "Resume" from the system's media controls or a Bluetooth play button
         * when the app isn't running: the queue saved last time, where it was.
         */
        override fun onPlaybackResumption(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            car.resumeQueue() ?: throw UnsupportedOperationException("Nothing to resume")
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
        ): ListenableFuture<MutableList<MediaItem>> = scope.future {
            withContext(Dispatchers.IO) { mediaItems.flatMap {
                // The car's Shuffle row stands for its whole list.
                if (it.mediaId.startsWith(CarLibrary.SHUFFLE)) car.resolve(listOf(it), 0, 0L).mediaItems.mapIndexed { i, song -> song.atListPosition(i) }.shuffled() else listOf(car.toQueueItem(it))
            }.toMutableList() }
        }

        override fun onSetMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: MutableList<MediaItem>,
            startIndex: Int,
            startPositionMs: Long,
        ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> = scope.future {
            val player = mediaSession.player
            val current = if (player is FadingSessionPlayer || player is MusicAssistantPlayer) player.currentMediaItem else null
            val queue = withContext(Dispatchers.IO) {
                car.resolve(mediaItems, startIndex, startPositionMs, currentItem = current)
            }
            val asked = mediaItems.singleOrNull()?.mediaId
            // The app has put its own queue in order already, and one resumed goes on as it was.
            if (controller.packageName == packageName || asked == CarLibrary.RESUME_QUEUE) queue
            else CarQueue.start(player, queue, shuffleAll = asked?.startsWith(CarLibrary.SHUFFLE) == true)
        }

        override fun onGetLibraryRoot(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<MediaItem>> {
            // A car system that shows fewer than four tabs says so here; the root's children are trimmed to it.
            car.rootRequested(browser, params?.extras)
            // Media3's legacy browser registers before this callback and skips onPostConnect.
            if (browser.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION &&
                isCarController(session, browser)
            ) refreshButtons()
            return Futures.immediateFuture(
                LibraryResult.ofItem(car.root(), LibraryParams.Builder().setExtras(car.rootExtras()).build()),
            )
        }

        override fun onGetItem(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            mediaId: String,
        ): ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
            car.item(mediaId)?.let { LibraryResult.ofItem(it, null) } ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE),
        )

        override fun onGetChildren(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            parentId: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            try {
                val rows = withContext(Dispatchers.IO) { car.children(parentId, browser) }
                LibraryResult.ofItemList(rows.page(page, pageSize), params)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't list $parentId for ${browser.packageName}", e)
                LibraryResult.ofError(SessionError.ERROR_IO)
            }
        }

        override fun onSearch(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<Void>> = scope.future {
            val count = runCatching { car.search(query, browser).also { searchResults[query] = it }.size }
                .onFailure { Log.w(TAG, "Search failed for ${browser.packageName}", it) }
                .getOrDefault(0)
            session.notifySearchResultChanged(browser, query, count, params)
            LibraryResult.ofVoid()
        }

        override fun onGetSearchResult(
            session: MediaLibrarySession,
            browser: MediaSession.ControllerInfo,
            query: String,
            page: Int,
            pageSize: Int,
            params: LibraryParams?,
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = scope.future {
            val items = searchResults[query] ?: runCatching { car.search(query, browser) }.getOrDefault(emptyList())
            LibraryResult.ofItemList(items.page(page, pageSize), params)
        }
    }

    private fun isCarController(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
        session.isAutoCompanionController(controller) || session.isAutomotiveController(controller)

    private fun isConnectedCar(session: MediaSession, controller: MediaSession.ControllerInfo): Boolean =
        when (carConnectionType) {
            CarConnection.CONNECTION_TYPE_PROJECTION -> session.isAutoCompanionController(controller)
            CarConnection.CONNECTION_TYPE_NATIVE -> session.isAutomotiveController(controller)
            else -> false
        }

    // Legacy browser entries can outlive the head-unit connection in Media3 1.11.
    private fun hasLegacyCar(session: MediaSession, excluding: MediaSession.ControllerInfo? = null): Boolean =
        carConnectionType != CarConnection.CONNECTION_TYPE_NOT_CONNECTED && session.connectedControllers.any {
            it != excluding && it.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION &&
                isConnectedCar(session, it)
        }

    // Legacy Android Auto reads the shared platform session through Media3's notification
    // controller. Modern controllers can have their own buttons.
    private fun hasCarControls(
        session: MediaSession,
        controller: MediaSession.ControllerInfo,
        legacyCar: Boolean = hasLegacyCar(session),
    ): Boolean = isConnectedCar(session, controller) || (legacyCar &&
        (session.isMediaNotificationController(controller) ||
            controller.controllerVersion == MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION))

    private fun canSeekSpokenAudio(player: Player): Boolean = player is ExoPlayer &&
        com.opentune.data.connect.Connect.controlling.value == null &&
        player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) &&
        CarSeekControls.isSpokenAudio(player.currentMediaItem)

    private fun sessionCommands(carControls: Boolean): SessionCommands =
        MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon()
            .add(LIKE_COMMAND)
            .add(SHUFFLE_COMMAND)
            .add(REPEAT_COMMAND)
            .apply {
                if (carControls) add(CarSeekControls.back).add(CarSeekControls.forward)
                    .add(CarSeekControls.repeat).add(CarSeekControls.radio)
            }
            .build()

    private fun mediaButtons(carControls: Boolean): List<CommandButton> {
        val player = mediaSession?.player
        val liked = player?.currentMediaItem?.mediaId?.let(LibraryStore::isLiked) == true
        val shuffle = player != null && (player.shuffleModeEnabled || (player !is MusicAssistantPlayer && CarQueue.shuffling(player)))
        if (!carControls || player !is ExoPlayer || com.opentune.data.connect.Connect.controlling.value != null) {
            return mediaButtons(liked, shuffle, player?.repeatMode ?: Player.REPEAT_MODE_OFF)
        }
        // The car has its own place for repeat, whatever the notification shows.
        val (likeButton, shuffleButton) = mediaButtons(liked, shuffle, player.repeatMode, NotificationControls.LIKE_SHUFFLE)
        return CarSeekControls.layout(player.currentMediaItem, canSeekSpokenAudio(player), player.repeatMode,
            likeButton, shuffleButton)
    }

    internal fun mediaButtons(
        liked: Boolean,
        shuffle: Boolean,
        repeat: Int,
        controls: NotificationControls = AppSettings.playback.value.notificationControls,
    ): List<CommandButton> {
        fun button(icon: Int, label: String, command: SessionCommand) = CommandButton.Builder(icon)
            .setDisplayName(com.opentune.i18n.Tr.t(label))
            .setSessionCommand(command)
            .setSlots(CommandButton.SLOT_OVERFLOW)
            .build()

        return buildList {
            if (controls != NotificationControls.SHUFFLE_REPEAT) add(button(
                if (liked) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED,
                if (liked) "Remove from Liked" else "Like", LIKE_COMMAND,
            ))
            if (controls != NotificationControls.LIKE_REPEAT) add(button(
                if (shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF,
                if (shuffle) "Shuffle off" else "Shuffle on", SHUFFLE_COMMAND,
            ))
            if (controls != NotificationControls.LIKE_SHUFFLE) add(when (repeat) {
                Player.REPEAT_MODE_ALL -> button(CommandButton.ICON_REPEAT_ALL, "Repeat this song", REPEAT_COMMAND)
                Player.REPEAT_MODE_ONE -> button(CommandButton.ICON_REPEAT_ONE, "Turn repeat off", REPEAT_COMMAND)
                else -> button(CommandButton.ICON_REPEAT_OFF, "Repeat all", REPEAT_COMMAND)
            })
        }
    }

    /**
     * Gives the queue to the Music Assistant speaker [r], which keeps it from then on: the phone's
     * songs if it's playing (or the speaker has nothing of its own), held until played if it's
     * paused, or else the speaker's own (joining what it plays). The phone's player stops, and the
     * session's player shows the speaker, so the app, the notification and the volume keys drive it.
     */
    private fun handOff(r: com.opentune.cast.MusicAssistant) {
        val local = localPlayer ?: return
        val session = mediaSession ?: return
        handBack(resume = false)
        val speaker = MusicAssistantPlayer(r, scope) { item, lookUpNow -> com.opentune.cast.Cast.mediaFor(this, item, r, lookUpNow) }
        val songs = (0 until local.mediaItemCount).map(local::getMediaItemAt)
        // Playing, not just paused: a queue left paused on the speaker (yesterday's, say) is no reason to drop the phone's.
        val speakerBusy = r.queue.value.playing && r.items.value.isNotEmpty()
        when {
            songs.isEmpty() -> Unit
            local.playWhenReady -> speaker.handOff(songs, local.currentMediaItemIndex, local.currentPosition)
            speakerBusy -> Log.i(TAG, "${r.name} is playing already; joining its queue")
            else -> speaker.stage(songs, local.currentMediaItemIndex, local.currentPosition)
        }
        local.pause()
        maPlayer = speaker
        speaker.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_PLAY_WHEN_READY_CHANGED)) scope.launch(Dispatchers.Main) { skipExplicit(speaker) }
            }
        })
        phoneShown = session.player
        session.player = speaker
        refreshButtons()
        // Switched off, taken out of Music Assistant, or its token refused: the cast ends, and the phone
        // takes the queue back, paused, as from any device that drops out (see CastMirror): one out of
        // reach may still be playing, so the phone doesn't start up out loud over it.
        maGone = scope.launch {
            r.status.first { it.state == com.opentune.cast.RemoteState.GONE }
            Log.w(TAG, "${r.name} went away while casting; the phone stays paused")
            maGone = null
            handBack(resume = false)
            com.opentune.cast.Cast.lost(r)
        }
    }

    /**
     * Takes the queue back from the Music Assistant speaker: the phone goes to the speaker's song
     * and place, keeping edits to the songs handed over, and plays on if
     * the speaker was playing and [resume].
     */
    private fun handBack(resume: Boolean = true) {
        maGone?.cancel()
        maGone = null
        val speaker = maPlayer ?: return
        maPlayer = null
        val local = localPlayer
        val playing = speaker.playWhenReady
        val current = speaker.currentMediaItem
        val returned = speaker.queueForPhone()
        // Set when the speaker isn't on one of the phone's songs: the phone waits, paused, at its own place.
        val waits = returned?.placeMs
        val position = waits ?: speaker.currentPosition
        val at = speaker.currentMediaItemIndex
        val songs = returned?.items ?: (0 until speaker.mediaItemCount).map(speaker::getMediaItemAt)
        mediaSession?.player = phoneShown ?: local ?: speaker
        phoneShown = null
        speaker.release()
        refreshButtons()
        // Only a song the phone can play itself; one from another of the speaker's services can't.
        if (local == null || (waits == null && current?.localConfiguration == null)) return
        val phone = (0 until local.mediaItemCount).map(local::getMediaItemAt)
        if (returned != null) {
            // Items count as equal whatever their extras hold: the part of the queue they're in is there.
            val unchanged = phone == returned.items && phone.indices.all {
                phone[it].queueTier == returned.items[it].queueTier && phone[it].toSong().queueSource == returned.items[it].toSong().queueSource
            }
            if (unchanged) {
                // A speaker that never got going has no place to give: the phone's own stands.
                if (position > 0 || returned.index != local.currentMediaItemIndex) local.seekTo(returned.index, position)
            } else local.setMediaItems(returned.items, returned.index, position)
        } else {
            // Joining an existing speaker should keep a matching local file and its queue.
            val here = phone.indices.filter { phone[it].mediaId == current?.mediaId }
                .minByOrNull { kotlin.math.abs(it - local.currentMediaItemIndex) }
            if (here != null) {
                if (position > 0 || here != local.currentMediaItemIndex) local.seekTo(here, position)
            } else local.setMediaItems(songs.filter { it.localConfiguration != null }, songs.take(at).count { it.localConfiguration != null }, position)
        }
        // A second handoff may start after a previously skipped user song.
        skippedOnSpeaker.removeAll { saved -> (0 until local.mediaItemCount).none { local.getMediaItemAt(it) === saved } }
        returned?.skipped?.forEach { index ->
            val item = local.getMediaItemAt(index)
            if (item.queueTier == QueueTier.USER) skippedOnSpeaker.add(item)
        }
        if (local.playbackState == Player.STATE_IDLE) local.prepare()
        if (resume && playing && waits == null) local.play()
    }

    /**
     * Started by a home-screen widget's row (the hub): plays what it sent at once, with no screen
     * of the app opened. One song plays alone and its radio follows, as autoplay carries on after
     * any song; [PlaySongs.LIST_LIKED] plays the liked songs in a random order. It's a foreground start, as
     * the widget's play key is, and playing at once is what puts the service in the foreground.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Media3 handles its own (media keys, notification buttons) and passes over the rest.
        val handled = super.onStartCommand(intent, flags, startId)
        if (intent?.action != PlaySongs.ACTION) return handled
        val player = mediaSession?.player ?: return handled
        val songs = if (intent.getStringExtra(PlaySongs.EXTRA_LIST) == PlaySongs.LIST_LIKED) {
            com.opentune.data.ContentFilter.allowed(LibraryStore.liked.value.map { it.toSong() }).shuffled().take(MAX_SENT_SONGS)
        } else {
            val ids = intent.getStringArrayExtra(PlaySongs.EXTRA_IDS).orEmpty()
            val titles = intent.getStringArrayExtra(PlaySongs.EXTRA_TITLES).orEmpty()
            val artists = intent.getStringArrayExtra(PlaySongs.EXTRA_ARTISTS).orEmpty()
            val thumbs = intent.getStringArrayExtra(PlaySongs.EXTRA_THUMBS).orEmpty()
            val explicit = intent.getBooleanArrayExtra(PlaySongs.EXTRA_EXPLICIT)
            com.opentune.data.ContentFilter.allowed(ids.take(MAX_SENT_SONGS).mapIndexed { i, id ->
                Song(id, titles.getOrNull(i).orEmpty(), artists.getOrNull(i).orEmpty(), thumbs.getOrNull(i)?.takeIf { it.isNotEmpty() }, isExplicit = explicit?.getOrNull(i))
            })
        }
        if (songs.isNotEmpty()) {
            // A new queue: a shuffle of the last one goes with it.
            SingleSongPlayback.reset(null, null)
            if (player !is MusicAssistantPlayer && player.shuffleModeEnabled) player.shuffleModeEnabled = false
            player.setMediaItems(songs.map { it.toMediaItem() }, 0, 0L)
            player.prepare()
        }
        // With nothing sent (no liked songs any more), what's queued plays, so the start still
        // ends in the foreground.
        player.play()
        return handled
    }

    private var buttonSession: MediaSession? = null
    private var sharedButtons: List<CommandButton>? = null
    private val controllerButtons = mutableMapOf<MediaSession.ControllerInfo, Pair<Boolean, List<CommandButton>>>()
    private var lastRemoteButtons: Pair<MediaSession, List<CommandButton>>? = null

    private fun refreshRemoteButtons(session: MediaSession) {
        val buttons = remoteButtons(remotePlayer?.device)
        if (lastRemoteButtons == (session to buttons)) return
        lastRemoteButtons = session to buttons
        session.setMediaButtonPreferences(buttons)
    }

    private fun refreshButtons(excluding: MediaSession.ControllerInfo? = null) {
        // Also after the session's player was changed for a speaker's, or back.
        describeForCar()
        mediaSession?.let { session ->
            if (buttonSession !== session) {
                buttonSession = session
                controllerButtons.clear()
                sharedButtons = null
            }
            val legacyCar = hasLegacyCar(session, excluding)
            val shared = mediaButtons(legacyCar)
            val changed = shared != sharedButtons
            if (changed) {
                sharedButtons = shared
                session.setMediaButtonPreferences(shared)
            }
            val connected = session.connectedControllers.filter { it != excluding }
            controllerButtons.keys.retainAll(connected.toSet())
            connected.forEach { controller ->
                if (isCarController(session, controller) || session.isMediaNotificationController(controller)) {
                    val car = hasCarControls(session, controller, legacyCar)
                    val buttons = if (car == legacyCar) shared else mediaButtons(car)
                    val previous = controllerButtons.put(controller, car to buttons)
                    if (previous?.first != car) {
                        session.setAvailableCommands(controller, sessionCommands(car), MediaSession.ConnectionResult.DEFAULT_PLAYER_COMMANDS)
                    }
                    if (previous?.second != buttons || (changed && buttons != shared)) {
                        session.setMediaButtonPreferences(controller, buttons)
                    }
                }
            }
        }
        remoteSession?.let(::refreshRemoteButtons)
        com.opentune.data.AppHooks.onPlayerChanged(this, mediaSession?.player)
    }

    /** The last browser search's results, between onSearch and onGetSearchResult. */
    private val searchResults = object : LinkedHashMap<String, List<MediaItem>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<MediaItem>>?) = size > 4
    }

    private fun List<MediaItem>.page(page: Int, pageSize: Int): List<MediaItem> =
        if (pageSize <= 0 || pageSize == Int.MAX_VALUE) this else drop(page * pageSize).take(pageSize)

    private val playerListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            publishSongPlaying()
            watchSavedCopy()
            // Another app took the sound for good (a Reel, a Short): remembered, to play on when it's done.
            // Any other change (a pause or play by hand, the song's end) forgets it.
            pausedForOthersAt = if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS) SystemClock.elapsedRealtime() else 0L
            // Paused in a stall to buffer: not playing already, so no change of that says it stopped.
            if (!playWhenReady) mediaSession?.player?.takeIf { it.playbackState == Player.STATE_BUFFERING }?.let(::saveEpisodePosition)
            else mediaSession?.player?.let(::catchUpEpisode)
        }

        override fun onEvents(player: Player, events: Player.Events) {
            if (events.contains(Player.EVENT_TIMELINE_CHANGED)) {
                for (i in 0 until player.mediaItemCount) sessionIds += player.getMediaItemAt(i).mediaId
                // Songs added after the current one started (radio, Play next) get readied too.
                prefetchAhead()
            }
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    Player.EVENT_IS_PLAYING_CHANGED,
                    Player.EVENT_MEDIA_METADATA_CHANGED,
                    Player.EVENT_AVAILABLE_COMMANDS_CHANGED,
                )
            ) {
                refreshButtons()
            } else if (events.containsAny(Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_TIMELINE_CHANGED, Player.EVENT_PLAYBACK_STATE_CHANGED)) {
                // A seek, a queue change, or the song's length now known: the widgets that show
                // the time or what's up next follow. They skip it when nothing they show changed.
                com.opentune.data.AppHooks.onPlayerChanged(this@PlaybackService, mediaSession?.player)
            }
            if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY)) {
                // The levels learn the new stretch's place from here, on the
                // player's own thread — the sink's thread may not ask it.
                com.opentune.playback.AudioLevels.notePosition(player.currentPosition * 1_000L)
            }
            if (events.containsAny(
                    Player.EVENT_MEDIA_ITEM_TRANSITION,
                    Player.EVENT_TIMELINE_CHANGED,
                    Player.EVENT_SHUFFLE_MODE_ENABLED_CHANGED,
                    Player.EVENT_REPEAT_MODE_CHANGED,
                    // Asked again as playback starts and ends, in case an earlier ask came to nothing,
                    // and as play resumes after a long pause, which stops the asking.
                    Player.EVENT_PLAYBACK_STATE_CHANGED,
                    Player.EVENT_PLAY_WHEN_READY_CHANGED,
                )
            ) {
                extendQueueIfNeeded()
                warmNeighbours()
                tellTelegram()
            }
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            mediaItem?.let { Downloads.rememberCopy(it.toSong()) }
            if (mediaItem == null) skippedOnSpeaker.clear() else skippedOnSpeaker.remove(mediaItem)
            // A new song's wait is its own, also when it follows one still loading.
            SongFirst.waiting(false)
            publishSongPlaying()
            watchSavedCopy()
            nowPlayingId = mediaItem?.mediaId
            if (mediaItem?.mediaId != videoModeSongId) videoModeSongId = null
            // A video picked to play as a video (a Home video card): onto its picture as it starts.
            PlaybackRequests.takeStartAsVideo(mediaItem?.mediaId)?.let { id -> scope.launch { switchVideo(id, true) } }
            refreshArtistCredit(mediaItem)
            // The same song put onto its better stream: the swap that did it is
            // still running, waiting to bring the volume back up. A new upgrade
            // check here used to cancel it and leave every song after silent.
            val swap = mediaItem != null && (mediaItem.mediaId == swappingTo || mediaItem.mediaId == healingVideoTo)
            // A quality switch says what's playing once the new stream really is (see swapToUpgrade).
            if (!swap) updateExternalStats()
            applyLoudness()
            if (!swap) {
                warmJob?.cancel()
                scheduleUpgrade()
                prefetchAhead()
                videoWarmth.forEach { it.cancel() }
                val next = (mediaSession?.player as? ExoPlayer)?.let { p -> p.upcomingPlayOrder().getOrNull(1)?.let { p.getMediaItemAt(it).mediaId } }
                videoWarmth = listOfNotNull(mediaItem?.mediaId, next).distinct().mapNotNull(::warmVideoPicture)
            }
            // After this callback, not inside it: the queue changes under it otherwise.
            if (!swap) scope.launch(Dispatchers.Main) { dropPlayedHandQueued() }
            // Nothing but a blend or a swap turns the main player down; outside
            // one, a new song always starts at full level.
            (mediaSession?.player as? ExoPlayer)?.let { p ->
                if (!swap && !swapRamping && crossfade?.blending != true && transportFades?.active != true && p.volume < 1f) {
                    Log.w(TAG, "Player volume was left at ${p.volume}; back to full")
                    p.volume = 1f
                }
            }
            watchSegments(mediaItem)
            // A podcast episode, or anything else much longer than a song, picks up where it was left.
            // On another stream it goes on where it is: whoever swapped it seeks there.
            val swapped = mediaItem != null && mediaItem.mediaId == keptPlace?.first
            if (mediaItem != null && !swapped && !CarLibrary.hasExplicitEpisodeStart(mediaItem, reason)) {
                val id = mediaItem.mediaId
                val at = if (com.opentune.data.audiobooks.Audiobooks.isChapter(id)) {
                    if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) null
                    else com.opentune.data.audiobooks.Audiobooks.resumeAt(id)
                } else Podcasts.resumeAt(id) ?: com.opentune.data.library.ResumePoints.resumeAt(id)
                if (at != null) mediaSession?.player?.takeIf { it.currentPosition < RESUME_SLACK_MS }?.seekTo(at)
            }
            // Started at the place just looked up, or at one asked for (handed over from another
            // device): either way it stands.
            if (!swapped) {
                restoredEpisode = null
                mediaItem?.mediaId?.let(Podcasts::placePicked)
            }
            // The same song on a better stream is not a new listen.
            if (mediaItem != null && (mediaItem.mediaId == swappingTo || mediaItem.mediaId == healingVideoTo)) {
                if (mediaItem.mediaId == swappingTo) swappingTo = null
                if (mediaItem.mediaId == healingVideoTo) healingVideoTo = null
                return
            }
            // A station reached with next or previous is played as much as one tapped;
            // not one only put back in place when the app starts.
            if (mediaSession?.player?.playWhenReady == true) mediaItem?.mediaId?.takeIf(Radio::isRadio)?.let(Radio::station)?.let(Radio::played)
            shortStalls.clear()
            finishListen()
            startListen(mediaItem?.toSong(), mediaSession?.player?.isPlaying == true, mediaItem?.let(::analysisUri))
            // Only time starts meant to sound now, not a skip made while paused.
            startRequestedAt = if (mediaSession?.player?.playWhenReady == true) SystemClock.elapsedRealtime() else 0L
            // What of it was ready, and where it was started from (see PreloadPlanner.started).
            if (startRequestedAt > 0) mediaItem?.mediaId?.let {
                PreloadPlanner.started(it, fromQueue = reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            }
            healVideoMode()
        }

        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason == Player.DISCONTINUITY_REASON_SEEK) episodeMoved(oldPosition, newPosition)
            if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) shortStalls.moved()
            if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) saveBookChapter(oldPosition.mediaItem, oldPosition.positionMs, reachedEnd = true)
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            localPlaying = isPlaying
            publishSongPlaying()
            keepConnect(keepsLocal() || remotePlaying)
            mediaSession?.player?.let { watchPlayed(it, isPlaying) }
            if (!isPlaying) mediaSession?.player?.let(::saveEpisodePosition)
            if (isPlaying && startRequestedAt > 0) {
                NerdStats.onStartup(SystemClock.elapsedRealtime() - startRequestedAt)
                mediaSession?.player?.currentMediaItem?.mediaId?.let { PreloadPlanner.sounded(it, SystemClock.elapsedRealtime() - startRequestedAt) }
                startRequestedAt = 0
            }
            if (isPlaying) {
                sendNowPlaying()
                if (listenSince < 0) listenSince = SystemClock.elapsedRealtime()
            } else {
                pauseListen()
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            if (playbackState == Player.STATE_ENDED) {
                mediaSession?.player?.let { saveBookChapter(it.currentMediaItem, it.currentPosition, reachedEnd = true, durationMs = it.duration) }
                // The queue played out: the last stream's play is finished.
                // The period last known, whatever the queue position says: the play to finish is that one.
                StreamLoudness.play(null, playingPeriod, 0L)
            }
            publishSongPlaying()
            watchStall(playbackState)
            watchVideoStall(playbackState)
            watchSavedCopy()
            if (playbackState == Player.STATE_READY) {
                leavePreview()
                updateExternalStats()
                healVideoMode()
                // The figure arrives with the stream; on a first play it's
                // only known once the track has resolved.
                applyLoudness()
                if (mediaSession?.player?.currentMediaItem?.localConfiguration?.uri?.let(::startupToken) != null && upgradeJob?.isActive != true) scheduleUpgrade()
            }
        }

        /** The playing song's better stream turned out to be a preview of it: on to its next stream, as if it had broken. */
        private fun leavePreview() {
            val uri = mediaSession?.player?.currentMediaItem?.localConfiguration?.uri ?: return
            scope.launch {
                val player = mediaSession?.player as? ExoPlayer ?: return@launch
                val item = player.currentMediaItem ?: return@launch
                // Not one just changed, or being changed, for another.
                if (item.localConfiguration?.uri != uri || swapRamping || swappingTo == item.mediaId || crossfade?.blending == true) return@launch
                if (player.playbackState != Player.STATE_READY || !previewOnly(player, item)) return@launch
                recover(PlaybackException("The stream is only a preview of the song", null, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            describeForCar()
            val format = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected }
                ?.let { g -> (0 until g.length).firstOrNull(g::isTrackSelected)?.let(g::getTrackFormat) } ?: return
            val item = mediaSession?.player?.currentMediaItem
            val rendition = item?.localConfiguration?.uri?.let(::externalStreamKeyOf)?.let { ExternalStreams.get(item.mediaId, it) }
            // During a replacement the tracks callback can still describe the old AAC/Opus
            // period. awaitUpgradeReady owns validation until the new decoder is ready.
            if (!swapRamping && swappingTo != item?.mediaId && rendition?.addonId != null && format.sampleMimeType != null &&
                format.sampleMimeType !in setOf("audio/flac", "audio/alac", "audio/raw")) {
                val rejectedItem = item ?: return
                val rejectedUri = rejectedItem.localConfiguration?.uri
                scope.launch {
                    val active = mediaSession?.player as? ExoPlayer ?: return@launch
                    if (swapRamping || swappingTo == rejectedItem.mediaId || active.currentMediaItem?.localConfiguration?.uri != rejectedUri) return@launch
                    val codec = active.audioFormat?.sampleMimeType ?: return@launch
                    if (active.playbackState != Player.STATE_READY || upgradeFormatReady(true, codec)) return@launch
                    recover(PlaybackException("Add-on returned a lossy track for a lossless request", null,
                        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED))
                }
                return
            }
            // The DAC follows the song's rate by itself: it's set as each song's output opens.
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) {
            loudnessEnhancer?.release()
            loudnessEnhancer = null
            openEffectSession(audioSessionId)
            applyLoudness()
        }

        /** A radio station names the song on air (ICY); shown as the station's second line. */
        override fun onMetadata(metadata: androidx.media3.common.Metadata) {
            val player = mediaSession?.player ?: return
            val item = player.currentMediaItem ?: return
            if (!Radio.isRadio(item.mediaId)) return
            val onAir = (0 until metadata.length()).firstNotNullOfOrNull { i ->
                (metadata[i] as? androidx.media3.extractor.metadata.icy.IcyInfo)?.title?.trim()?.takeIf { it.isNotEmpty() }
            } ?: return
            if (item.mediaMetadata.artist?.toString() == onAir) return
            // Same URI, so ExoPlayer updates the item in place without rebuffering.
            player.replaceMediaItem(
                player.currentMediaItemIndex,
                item.buildUpon().setMediaMetadata(item.mediaMetadata.buildUpon().setArtist(onAir).build()).build(),
            )
        }

        override fun onPlayerError(error: PlaybackException) {
            val item = mediaSession?.player?.currentMediaItem
            val external = item?.localConfiguration?.uri?.let(::externalStreamKeyOf) != null
            if (external || item?.mediaId?.let(::spokenDownload) == true) Log.e(TAG, "External playback failed: ${error.errorCodeName}")
            else Log.e(TAG, "Playback error on ${item?.mediaId}: ${error.errorCodeName}", error)
            recover(error)
        }
    }

    // ---- Listening history ---------------------------------------------------

    private var listenSong: Song? = null
    @Volatile private var historyGeneration = 0L
    private var historyWork = SupervisorJob(scope.coroutineContext[Job])
    private var youtubeListen: com.opentune.data.history.YouTubeHistorySession? = null
    private var youtubeReport: Job? = null
    private var youtubeSyncStartMs = 0L

    private fun resetAccountSync() {
        youtubeSyncStartMs = listenedSoFar()
        val generation = historyGeneration
        youtubeListen = listenSong?.let { com.opentune.data.history.YouTubeHistory.session(it.videoId) { historyGeneration == generation } }
        youtubeReport = null
    }
    private var listenedMs = 0L
    private var listenSince = -1L
    private var listenRecord: Long? = null
    private var listenDuration: Long? = null

    /** Where the song being listened to is read from, for how it sounds once it's been heard. */
    private var listenUri: Uri? = null

    private fun startListen(song: Song?, playing: Boolean, uri: Uri? = null) {
        // A radio station isn't a song: it stays out of history and scrobbles.
        listenSong = song?.takeUnless { Radio.isRadio(it.videoId) }
        listenUri = uri
        val generation = historyGeneration
        youtubeListen = listenSong?.let { com.opentune.data.history.YouTubeHistory.session(it.videoId) { historyGeneration == generation } }
        youtubeReport = null
        youtubeSyncStartMs = 0
        listenedMs = 0
        listenSince = if (playing) SystemClock.elapsedRealtime() else -1
        listenRecord = null
        listenDuration = mediaSession?.player?.duration?.takeIf { it > 0 }
        listenStartedAt = System.currentTimeMillis()
        scrobbled = false
        nowPlayingSent = false
        if (playing) sendNowPlaying()
    }

    /** Wall-clock start of the current listen, for the scrobble's timestamp. */
    private var listenStartedAt = 0L
    private var scrobbled = false
    private var nowPlayingSent = false

    private fun sendNowPlaying() {
        val song = listenSong ?: return
        if (nowPlayingSent) return
        nowPlayingSent = true
        val duration = mediaSession?.player?.duration?.takeIf { it > 0 } ?: 0L
        LastFm.nowPlaying(song, duration)
        ListenBrainz.playingNow(song, duration)
        if (Subsonic.isSubsonic(song.videoId)) scope.launch { Subsonic.scrobble(song.videoId, System.currentTimeMillis(), submission = false) }
    }

    private fun pauseListen() {
        if (listenSince >= 0) listenedMs += SystemClock.elapsedRealtime() - listenSince
        listenSince = -1
    }

    private fun listenedSoFar(): Long =
        listenedMs + if (listenSince >= 0) SystemClock.elapsedRealtime() - listenSince else 0

    private fun finishListen(report: Boolean = true) {
        val heard = listenedSoFar()
        listenSong?.takeIf { heard > 0 }?.let { song -> learnFromListen(song, heard, listenDuration, listenUri, listenStartedAt) }
        listenRecord?.let { History.updateListened(it, heard) }
        listenRecord = null
        val session = youtubeListen
        val duration = listenDuration
        val syncHeard = (heard - youtubeSyncStartMs).coerceAtLeast(0)
        if (report && session != null && !AppSettings.playback.value.pauseListeningHistory) {
            scope.launch(historyWork + Dispatchers.IO) { session.heard(syncHeard, duration, final = true) }
        }
        youtubeListen = null
    }

    /**
     * What the listener did with [song] (let it play, skipped it, stopped part way) goes to what
     * chooses the songs to come: the taste model learns from AutoPlay's songs, the session and
     * the playlists played from take every song in, a song heard and not read yet is read for
     * how it sounds (from the cache, nothing fetched), and a skip turns AutoPlay's songs still
     * to come towards what was let play.
     */
    private fun learnFromListen(song: Song, heard: Long, length: Long?, uri: Uri?, startedAt: Long) {
        if (Podcasts.isEpisode(song.videoId) || com.opentune.data.audiobooks.Audiobooks.isChapter(song.videoId)) return
        val outcome = com.opentune.data.reco.ListeningSession.outcome(heard, length)
        val records = History.records.value
        val liked = LibraryStore.liked.value
        scope.launch(Dispatchers.Default) {
            val artist = com.opentune.data.reco.ListeningSession.artistKey(song.artist)
            val familiar = records.any { it.playedAt < startedAt - 1_000 && com.opentune.data.reco.ListeningSession.artistKey(it.artist) == artist }
            // Learned before this listen joins the session, so the song is judged as it stood when it was
            // chosen. Every song teaches the model, the queue's own choices most (see TasteModel.learn).
            if (outcome != com.opentune.data.reco.ListeningSession.Outcome.PARTIAL) {
                val through = outcome == com.opentune.data.reco.ListeningSession.Outcome.THROUGH
                val chosen = song.queueTier == QueueTier.AUTOPLAY || song.smartShuffle
                com.opentune.data.reco.TasteModel.learn(song, through, com.opentune.data.reco.TasteModel.Taste.now(records, liked),
                    weight = if (chosen) 1.0 else OWN_CHOICE_WEIGHT)
                if (song.queueTier == QueueTier.AUTOPLAY) com.opentune.data.reco.ListeningHabits.observe(familiar, through)
            }
            com.opentune.data.reco.ListeningSession.record(song, heard, length, familiar)
            com.opentune.data.reco.PlaylistListens.record(song, outcome)
        }
        // Read for a while only: played again, its reading is kept longer (see SongTraitStore.KEEP_MS).
        if (outcome != com.opentune.data.reco.ListeningSession.Outcome.SKIPPED) com.opentune.data.reco.SongTraitStore.touch(song.videoId)
        if (outcome != com.opentune.data.reco.ListeningSession.Outcome.SKIPPED && uri != null && length != null &&
            com.opentune.data.reco.SongTraitStore.get(song.videoId) == null
        ) {
            mixAnalyzer?.let { analyzer ->
                scope.launch {
                    runCatching { analyzer.traits(uri, length) }
                        .onFailure { if (it is CancellationException) throw it }
                        .getOrNull()?.let { com.opentune.data.reco.SongTraitStore.add(song.videoId, it) }
                }
            }
        }
        if (outcome != com.opentune.data.reco.ListeningSession.Outcome.PARTIAL) adaptQueue(skipped = outcome == com.opentune.data.reco.ListeningSession.Outcome.SKIPPED)
    }

    /**
     * What the songs being listened to share (see [SongStyle.target]): the one playing, then
     * the latest played through this session.
     */
    private fun styleTarget(player: Player): com.opentune.data.reco.SongStyle.Target? {
        val playing = player.currentMediaItem?.toSong()?.takeUnless { Podcasts.isEpisode(it.videoId) }
        val through = com.opentune.data.reco.ListeningSession.snapshot().playedThrough
        return com.opentune.data.reco.SongStyle.target((listOfNotNull(playing) + through).distinctBy { it.videoId })
    }

    private var steerJob: Job? = null

    /**
     * After a song is skipped or played through, AutoPlay's songs still to come follow it. When
     * the music has moved (to another language or style the songs lined up don't share, or a
     * run of skips; see [Autoplay.shouldRestyle]), they make way for new radio led by what was
     * played through. After any other skip they're put back in order with it taken in (see
     * [QueueEngine.steer]). The next song stays either way: it may be loading or mixing in
     * already. Not under the player's own shuffle or repeat one, and the queue must still be as
     * it was when the change was worked out.
     */
    private fun adaptQueue(skipped: Boolean) {
        val player = mediaSession?.player ?: return
        if (player.shuffleModeEnabled || player.repeatMode == Player.REPEAT_MODE_ONE) return
        val from = player.currentMediaItemIndex + 2
        if (from >= player.mediaItemCount - 1) return
        if ((from until player.mediaItemCount).count { player.getMediaItemAt(it).queueTier == QueueTier.AUTOPLAY } < 2) return
        val head = (maxOf(0, from - QueueEngine.ARTIST_GAP) until from).map { player.getMediaItemAt(it).toSong() }
        val tail = (from until player.mediaItemCount).map { player.getMediaItemAt(it).toSong() }
        val records = History.records.value
        val liked = LibraryStore.liked.value
        steerJob?.cancel()
        steerJob = scope.launch {
            // A moment for the listen to join the session (see learnFromListen).
            delay(STEER_AFTER_MS)
            val ids = tail.map { it.videoId }
            fun unchanged() = player.mediaItemCount == from + ids.size && player.currentMediaItemIndex + 2 == from &&
                    (from until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId } == ids
            val session = com.opentune.data.reco.ListeningSession.snapshot()
            val ahead = tail.filter { it.queueTier == QueueTier.AUTOPLAY && !it.smartShuffle }
            val now = SystemClock.elapsedRealtime()
            if (radioWanted(player) && player.repeatMode == Player.REPEAT_MODE_OFF && now - lastRestyleAt >= RESTYLE_GAP_MS &&
                Autoplay.shouldRestyle(session.playedThrough, ahead, session.autoplaySkipStreak)
            ) {
                if (!unchanged()) return@launch
                lastRestyleAt = now
                droppedAutoplay += ahead.map { it.videoId }
                restyleLead = session.playedThrough.firstOrNull()
                Log.i(TAG, "The music moved on; replacing ${ahead.size} AutoPlay songs")
                // Last first, so the places of the ones still to go don't move.
                val gone = (from until player.mediaItemCount).filter { i ->
                    player.getMediaItemAt(i).let { it.queueTier == QueueTier.AUTOPLAY && it.mediaId in droppedAutoplay }
                }
                QueueTimeline.runs(gone).forEach { player.removeMediaItems(it.first, it.last + 1) }
                radioJob?.cancel()
                radioSeed = null
                extendQueueIfNeeded()
                return@launch
            }
            if (!skipped) return@launch
            val target = styleTarget(player)
            val order = withContext(Dispatchers.Default) {
                QueueEngine.steer(tail, com.opentune.data.reco.TasteModel.Taste.now(records, liked), head, target)
            } ?: return@launch
            if (!unchanged()) return@launch
            // On the phone the stretch that changed goes back in one change: moved one song at a
            // time, each move walked through the whole queue, and a skip in a long one froze for
            // near half a second. None of it is loaded yet: the next song isn't among them.
            val items = (from until player.mediaItemCount).map(player::getMediaItemAt)
            val swap = if (player is FadingSessionPlayer) QueueTimeline.reordered(items, order.map { it.videoId }) { it.mediaId } else null
            if (swap != null) {
                val (at, moved) = swap
                if (moved.isNotEmpty()) player.replaceMediaItems(from + at, from + at + moved.size, moved)
                return@launch
            }
            // Moved into place one at a time, so each song keeps its item (and what's loaded of it).
            order.forEachIndexed { k, song ->
                val at = (from + k until player.mediaItemCount).firstOrNull { player.getMediaItemAt(it).mediaId == song.videoId } ?: return@forEachIndexed
                if (at != from + k) player.moveMediaItem(at, from + k)
            }
        }
    }

    /** The item the queue was restored to as the app started, until it's played or moved. */
    private var restoredEpisode: String? = null

    /**
     * An episode paused here and listened to on another device since carries on from there. Played
     * on from the old place, that would be saved as the newest, and the other place lost on both.
     * One restored with the queue goes by the place kept, which may have moved before the app closed.
     */
    private fun catchUpEpisode(player: Player) {
        val id = player.currentMediaItem?.mediaId ?: return
        val restored = restoredEpisode == id
        restoredEpisode = null
        val at = Podcasts.placeFromElsewhere(id) ?: (if (restored) Podcasts.placeKept(id) else null) ?: return
        if (kotlin.math.abs(at - player.currentPosition) > RESUME_SLACK_MS) player.seekTo(at)
    }

    /**
     * The listener moved within an episode: that's its place now, kept at once if it's paused, as
     * nothing else would before it's played. The app's own seeks to where it already was (the
     * output built again, its stream swapped) pick nothing.
     */
    private fun episodeMoved(from: Player.PositionInfo, to: Player.PositionInfo) {
        val id = to.mediaItem?.mediaId ?: return
        if (keptPlace?.let { (kept, at) -> kept == id && kotlin.math.abs(to.positionMs - at) < SAME_PLACE_MS } == true) return
        if (from.mediaItem?.mediaId == id && kotlin.math.abs(to.positionMs - from.positionMs) < SAME_PLACE_MS) return
        restoredEpisode = null
        Podcasts.placePicked(id)
        val player = mediaSession?.player ?: return
        if (!player.playWhenReady && from.mediaItem?.mediaId == id && Podcasts.isEpisode(id)) {
            // The very start too: 0 would be taken for nothing heard yet.
            Podcasts.savePosition(id, to.positionMs.coerceAtLeast(1), player.duration.takeIf { it > 0 } ?: 0L)
        }
    }

    /**
     * The item being put on another stream, and where it was: its transition and the seek back
     * there are the app's own, not a place the listener picked.
     */
    private var keptPlace: Pair<String, Long>? = null

    /** Puts the playing item, at [index], on another stream. That drops it to its start: the caller seeks it back. */
    private fun Player.swapStream(index: Int, item: MediaItem) {
        keptPlace = item.mediaId to currentPosition
        replaceMediaItem(index, item)
        // The player tells of the swap and the seek within this turn of the main thread, though maybe not at once.
        scope.launch(Dispatchers.Main) { keptPlace = null }
    }

    /** Keeps a podcast episode's place, or that of anything as long as one, so it resumes there. */
    private fun saveEpisodePosition(player: Player) {
        val id = player.currentMediaItem?.mediaId ?: return
        val duration = player.duration.takeIf { it > 0 } ?: 0L
        if (saveBookChapter(player.currentMediaItem, player.currentPosition, player.playbackState == Player.STATE_ENDED, duration)) return
        if (Podcasts.isEpisode(id)) {
            // A stall to buffer isn't a stop: the episode plays on once it's loaded.
            val playing = player.isPlaying || (player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
            Podcasts.savePosition(id, player.currentPosition, duration, playing = playing)
        } else com.opentune.data.library.ResumePoints.save(id, player.currentPosition, duration)
    }

    private fun saveBookChapter(item: MediaItem?, positionMs: Long, reachedEnd: Boolean, durationMs: Long = 0L): Boolean {
        val id = item?.mediaId ?: return false
        if (!com.opentune.data.audiobooks.Audiobooks.isChapter(id)) return false
        val metadata = item.mediaMetadata
        com.opentune.data.audiobooks.Audiobooks.save(
            id, positionMs.coerceAtLeast(0), metadata.albumTitle?.toString().orEmpty(),
            metadata.artist?.toString().orEmpty(), reachedEnd, durationMs,
            queueChapters = if (reachedEnd || (durationMs > 0 && positionMs >= durationMs)) mediaSession?.player?.let { player ->
                (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
            }.orEmpty() else emptyList(),
        )
        return true
    }

    /** A track counts as played after 30 seconds, or half its length if shorter. */
    private suspend fun trackListening(player: Player) {
        var ticks = 0
        while (scope.isActive) {
            delay(5_000)
            if (player.isPlaying && ++ticks % 3 == 0) saveEpisodePosition(player)
            val song = listenSong ?: continue
            val heard = listenedSoFar()
            val known = player.duration.takeIf { it > 0 }
            listenDuration = known
            val session = youtubeListen
            if (session != null && youtubeReport?.isActive != true && player.isPlaying) {
                val syncHeard = (heard - youtubeSyncStartMs).coerceAtLeast(0)
                youtubeReport = scope.launch(historyWork + Dispatchers.IO) { session.heard(syncHeard, known) }
            }
            // Last.fm's rule: a song over 30 s, heard for half its length or 4 minutes.
            if (!scrobbled && known != null && known > 30_000 && heard >= minOf(known / 2, 240_000L)) {
                scrobbled = true
                LastFm.scrobble(song, listenStartedAt, known)
                ListenBrainz.listened(song, listenStartedAt, known)
                if (Subsonic.isSubsonic(song.videoId)) scope.launch { Subsonic.scrobble(song.videoId, listenStartedAt, submission = true) }
            }
            if (listenRecord != null) continue
            val duration = known ?: Long.MAX_VALUE
            val threshold = minOf(30_000L, duration / 2)
            if (heard >= threshold) {
                listenRecord = History.record(song, heard)
                com.opentune.data.Usage.played()
            }
        }
    }

    // ---- Loudness ----------------------------------------------------------------

    private var crossfade: Crossfade? = null
    /** Reads songs' audio: for Automix's blends, and for how songs sound (see SongTraitStore). */
    private var mixAnalyzer: com.opentune.playback.mix.MixAnalyzer? = null
    private var transportFades: TransportFades? = null

    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var loudnessSession = C.AUDIO_SESSION_ID_UNSET

    /**
     * Loudness normalization the way YouTube does it: one fixed gain per
     * track, from YouTube's own measurement of that track ([StreamResolver.loudnessDbFor]),
     * applied with the platform's LoudnessEnhancer. Loud masters come down to
     * the reference and quiet ones come up a little (at most +3 dB), with no
     * pumping and nothing touching the peaks in between. Without a figure, or
     * with the setting off, the gain is zero and the effect is off.
     */
    /**
     * Tells the system a music session is open, so the phone's own sound
     * effects (Dolby Atmos, Samsung's SoundAlive and Adapt Sound, the system
     * equalizer and similar) attach to this app the way they do to the stock
     * players. Without this many phones leave OpenTune unprocessed and it
     * sounds flatter and quieter next to other apps.
     */
    private var effectSession = C.AUDIO_SESSION_ID_UNSET

    private fun openEffectSession(session: Int) {
        PhoneEqualizer.session = session
        if (!AppSettings.playback.value.systemEffects || BitPerfectUsb.active) return closeEffectSession()
        if (session == C.AUDIO_SESSION_ID_UNSET || session == effectSession) return
        closeEffectSession()
        effectSession = session
        sendBroadcast(
            Intent(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
                .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, session)
                .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName)
                .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC),
        )
    }

    private fun closeEffectSession() {
        if (effectSession == C.AUDIO_SESSION_ID_UNSET) return
        sendBroadcast(
            Intent(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
                .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, effectSession)
                .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, packageName),
        )
        effectSession = C.AUDIO_SESSION_ID_UNSET
    }

    private var loudnessRetry: Job? = null
    /**
     * The Media3 period playing: one play of one queue item, a new one for a repeat, a reload or a
     * return to it, the same through an in-place update (its artist credit corrected). The sink
     * is told each stream's, so [StreamLoudness] knows whose audio it's given.
     */
    private var playingPeriod: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId? = null
    /** The queue position [playingPeriod] is at, and the song there. */
    private var playingPeriodIndex = C.INDEX_UNSET
    private var playingPeriodSong: String? = null
    private val periodWatch = object : androidx.media3.exoplayer.analytics.AnalyticsListener {
        override fun onEvents(player: Player, events: androidx.media3.exoplayer.analytics.AnalyticsListener.Events) {
            if (events.size() == 0) return
            // The latest of the batch: they're listed by kind, not in the order they came (a tie
            // goes to the one listed later, as likely the later as not).
            var time = events.getEventTime(events.get(0))
            for (i in 1 until events.size()) events.getEventTime(events.get(i)).let { if (it.realtimeMs >= time.realtimeMs) time = it }
            val song = time.currentTimeline.takeUnless { it.isEmpty || time.currentWindowIndex !in 0 until it.windowCount }
                ?.getWindow(time.currentWindowIndex, androidx.media3.common.Timeline.Window())?.mediaItem?.mediaId
            if (time.currentMediaPeriodId == playingPeriod && time.currentWindowIndex == playingPeriodIndex && song == playingPeriodSong) return
            playingPeriod = time.currentMediaPeriodId
            playingPeriodIndex = time.currentWindowIndex
            playingPeriodSong = song
            // Applied again, which names the play: what Signal Path says depends on it too.
            applyLoudness()
        }
    }

    /**
     * The period playing, once known for the item the player is on: a song's own transition is
     * heard here before or after the period's (Media3 doesn't say which), and until both agree
     * the play is named with none, which measures nothing rather than the wrong song.
     */
    private fun periodPlaying(player: ExoPlayer) = playingPeriod?.takeIf {
        // The same place and song: a song removed from under it puts the next at its place.
        playingPeriodIndex == player.currentMediaItemIndex && playingPeriodSong == player.currentMediaItem?.mediaId
    }
    /**
     * Each stream's lasting identity, as first found: [ExternalStreams] lets its renditions go
     * (after two hours, or when one fails), and a song still playing keeps its identity.
     */
    private val streamIdentities = object : LinkedHashMap<Pair<String, String>, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<String, String>, String>?) = size > 64
    }
    /** Measuring the playing song's file, when it had no figure, and which recording it's for. */
    private var loudnessMeasure: Job? = null
    private var loudnessMeasuring: Pair<String, PlayingRendition>? = null
    /** The song the effect's gain was last set for: a change of level within it is eased. */
    private var loudnessSongId: String? = null
    /** Measuring the next song's file ahead of it, and which song that is. */
    private var loudnessAhead: Job? = null
    private var loudnessAheadId: String? = null
    /** Easing a figure that arrived mid-song in. */
    private var loudnessRamp: Job? = null
    /** The gain the effect is set to right now, which a ramp passes through on its way to the song's. */
    private var enhancerMb: Int? = null
    /** Applying loudness again a moment after an output came or went (see [recheckLoudnessRoute]). */
    private var loudnessRouteCheck: Job? = null
    /**
     * Recordings whose files didn't measure, and when: not tried again for a while, and not shown
     * as waiting meanwhile. A file that won't decode is known as such and fails at once when
     * tried again; one that failed in passing (changed while it was read) is measured then.
     */
    private val loudnessGaveUp = HashMap<Pair<String, PlayingRendition>, Long>()

    private fun gaveUpOn(key: Pair<String, PlayingRendition>): Boolean {
        val now = SystemClock.elapsedRealtime()
        loudnessGaveUp.values.removeAll { now - it >= LOUDNESS_GIVE_UP_MS }
        return key in loudnessGaveUp
    }
    /**
     * The song a crossfade's second player carried in, and the gain it gave it: the main player
     * takes the song over from there at the hand-over, and eases to its own figure if one
     * landed meanwhile, rather than stepping to it.
     */
    private var blendLoudness: Pair<String, Int>? = null

    /**
     * The loudness gain, in millibels, normalization gives [item] when it plays, or null
     * when it gets none (normalization off, bit-perfect, or no figure for the recording
     * it plays). The same reckoning as [applyLoudness].
     */
    private fun loudnessMbFor(item: MediaItem): Int? {
        val pb = AppSettings.playback.value
        if (!pb.loudnessNormalization || BitPerfectUsb.active) return null
        val pick = loudnessPickFor(item) ?: return null
        val speakerHold = !pb.normalizeOnSpeaker && MediaRoute.now(this).kind == MediaRoute.Kind.PHONE_SPEAKER
        return (loudnessGainDb(pick.db, pb.volumeLevel, speakerHold, pick.truePeakDb) * 100).roundToInt().coerceIn(MIN_LOUDNESS_GAIN_MB, MAX_LOUDNESS_GAIN_MB)
    }

    /** The recording [item] plays from: its startup selection's, once one is made. */
    private fun playingRendition(item: MediaItem): PlayingRendition {
        val uri = item.localConfiguration?.uri?.let(::selectedUri) ?: return PlayingRendition.Other
        if (uri.scheme == "file") return uri.path?.let(PlayingRendition::Downloaded) ?: PlayingRendition.Other
        if (uri.scheme == "content" && com.opentune.data.local.LocalMusic.isLocal(item.mediaId)) return PlayingRendition.Local(uri.toString())
        externalStreamKeyOf(uri)?.let { key ->
            val rendition = com.opentune.data.lossless.ExternalStreams.get(item.mediaId, key)
            return PlayingRendition.External(key, rendition?.provider, rendition?.codec)
        }
        return if (videoIdOf(uri) != null && isYouTubeId(item.mediaId)) PlayingRendition.YouTube else PlayingRendition.Other
    }

    /**
     * The loudness figure that belongs to the recording [item] plays, and whose it is (see
     * [pickLoudness]), an add-on's or JioSaavn's stream by what an earlier play of it measured
     * among them (see [StreamLoudness]).
     */
    private fun loudnessPickFor(item: MediaItem): LoudnessPick? = when (val playing = playingRendition(item)) {
        PlayingRendition.Other -> null
        is PlayingRendition.Local -> com.opentune.data.local.LocalLoudness.figureFor(playing.uri.toUri())
            ?.let { (db, peak) -> LoudnessPick(db, LoudnessOrigin.FILE, peak) }
        is PlayingRendition.External -> {
            val youtube = StreamResolver.loudnessDbFor(item.mediaId)
            val key = streamKeyFor(item, playing)
            val own = key?.let(StreamLoudness::figureFor)?.let { (db, peak) -> LoudnessPick(db, LoudnessOrigin.STREAM, peak) }
                ?.takeIf { youtube == null || StreamLoudness.fromMost(key) }
            pickLoudness(playing, youtube, Downloads.downloadedLoudness(item.mediaId), own)
        }
        else -> pickLoudness(playing, StreamResolver.loudnessDbFor(item.mediaId), Downloads.downloadedLoudness(item.mediaId))
    }

    private fun durationOf(item: MediaItem?): Long {
        val player = mediaSession?.player
        return player?.duration?.takeIf { it > 0 && player.currentMediaItem?.mediaId == item?.mediaId } ?: item?.mediaMetadata?.durationMs ?: 0L
    }

    /**
     * With crossfade on, the second player plays each song's start, so a play here never hears
     * all of it: a figure from all but that is as good as it gets, and isn't measured again.
     */
    private fun blendMs(): Long? = AppSettings.playback.value.let {
        when {
            it.automix -> if (it.automixSeconds > 0) it.automixSeconds * 1000L else AUTOMIX_BLEND_MS
            it.crossfadeSeconds > 0 -> it.crossfadeSeconds * 1000L
            else -> null
        }
    }

    /** The lasting identity of the stream [item] plays as [playing], for its measured figure. */
    private fun streamKeyFor(item: MediaItem, playing: PlayingRendition.External): String? {
        val at = item.mediaId to playing.key
        val r = com.opentune.data.lossless.ExternalStreams.get(item.mediaId, playing.key) ?: return streamIdentities[at]
        return StreamLoudness.identity(item.mediaId, r.provider, r.addonId, r.trackId, r.key, r.url)?.also { streamIdentities[at] = it }
    }

    /**
     * Measures, off the playback thread, the file [item] plays from when it has no figure
     * yet: a download's, or a music file on the phone. [then] runs on the main thread when
     * a figure is ready, or when none will come: a file that won't measure isn't tried again
     * this session (see [loudnessGaveUp]), and Signal Path stops saying it's waiting. Null when
     * there's nothing to measure.
     */
    private fun measureLoudness(item: MediaItem, then: () -> Unit): Job? {
        val id = item.mediaId
        val playing = playingRendition(item)
        if (gaveUpOn(id to playing)) return null
        fun settle(scope: CoroutineScope, measured: Boolean) {
            if (measured) then()
            else if (scope.isActive) { loudnessGaveUp[id to playing] = SystemClock.elapsedRealtime(); then() }
        }
        return when (playing) {
            is PlayingRendition.Downloaded -> Downloads.downloadedLoudness(id)
                ?.takeIf { it.path == playing.path && it.measuredDb == null }
                ?.let { scope.launch { settle(this, Downloads.measureLoudness(Downloads.playbackEntry(id)?.song?.videoId ?: id)) } }
            // A stream of a downloaded file goes by that file's figure: it's measured now if it has none.
            is PlayingRendition.External -> Downloads.downloadedLoudness(id)
                ?.takeIf { it.measuredDb == null && !it.fromYouTube && sameRecording(playing, it) }
                ?.let { scope.launch { settle(this, Downloads.measureLoudness(Downloads.playbackEntry(id)?.song?.videoId ?: id)) } }
            is PlayingRendition.Local -> if (com.opentune.data.local.LocalLoudness.checked(playing.uri.toUri())) null
            else scope.launch {
                settle(this, com.opentune.data.local.LocalLoudness.prepare(applicationContext, playing.uri.toUri()))
            }
            else -> null
        }
    }

    /**
     * Names the song playing to [StreamLoudness]: its stream, when it has no figure of its own
     * (YouTube's isn't) or only one from part of a play, is measured as it plays. Returns that stream's key (null when
     * there's none to measure) and the song's length.
     */
    private fun nameStreamPlay(player: ExoPlayer): Pair<String?, Long> {
        val item = player.currentMediaItem
        val normalizing = AppSettings.playback.value.loudnessNormalization && !BitPerfectUsb.active
        val external = item?.let(::playingRendition) as? PlayingRendition.External
        val durationMs = durationOf(item)
        val blendMs = blendMs()
        val key = external?.takeIf { normalizing }?.let { streamKeyFor(item, it) }?.takeIf { key ->
            measuresStream(loudnessPickFor(item)) { blendMs == null || StreamLoudness.thin(key, durationMs, blendMs) }
        }
        StreamLoudness.play(key, periodPlaying(player), durationMs, levelling = normalizing)
        return key to durationMs
    }

    /**
     * Sets the loudness gain on the song playing. A change of level within a song already
     * under way (a figure that arrived late, a swap between its stream and its download, a
     * new route) is eased in rather than jumped to.
     */
    private fun applyLoudness() {
        val player = mediaSession?.player as? ExoPlayer ?: return
        // Named even with no audio session yet: the audio of a song moved to then still comes,
        // and was measured as the song before.
        val (streamKey, streamDurationMs) = nameStreamPlay(player)
        val session = player.audioSessionId
        if (session == C.AUDIO_SESSION_ID_UNSET) return
        openEffectSession(session)
        val item = player.currentMediaItem
        val id = item?.mediaId
        val rawUri = item?.localConfiguration?.uri
        val pendingSelection = rawUri?.let(::startupToken)?.let { startupSelections[it]?.selected == null } == true
        val pb = AppSettings.playback.value
        // The figure for the recording playing: YouTube's for its stream, a file's own for a
        // download or the phone's music, never one recording's borrowed for another (see pickLoudness).
        val playing = item?.let(::playingRendition)
        val pick = item?.let(::loudnessPickFor)
        // A track playing from the cache never resolved, so its figure may not
        // be known yet. Look it up once, a moment in, then apply it.
        loudnessRetry?.cancel()
        val youtubeMaster = playing == PlayingRendition.YouTube ||
                // An add-on's or JioSaavn's stream goes by YouTube's figure too, until it has its own.
                (playing is PlayingRendition.External && id != null && isYouTubeId(id)) ||
                (playing is PlayingRendition.Downloaded && id != null && Downloads.downloadedLoudness(id)?.fromYouTube == true)
        val normalizing = pb.loudnessNormalization && !BitPerfectUsb.active
        /** Applies again once a figure lands, if [item] is still the recording playing. */
        // The same recording, not the same queue item: a better YouTube stream found mid-song swaps the item in.
        fun whenStill(): () -> Unit = {
            if (player.currentMediaItem?.let { it.mediaId == id && playingRendition(it) == playing } == true) applyLoudness()
        }
        if (normalizing && youtubeMaster && !pendingSelection && id != null &&
            // A figure from part of a play gives way to YouTube's for the whole song.
            (pick == null || (pick.origin == LoudnessOrigin.STREAM && pick.truePeakDb == null && StreamResolver.loudnessDbFor(id) == null &&
                    (playing as? PlayingRendition.External)?.let { streamKeyFor(item, it) }?.let(StreamLoudness::fromMost) == false))) {
            loudnessRetry = scope.launch {
                delay(LOUDNESS_RETRY_MS)
                withContext(Dispatchers.IO) { runCatching { StreamResolver.resolveAhead(id) } }
                if (StreamResolver.loudnessDbFor(id) != null) whenStill()()
            }
        }
        // A file with no whole measurement is measured now, playing at the figure it has meanwhile.
        // This runs on every stream swap and track event, so a measurement already under way for
        // this same recording is left to finish; one for another recording is stopped.
        val wanted = if (normalizing && item != null && id != null && playing != null && (pick == null || pick.truePeakDb == null || (playing is PlayingRendition.Local && !com.opentune.data.local.LocalLoudness.checked(playing.uri.toUri()))) && !gaveUpOn(id to playing)) id to playing else null
        if (wanted != loudnessMeasuring || loudnessMeasure?.isActive != true) {
            loudnessMeasure?.cancel()
            loudnessMeasure = if (wanted != null && item != null) measureLoudness(item, whenStill()) else null
            loudnessMeasuring = wanted.takeIf { loudnessMeasure != null }
        }
        prepareNextLoudness(player)
        // On the phone's own speaker, levelling only takes the loud masters
        // down, and a small speaker needs every dB; there it waits for headphones.
        val route = MediaRoute.now(this).kind
        val speakerHold = pb.loudnessNormalization && !pb.normalizeOnSpeaker && route == MediaRoute.Kind.PHONE_SPEAKER
        NerdStats.onLoudnessOffOnSpeaker(speakerHold)
        val on = normalizing && pick != null
        // A new effect (a new audio session mid-song) starts at the song's level: the old one
        // held it, and easing in from 0 dB would start a cut too loud.
        var created = false
        val enhancer = loudnessEnhancer?.takeIf { loudnessSession == session }
            ?: runCatching { LoudnessEnhancer(session) }
                .onFailure { Log.w(TAG, "LoudnessEnhancer unavailable", it) }
                .getOrNull()
                ?.also {
                    loudnessEnhancer?.release()
                    loudnessEnhancer = it
                    loudnessSession = session
                    enhancerMb = null
                    created = true
                }
            ?: run {
                NerdStats.onLoudnessGain(null)
                NerdStats.onLoudness(LoudnessReport(
                    if (normalizing) LoudnessState.NO_EFFECT else if (!pb.loudnessNormalization) LoudnessState.OFF else LoudnessState.BYPASSED,
                    route = route,
                ))
                return
            }
        runCatching {
            if (on) {
                val gainMb = (loudnessGainDb(pick.db, pb.volumeLevel, speakerHold, pick.truePeakDb) * 100).roundToInt().coerceIn(MIN_LOUDNESS_GAIN_MB, MAX_LOUDNESS_GAIN_MB)
                val handedOver = blendLoudness?.takeIf { it.first == id && id != loudnessSongId }?.second
                if (handedOver != null) blendLoudness = null
                if (handedOver != null && handedOver != gainMb) {
                    // From the level the blend played this song at, to its own.
                    setLoudnessGain(enhancer, handedOver, ease = false)
                    setLoudnessGain(enhancer, gainMb, ease = true)
                } else {
                    setLoudnessGain(enhancer, gainMb, ease = !created && id == loudnessSongId && player.currentPosition > LOUDNESS_EASE_AFTER_MS)
                }
                loudnessSongId = id
                NerdStats.onLoudnessGain(gainMb / 100f)
                NerdStats.onLoudness(LoudnessReport(
                    if (speakerHold) LoudnessState.SPEAKER_HOLD else LoudnessState.APPLIED,
                    gainMb / 100f, pick.origin, pick.truePeakDb, route,
                ))
            } else {
                // A figure gone mid-song (its download replaced, levelling turned off) eases out
                // rather than jump. With levelling off the effect goes off once it's at 0 dB: not
                // every phone's passes the sound through untouched there. While another figure may
                // still come it stays on, rather than go off and on again in one song.
                // Never into bit-perfect output, which the effect must stay off.
                val easeOut = !BitPerfectUsb.active && enhancer.enabled && id == loudnessSongId && (enhancerMb ?: 0) != 0 &&
                        player.currentPosition > LOUDNESS_EASE_AFTER_MS
                if (easeOut) setLoudnessGain(enhancer, 0, ease = true, thenOff = !pb.loudnessNormalization)
                else {
                    loudnessRamp?.cancel()
                    enhancer.setTargetGain(0)
                    enhancer.enabled = false
                    enhancerMb = null
                }
                // This song is at 0 dB now: a figure for it later eases in from there.
                loudnessSongId = id
                NerdStats.onLoudnessGain(null)
                NerdStats.onLoudness(LoudnessReport(
                    when {
                        !pb.loudnessNormalization -> LoudnessState.OFF
                        BitPerfectUsb.active -> LoudnessState.BYPASSED
                        loudnessMeasure?.isActive == true || pendingSelection -> LoudnessState.WAITING
                        // Only a song long enough to leave a figure says it'll be levelled next time.
                        // Only while its audio is reaching the meter: not with its play still unknown.
                        streamKey != null && StreamLoudness.hearing(periodPlaying(player)) &&
                            StreamLoudness.mayKeep(streamDurationMs, player.currentPosition) -> LoudnessState.MEASURING_PLAY
                        // Behind that: YouTube is asked once more for a stream's too, and mostly has nothing.
                        loudnessRetry?.isActive == true -> LoudnessState.WAITING
                        else -> LoudnessState.UNAVAILABLE
                    },
                    route = route,
                ))
            }
        }.onFailure { Log.w(TAG, "Couldn't apply loudness gain", it) }
    }

    /**
     * Puts the effect at [target] millibels: at once, or with [ease] in steps of at most a
     * decibel, so a figure landing mid-song doesn't jump the level. Set only when it changed:
     * on some phones setting the gain resets the effect's compressor, a click heard each time
     * a stream swap or a guard check re-applied the same level mid-song. With [thenOff] the
     * effect is switched off once it's there.
     */
    private fun setLoudnessGain(enhancer: LoudnessEnhancer, target: Int, ease: Boolean, thenOff: Boolean = false) {
        fun off() {
            if (!thenOff) return
            runCatching { enhancer.enabled = false }
            enhancerMb = null
        }
        val wasRamping = loudnessRamp?.isActive == true
        loudnessRamp?.cancel()
        if (!enhancer.enabled) {
            // Off until now: straight on at the level, or from nothing when easing in.
            val start = if (ease) 0 else target
            enhancer.setTargetGain(start)
            enhancer.enabled = true
            enhancerMb = start
            if (!ease) return
        }
        val from = enhancerMb ?: 0
        if (target == from && !wasRamping) return
        val steps = kotlin.math.abs(target - from) / LOUDNESS_EASE_STEP_MB
        if (!ease || steps < 1) {
            enhancer.setTargetGain(target)
            enhancerMb = target
            off()
            return
        }
        loudnessRamp = scope.launch {
            for (step in 1..steps + 1) {
                val mb = if (step > steps) target else from + (target - from) * step / (steps + 1)
                runCatching { enhancer.setTargetGain(mb) }.onFailure {
                    // Asked to end off, it still does: not left part of the way down.
                    off()
                    return@launch
                }
                enhancerMb = mb
                if (step <= steps) delay(LOUDNESS_EASE_STEP_MS)
            }
            if (thenOff) delay(LOUDNESS_EASE_STEP_MS)
            off()
        }
    }

    /** Measures the next song's file ahead of it, when it has none, so it starts at its own level. */
    private fun prepareNextLoudness(player: Player) {
        if (!AppSettings.playback.value.loudnessNormalization || BitPerfectUsb.active) {
            // Levelling off: no file is measured for it.
            loudnessAhead?.cancel()
            loudnessAheadId = null
            return
        }
        val next = player.nextMediaItemIndex.takeIf { it != C.INDEX_UNSET }?.let(player::getMediaItemAt) ?: return
        if (loudnessAhead?.isActive == true) {
            if (loudnessAheadId == next.mediaId) return
            // Measuring a song that's no longer next: stopped, unless it's the one playing now
            // (skipped to), whose own measurement waits for it and takes its figure.
            if (loudnessAheadId != player.currentMediaItem?.mediaId) loudnessAhead?.cancel() else return
        }
        // Behind the playing song's own measurement, which holds the same one-at-a-time lock.
        loudnessAhead = measureLoudness(next) {}
        loudnessAheadId = next.mediaId.takeIf { loudnessAhead != null }
    }

    private val artistCredits = LinkedHashMap<String, com.opentune.data.model.Song>()
    private var artistCreditJob: Pair<String, Job>? = null

    /** Repair compilation placeholders using the watch entry for the same video, never a title guess. */
    private fun refreshArtistCredit(item: MediaItem?) {
        val id = item?.mediaId
        if (id != null && artistCreditJob?.let { it.first == id && it.second.isActive } == true) return
        artistCreditJob?.second?.cancel()
        if (item == null || id == null || !isYouTubeId(id) ||
            !com.opentune.data.model.isPlaceholderArtist(item.mediaMetadata.artist?.toString())) return
        artistCreditJob = id to scope.launch {
            // A metadata replacement must happen outside the player's transition callback.
            kotlinx.coroutines.yield()
            val credit = artistCredits[id] ?: try {
                com.opentune.data.MusicRepository.watchQueue(id).firstOrNull {
                    it.videoId == id && !com.opentune.data.model.isPlaceholderArtist(it.artist)
                }?.also {
                    if (artistCredits.size >= 128) artistCredits.remove(artistCredits.keys.first())
                    artistCredits[id] = it
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) { null } ?: return@launch
            val player = mediaSession?.player ?: return@launch
            val current = player.currentMediaItem?.takeIf { it.mediaId == id } ?: return@launch
            val corrected = current.withTrackArtistCredit(credit)
            if (corrected !== current) player.replaceMediaItem(player.currentMediaItemIndex, corrected)
        }
    }

    // ---- Quality upgrade -----------------------------------------------------------

    private var upgradeJob: Job? = null
    /**
     * The address a song's audio was playing from when video mode took it
     * over, kept so the video's audio side and the way back both use that
     * very rendition: an upgraded song is never thrown back to its plain
     * track to be upgraded all over again.
     */
    @Volatile private var videoAudioStash: Pair<String, Uri>? = null

    /**
     * The song the user left in video mode, remembered while it stays the
     * current song. The mode is a fact about the song's playback, not about
     * one item instance: anything that rebuilds the item plain while it
     * plays — a repeat at its end, an error recovery, a queue rebuild —
     * is healed straight back (see healVideoMode). Forgotten the moment a
     * different song becomes current.
     */
    @Volatile private var videoModeSongId: String? = null

    /** The song a heal swap is carrying back to its video item, if one is in flight. */
    @Volatile private var healingVideoTo: String? = null

    /** Songs whose video failed at a chosen size this session: they stay on Auto until another size is chosen. */
    private val autoVideoOnly = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The picture size to build [id]'s video item for: the one chosen for this network, or Auto after it failed. */
    private fun videoHeightFor(id: String): Int =
        if (id in autoVideoOnly) com.opentune.data.innertube.VideoQuality.AUTO else com.opentune.data.innertube.VideoQuality.now()
    /** The FLAC search the player's buffering waits on (see [LossyHoldBack]); read on the playback thread. */
    @Volatile private var lossyHeldBack: Job? = null

    /** The song being swapped onto its better stream; its transition isn't a new listen. */
    private var swappingTo: String? = null

    /**
     * As each song starts, looks for a better stream (a verified FLAC from the
     * add-ons, JioSaavn, or [StreamResolver.findUpgrade]) and swaps to it in
     * place once the song is sounding with a little buffered, so the search
     * runs alongside the start rather than after it. Also run from the
     * player's menu.
     */
    private fun scheduleUpgrade(
        force: Boolean = false,
        /** Asked for from the menu: "upgrading" shows and the outcome is told. A forced search after the add-ons change isn't. */
        asked: Boolean = force,
        /** Another go at a song already tried: it works in the background, without "upgrading". */
        quiet: Boolean = false,
    ) {
        upgradeJob?.cancel()
        NerdStats.onUpgrade(null)
        if (!force && !AppSettings.playback.value.qualityUpgrade && !ExternalStreams.allowed()) return
        // Casting, the device plays a stream of its own: another one means loading it again there.
        if (!asked && castMirror?.active == true) return
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        val id = videoIdOf(uri) ?: return
        // Put back on its original stream from the menu, a song stays there:
        // only asking for the upgrade again from the menu lifts the hold.
        if (id in revertHold) {
            if (!asked) return
            revertHold = revertHold - id
        }
        if (id != stalls.first || asked) { stalls = "" to 0; tooSlowFor = null }
        if (asked) { shortStalls.clear(); LosslessHold.now.end() }
        if (id == tooSlowFor) return
        // Video mode is a rendition the user picked: upgrading it away would
        // swap the picture out from under them mid-song. Its audio side
        // already went through the factory's own source choice.
        if (isVideoUri(uri) || isVideoOnlyUri(uri)) return
        fun alreadyExternal(): Boolean {
            val key = externalStreamKeyOf(selectedUri(uri)) ?: return false
            // Only a stream known to be lossless: one no longer on record used to count too,
            // and its song was never upgraded.
            return ExternalStreams.get(id, key)?.lossless == true
        }
        if (alreadyExternal() && !force) return
        // The search and its handoff are one upgrade; don't hide the pending FLAC
        // lookup merely because the intermediate JioSaavn handoff completed.
        upgradeAsked = asked
        // A song whose source isn't chosen yet may well start on its FLAC: "upgrading" waits for that.
        val token = startupToken(uri)
        fun choosing() = token != null && startupSelections[token]?.selected == null
        fun announce() { if (asked || (!quiet && losslessWanted())) NerdStats.onUpgrade(id) }
        if (!choosing()) announce()
        // Asked for from the menu: say how it went, whatever the outcome.
        fun tell(message: String) { if (asked) PlaybackRequests.report(message) }
        fun swapped(ok: Boolean) = tell(
            if (ok) com.opentune.i18n.Tr.f("Switched to {0}", ExternalStreams.selectionDetail(id) ?: NerdStats.externalSource.value ?: com.opentune.i18n.Tr.t("a better stream"))
            else "The better stream didn't load in time, so this one keeps playing",
        )
        /**
         * Before a swap: the song is playing with some of it buffered, so the
         * second stream's fetch doesn't hold up the first one's start. Paused,
         * or slow to start, it goes ahead after a while anyway.
         */
        suspend fun started() {
            if (asked) return
            // Paused, nothing is fetched for a swap until Play: a better copy of a song
            // nobody is listening to was data spent for nothing.
            playWhenReadyFlow(player).first { it }
            kotlinx.coroutines.withTimeoutOrNull(UPGRADE_START_WAIT_MS) {
                while (!(player.isPlaying && player.currentPosition >= UPGRADE_SETTLE_MS && player.totalBufferedDuration >= UPGRADE_BUFFERED_MS)) delay(50)
            }
        }
        upgradeJob = scope.launch {
            // Waits for the source to be chosen even before its choice has begun: a song not
            // preloaded opens its source only after this runs, and taken for YouTube meanwhile,
            // one starting on its FLAC was "upgraded" onto that same FLAC, reloading for seconds.
            if (choosing()) {
                if (!awaitStartupChoice(::choosing)) return@launch
                if (alreadyExternal() && !force) return@launch
                announce()
            }
            if (alreadyExternal() && !force) return@launch
            // While a FLAC may replace it, the stream playing now is fetched only a minute ahead.
            // The account's own better stream (Premium's 256 kbps) replaces it the same way.
            if (losslessWanted() || AppSettings.playback.value.qualityUpgrade) lossyHeldBack = coroutineContext[Job]
            val duration = player.duration.takeIf { it > 0 } ?: item.toSong().durationMillis()
            // The FLAC search (every add-on at once) and JioSaavn go out together, and
            // whichever answers first is acted on. JioSaavn usually does and is played
            // while the FLAC is still being verified; a verified FLAC then takes over,
            // so a lossy stream found first never keeps a lossless one from playing,
            // and a FLAC found first doesn't wait for JioSaavn at all.
            val flac = if (Podcasts.isEpisode(id) || ExternalStreams.slowHold()) null else async {
                ExternalStreams.find(item.toSong(), duration, force = force,
                    beforePlayback = AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX,
                    losslessOnly = true)
            }
            // A slow startup lookup can finish here without delaying audible playback.
            val saavnSearch = if (!Podcasts.isEpisode(id) && externalStreamKeyOf(selectedUri(uri)) == null)
                async { ExternalStreams.findJioSaavn(item.toSong(), duration) } else null
            val flacFirst = flac != null && saavnSearch != null && kotlinx.coroutines.selects.select {
                flac.onAwait { it != null }
                saavnSearch.onAwait { false }
            }
            val saavn = if (flacFirst) { saavnSearch?.cancel(); null } else saavnSearch?.await()
            // Give a near-ready FLAC the short grace period already used on main.
            // YouTube continues playing; a later FLAC can still supersede silent JioSaavn preparation.
            if (saavn != null && flac != null && !flac.isCompleted) kotlinx.coroutines.withTimeoutOrNull(SAAVN_HOLD_MS) { flac.join() }
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (player.currentMediaItem?.localConfiguration?.uri != uri) { flac?.cancel(); return@launch }
            // JioSaavn plays unless a FLAC is already here to play instead; a FLAC search that
            // finished with nothing is exactly when JioSaavn is wanted.
            val flacReady = flac != null && flac.isCompleted && flac.getCompleted() != null
            if (saavn != null && !saavn.lossless && ExternalStreams.allowed(false) && !flacReady) {
                started()
                val left = player.duration - player.currentPosition
                if (player.duration > 0 && left < UPGRADE_MIN_REMAINING_MS) { flac?.cancel(); tell("Too close to the end of the song to switch"); return@launch }
                if (player.currentMediaItem?.localConfiguration?.uri == uri) swapToUpgrade(player, id, externalStreamUri(id, saavn.key),
                    superseded = { flac != null && flac.isCompleted && !flac.isCancelled && flac.getCompleted() != null }, quiet = quiet)
            }
            var lossless = flac?.await()
            // Came back empty only because add-ons erred (an HTTP 404 or 502, no answer):
            // those add-ons alone are asked again within seconds, the ones that answered
            // left be, and in the background, without "upgrading" coming back each time.
            var retries = 0
            while (lossless == null && flac != null && retries < LOSSLESS_RETRY_MS.size && ExternalStreams.missWasTransient(id)) {
                val wait = LOSSLESS_RETRY_MS[retries++]
                if (!asked) NerdStats.onUpgrade(null)
                delay(wait)
                if (player.currentMediaItem?.mediaId != id) return@launch
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS + wait) break
                lossless = ExternalStreams.find(item.toSong(), duration, beforePlayback = AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX,
                    losslessOnly = true)
            }
            // A FLAC is in hand, but some add-ons erred: they're asked again meanwhile, and a
            // better file from one of them takes over through [ExternalStreams.improved].
            if (lossless != null) retryErredAddons(item.toSong(), duration)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            // Still this song, maybe now on the JioSaavn stream switched to above.
            if (player.currentMediaItem?.mediaId != id) return@launch
            val playing = player.currentMediaItem?.localConfiguration?.uri ?: return@launch
            updateExternalStats()
            if (lossless != null && ExternalStreams.allowed(lossless.lossless) && !(lossless.lossless && ExternalStreams.slowHold())) {
                val existing = externalStreamKeyOf(selectedUri(playing))?.let { ExternalStreams.get(id, it) }
                if (existing?.lossless == true && com.opentune.data.addons.AddonResolver.qualityScore(lossless.bits, lossless.sampleRate, lossless.codec) <=
                    com.opentune.data.addons.AddonResolver.qualityScore(existing.bits, existing.sampleRate, existing.codec)) { tell("Already playing the best quality there is for this song"); return@launch }
                // The FLAC bridge prepares its own buffer while the current stream
                // plays. Do not wait up to six seconds for the lossy buffer first.
                if (player.currentMediaItem?.mediaId != id) return@launch
                val left = player.duration - player.currentPosition
                if (player.duration > 0 && left < UPGRADE_MIN_REMAINING_MS) { tell("Too close to the end of the song to switch"); return@launch }
                val candidates = ExternalStreams.alternatives(id).ifEmpty { listOf(lossless) }
                val ok = swapToBestAnswering(player, id, candidates, existing, quiet = quiet || (retries > 0 && !asked))
                if (!ok && player.currentMediaItem?.mediaId == id && !ExternalStreams.slowHold()) {
                    ExternalStreams.swapFailed(id, swapNotes.map { (provider, why) -> "$provider: $why" })
                    updateExternalStats()
                }
                swapped(ok)
                return@launch
            }
            if (externalStreamKeyOf(selectedUri(playing)) != null) { tell("Already playing the best quality there is for this song"); return@launch }
            if (isUpgradedUri(playing)) { tell("Already playing the best quality there is for this song"); return@launch }
            if (!force && !AppSettings.playback.value.qualityUpgrade) return@launch
            val found = withContext(Dispatchers.IO) { runCatching { StreamResolver.findUpgrade(id, force) }.getOrDefault(false) }
            if (player.currentMediaItem?.mediaId != id) return@launch
            if (!found) { tell("No better stream found; this is the best quality there is for this song"); return@launch }
            started()
            if (player.currentMediaItem?.mediaId != id) return@launch
            val left = player.duration - player.currentPosition
            if (player.duration > 0 && left < UPGRADE_MIN_REMAINING_MS) { tell("Too close to the end of the song to switch"); return@launch }
            swapped(swapToUpgrade(player, id))
        }
        val currentJob = upgradeJob
        currentJob?.invokeOnCompletion { if (upgradeJob === currentJob) NerdStats.onUpgrade(null) }
    }

    /**
     * The menu's way back: the playing song leaves the better stream an add-on
     * (or YouTube's own upgrade) gave it and returns to its original stream,
     * from where it stands, on the same swap the upgrade rides. The song is
     * held there afterwards (see [revertHold]), and the outcome is always
     * told: it was asked for.
     */
    private fun scheduleRevert() {
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        val id = videoIdOf(uri) ?: return
        // Video mode is a rendition the user picked, as with the upgrade.
        if (isVideoUri(uri) || isVideoOnlyUri(uri)) return
        val playing = selectedUri(uri)
        if (externalStreamKeyOf(playing) == null && !isUpgradedUri(playing)) {
            PlaybackRequests.report("This song is already on its original stream")
            return
        }
        holdRevert(id)
        upgradeAsked = false
        upgradeJob?.cancel()
        upgradeJob = scope.launch {
            val left = player.duration - player.currentPosition
            if (player.duration > 0 && left < UPGRADE_MIN_REMAINING_MS) {
                PlaybackRequests.report("Too close to the end of the song to switch")
                return@launch
            }
            val ok = switchStream(player, id, youtubeFallbackUri(id)) { false }
            if (player.currentMediaItem?.mediaId == id) {
                PlaybackRequests.report(
                    if (ok) "Back on the song's original stream"
                    else "The original stream didn't load in time, so this one keeps playing",
                )
            }
        }
        val currentJob = upgradeJob
        currentJob?.invokeOnCompletion { if (upgradeJob === currentJob) NerdStats.onUpgrade(null) }
    }

    /**
     * The safety net under the upgrade. Every few seconds while a song plays, with nothing
     * already at work on it: if a better stream is known for it than the one playing, or its
     * FLAC search never ran or came back empty only because servers erred, the upgrade runs
     * again, a few times a song at most. Skipping fast, a search cut short, a switch that
     * didn't load or a fallback all used to leave a song on a lower stream to its end, with
     * a verified FLAC on record.
     */
    private suspend fun guardQuality() {
        var song: String? = null
        var tries = 0
        var lastAt = 0L
        while (true) {
            delay(GUARD_EVERY_MS)
            val player = mediaSession?.player as? ExoPlayer ?: continue
            // Paused, there's nothing to guard until Play.
            if (!player.playWhenReady) playWhenReadyFlow(player).first { it }
            val item = player.currentMediaItem ?: continue
            val id = item.mediaId
            if (id in revertHold || id == tooSlowFor) continue
            val now = SystemClock.elapsedRealtime()
            if (id != song) { song = id; tries = 0; lastAt = now - GUARD_GAP_MS }
            if (!player.isPlaying || upgradeJob?.isActive == true || swappingTo != null || swapRamping || crossfade?.blending == true || castMirror?.active == true) continue
            if (!isYouTubeId(id) || Podcasts.isEpisode(id)) continue
            val raw = item.localConfiguration?.uri ?: continue
            if (raw.scheme == "file") continue
            // Video mode is a rendition the user picked: the guard leaves it
            // alone, as the upgrade search does, or it would swap the picture
            // out from under them once a better stream is known.
            if (isVideoUri(raw) || isVideoOnlyUri(raw)) continue
            if (startupToken(raw) != null && startupToken(raw)?.let { startupSelections[it]?.selected } == null) continue
            if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS + GUARD_EVERY_MS) continue
            if (tries >= GUARD_TRIES) continue
            val uri = selectedUri(raw)
            val playing = externalStreamKeyOf(uri)?.let { ExternalStreams.get(id, it) }
            fun score(r: ExternalStreams.Rendition) = com.opentune.data.addons.AddonResolver.qualityScore(r.bits, r.sampleRate, r.codec)
            val better = ExternalStreams.alternatives(id).filterNot { it.lossless && ExternalStreams.slowHold() }.filter { playing?.lossless != true || score(it) > score(playing) }
            val known = better.isNotEmpty()
            // A verified stream needs a handoff, not another catalog search or its retry backoff.
            if (player.currentPosition < if (known) UPGRADE_SETTLE_MS else GUARD_SETTLE_MS) continue
            if (now - lastAt < if (known) VERIFIED_RETRY_GAP_MS else GUARD_GAP_MS) continue
            val wanted = when {
                losslessWanted() && playing?.lossless == true -> better.isNotEmpty()
                losslessWanted() -> better.isNotEmpty() || ExternalStreams.missWasTransient(id) || !ExternalStreams.losslessSearched(id)
                ExternalStreams.allowed(false) -> playing == null && !isUpgradedUri(uri) && ExternalStreams.saavnFor(id) != null
                else -> false
            }
            if (!wanted) continue
            tries++
            lastAt = now
            Log.d(TAG, "Quality check for $id: ${if (better.isNotEmpty()) "a better verified stream is known" else "its search came to nothing"}; upgrading again (try $tries)")
            if (known) {
                upgradeAsked = false
                val job = scope.launch {
                    val switched = swapToBestAnswering(player, id, better, playing, quiet = true)
                    if (!switched && player.currentMediaItem?.mediaId == id && !ExternalStreams.slowHold()) {
                        ExternalStreams.swapFailed(id, swapNotes.map { (provider, why) -> "$provider: $why" })
                    }
                    updateExternalStats()
                }
                upgradeJob = job
                job.invokeOnCompletion { if (upgradeJob === job) NerdStats.onUpgrade(null) }
            } else scheduleUpgrade(quiet = true)
        }
    }

    /** Whether the song playing is on a verified lossless file that may still be played. */
    private fun playingAllowedLossless(): Boolean {
        val item = mediaSession?.player?.currentMediaItem ?: return false
        val key = item.localConfiguration?.uri?.let(::selectedUri)?.let(::externalStreamKeyOf) ?: return false
        val rendition = ExternalStreams.get(item.mediaId, key) ?: return false
        return rendition.lossless && ExternalStreams.allowed(true) && runCatching { ExternalStreams.resolve(item.mediaId, key) }.isSuccess
    }

    /** The background re-asking of add-ons that erred, for the song it's for; see [retryErredAddons]. */
    private var erredRetry: Pair<String, kotlinx.coroutines.Job>? = null

    /**
     * While [song] plays on the file found, the add-ons that erred in its search are
     * asked again, alone, a few times a little apart, in the background: a better file
     * from one of them is switched to through [ExternalStreams.improved].
     */
    private fun retryErredAddons(song: com.opentune.data.model.Song, duration: Long) {
        if (!ExternalStreams.hasErred(song.videoId)) return
        if (erredRetry?.let { it.first == song.videoId && it.second.isActive } == true) return
        erredRetry?.second?.cancel()
        erredRetry = song.videoId to scope.launch {
            for (wait in ERRED_RETRY_MS) {
                delay(wait)
                val player = mediaSession?.player as? ExoPlayer ?: return@launch
                if (player.currentMediaItem?.mediaId != song.videoId) return@launch
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) return@launch
                val asked = runCatching { withContext(Dispatchers.IO) { ExternalStreams.retryErred(song, duration) } }.getOrDefault(true)
                if (!asked) return@launch
            }
        }
    }

    /**
     * Readies the songs coming up while this one plays, with Preload upcoming songs on, so each
     * starts on the best found instead of on YouTube and switching mid-song: JioSaavn for the
     * next three (or as many as Preload more songs asks, with the first seconds of their audio;
     * see [PreloadSteps.reach]), and for the nearest [PREFETCH_LOSSLESS_AHEAD] their FLAC as well,
     * found ahead and started on when the song is reached (ExoPlayer opens the next song early,
     * so its file may begin downloading before it plays). With the
     * setting off, nothing is looked up or fetched for a song before it plays: the playing song
     * still moves onto its FLAC once it's sounding (see [scheduleUpgrade]). Local, server and
     * downloaded songs are left alone.
     */
    private fun prefetchAhead() {
        val player = mediaSession?.player as? ExoPlayer ?: return
        val preload = AppSettings.playback.value.preloadUpcoming
        val upcoming = upcomingItems(player)
        val plan = planQueue(player, upcoming)
        val songs = upcoming.map { it.toSong() }
        val wanted = aheadPlanned(
            songs, preload,
            // While the connection is too slow for lossless none is looked for, and it is again once that's over.
            allowed = SourceRegistry.eligible().mapTo(HashSet()) { it.tier }.apply { if (ExternalStreams.slowHold()) remove(SourceTier.LOSSLESS) },
            at = plan.sources,
        ) { song ->
            val uri = upcoming.firstOrNull { it.mediaId == song.videoId }?.localConfiguration?.uri
            isYouTubeId(song.videoId) && !Podcasts.isEpisode(song.videoId) && uri?.scheme != "file"
        }
        losslessAhead = wanted.filter { it.lossless }.mapTo(HashSet()) { it.id }
        aheadLookups.update(wanted, keep = player.currentMediaItem?.mediaId)
        if (preload) PreloadPlanner.queueLyrics(songs.filterIndexed { i, s -> i in plan.lyrics && isYouTubeId(s.videoId) })
        // Preload more songs: the first seconds of the songs after the next (see PreloadPlanner.queueAudio).
        PreloadPlanner.queueAudio(if (!preload) emptyList() else upcoming.filterIndexed { i, item ->
            i in plan.audio && isYouTubeId(item.mediaId) && !Podcasts.isEpisode(item.mediaId) && item.localConfiguration?.uri?.scheme != "file"
        }.map { it.toSong() })
        PreloadPlanner.poke()
    }

    /** The songs after the one playing, as far as the queue's preload reaches; none with Preload upcoming songs off. */
    private fun upcomingItems(player: ExoPlayer): List<MediaItem> {
        val pb = AppSettings.playback.value
        if (!pb.preloadUpcoming) return emptyList()
        val reach = maxOf(PreloadSteps.reach(pb.preloadMore, pb.preloadMoreCount), PREFETCH_LOSSLESS_AHEAD)
        return player.upcomingPlayOrder(reach + 1).drop(1).map { player.getMediaItemAt(it) }
    }

    /** What's readied for the songs ahead now (see [planQueue]). */
    @Volatile private var queuePlan = QueuePlan.NONE

    /**
     * Works out what's readied for the songs ahead, by how likely each is to be heard
     * ([PlayChance]): their JioSaavn and FLAC lookups, their stream addresses, their lyrics, and
     * how much of the next song ExoPlayer loads. Its buffer is set here when it changes.
     */
    private fun planQueue(player: ExoPlayer, upcoming: List<MediaItem> = upcomingItems(player)): QueuePlan {
        val pb = AppSettings.playback.value
        val plan = if (!pb.preloadUpcoming) QueuePlan.NONE else {
            val liked = LibraryStore.liked.value
            val history = PreloadHistory.gathered() ?: PreloadHistory.of(History.records.value, liked) { liked.mapTo(HashSet()) { it.videoId } }
            val chances = upcoming.mapIndexed { i, item ->
                val song = item.toSong()
                PlayChance.inQueue(i, item.queueTier, history.of(song.videoId, song.artist))
            }
            val more = if (pb.preloadMore) PreloadSteps.reach(true, pb.preloadMoreCount) else 0
            PreloadSteps.forQueue(chances, unmetered = unmeteredAndFree(), boost = pb.preloadBoostOnWifi, more = more).also { plan ->
                if (plan != queuePlan) com.opentune.data.DebugLog.d("Preload", "Queue ahead: chances " +
                        chances.joinToString(" ") { "%.2f".format(it) } + "; " + plan.sources.entries.joinToString(", ") { (tier, at) -> "$tier at ${at.sorted()}" } + ", " +
                        "addresses at ${plan.warm.sorted()}, lyrics at ${plan.lyrics.sorted()}, audio at ${plan.audio.sorted()}, next song's buffer ${plan.nextBufferUs / 1_000_000} s")
            }
        }
        val bufferChanged = plan.nextBufferUs != queuePlan.nextBufferUs
        queuePlan = plan
        if (bufferChanged && plan.nextBufferUs > 0) player.preloadConfiguration = ExoPlayer.PreloadConfiguration(plan.nextBufferUs)
        return plan
    }

    /** The song cache the player reads through, for [preloadHost] to fetch the start of a song into. */
    private var preloadCache: androidx.media3.datasource.cache.CacheDataSource.Factory? = null

    /** What [PreloadPlanner] needs of the player: whether the song playing needs the connection, and the song cache. */
    private val preloadHost = object : PreloadPlanner.Host {
        override suspend fun holds(): Boolean = withContext(Dispatchers.Main) {
            val p = mediaSession?.player as? ExoPlayer ?: return@withContext false
            val item = p.currentMediaItem ?: return@withContext false
            val token = item.localConfiguration?.uri?.let(::startupToken)
            val duration = p.duration
            PreloadGate.holds(
                choosing = token != null && startupSelections[token]?.selected == null,
                buffering = p.playbackState == Player.STATE_BUFFERING && p.playWhenReady,
                playing = p.isPlaying,
                aheadMs = p.totalBufferedDuration,
                remainingMs = if (duration == C.TIME_UNSET) Long.MAX_VALUE else duration - p.currentPosition,
                slow = AppSettings.videoCeilingKbps() < PreloadGate.SLOW_KBPS * 7 / 10,
            )
        }

        override suspend fun playing(): Boolean = withContext(Dispatchers.Main) {
            (mediaSession?.player as? ExoPlayer)?.let { it.isPlaying || it.playWhenReady } == true
        }

        override suspend fun queued(): Set<String> = withContext(Dispatchers.Main) {
            val p = mediaSession?.player ?: return@withContext emptySet()
            (0 until p.mediaItemCount).mapTo(HashSet()) { p.getMediaItemAt(it).mediaId }
        }

        override fun keptWhole(videoId: String): Boolean {
            val cache = preloadCache?.cache ?: return false
            return cacheKeyOf(streamUri(videoId, false))?.let { AudioCache.holdsWhole(cache, it) } == true
        }

        override suspend fun fetchStart(song: com.opentune.data.model.Song, bytes: Long): Long {
            val factory = preloadCache ?: return 0L
            val id = song.videoId
            // The source the song would start on (see StartupSelection): JioSaavn found for it, or YouTube.
            val saavn = AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX || ExternalStreams.allowed(false)
            val rendition = if (saavn) ExternalStreams.cached(id)?.takeIf { !it.lossless && it.mimeType == null } else null
            val uri = rendition?.let { externalStreamUri(id, it.key) } ?: streamUri(id, false)
            val spec = androidx.media3.datasource.DataSpec.Builder().setUri(uri).setPosition(0).setLength(bytes).build()
            var got = 0L
            val writer = androidx.media3.datasource.cache.CacheWriter(factory.createDataSource(), spec, null) { _, cachedBytes, _ -> got = cachedBytes }
            return withContext(Dispatchers.IO) {
                try {
                    kotlinx.coroutines.runInterruptible { writer.cache() }
                } catch (e: CancellationException) {
                    writer.cancel()
                    throw e
                }
                got
            }
        }
    }

    /** Preload upcoming songs turned off: the lookups for songs ahead are called off. */
    private fun stopReadyingAhead() {
        losslessAhead = emptySet()
        aheadLookups.cancelAll()
    }

    /**
     * The song the player is on, kept as it changes (before its source is opened) for the source
     * choice, which runs on ExoPlayer's loading thread and can't ask the player itself.
     */
    @Volatile private var nowPlayingId: String? = null

    /** The songs ahead readied in lossless (see [prefetchAhead]), which may start on their FLAC when opened early. */
    @Volatile private var losslessAhead: Set<String> = emptySet()

    /** The lookups for the songs ahead; a couple at a time, see [AheadLookups]. */
    private val aheadLookups by lazy {
        AheadLookups(scope, PREFETCH_SETTLE_MS, PREFETCH_AT_ONCE, Dispatchers.IO) { song, tiers ->
            readyAhead(song, tiers)
        }
    }

    /**
     * Gets [song] ready to start in its best quality: each source tier that
     * wants it is prepared independently. Their files aren't read again
     * here: the search read each one's start to verify it, and reading it once
     * more for every song ahead only used up the file servers' patience.
     */
    private suspend fun readyAhead(song: com.opentune.data.model.Song, tiers: Set<SourceTier>) {
        val blocks = ArrayList<suspend () -> Unit>()
        if (SourceTier.LOSSLESS in tiers && SourceRegistry.eligible(SourceTier.LOSSLESS).isNotEmpty()) blocks += {
            awaitForegroundLookup(song.videoId, { ExternalStreams.playingVideoId }, ExternalStreams::awaitingFirstLossless)
            val found = ExternalStreams.find(song, song.durationMillis(), beforePlayback = true, losslessOnly = true)
            if (found?.lossless == true) withContext(Dispatchers.Main) { startAheadOnLossless(song.videoId) }
        }
        // The high-bitrate source is readied for every song ahead, as it always was: its lookup
        // is cheap, and it joins the one the song's own start would run anyway.
        if (SourceRegistry.eligible(SourceTier.HIGH_BITRATE).isNotEmpty()) blocks += {
            ExternalStreams.findJioSaavn(song, song.durationMillis())
        }
        prefetchExternalSources(blocks)
    }

    /** How a queue item with [uri] was opened, for [aheadToStartOnFlac]. */
    private fun openedAs(uri: Uri?): AheadOpened {
        if (uri == null) return AheadOpened.NOT_YET
        if (externalStreamKeyOf(uri) != null) return AheadOpened.EXTERNAL
        val selected = startupToken(uri)?.let { startupSelections[it]?.selected } ?: return AheadOpened.NOT_YET
        return if (externalStreamKeyOf(selected) != null) AheadOpened.EXTERNAL else AheadOpened.YOUTUBE
    }

    /** Startup tokens of songs ahead already looked up again by [lookAgainPreloaded]. */
    private val lookedAgain = ConcurrentHashMap.newKeySet<String>()

    /**
     * A song ahead, readied in lossless, preloaded on YouTube with no FLAC on record: none found
     * yet, or the one found when the song before it began has expired (they're kept five minutes,
     * and a long song outlasts that). Its search goes out again, so a FLAC found still starts it,
     * through [startAheadOnLossless], instead of it starting on YouTube and switching mid-song.
     */
    private fun lookAgainPreloaded(token: String, item: MediaItem) {
        val player = mediaSession?.player as? ExoPlayer ?: return
        val id = item.mediaId
        if (lookedAgain.size > 256) lookedAgain.clear()
        if (!lookAgainForFlac(playing = player.currentMediaItem?.mediaId == id,
                ahead = AppSettings.playback.value.preloadUpcoming && id in losslessAhead,
                losslessAllowed = losslessWanted(),
                firstForThisOpening = token !in lookedAgain, searching = aheadLookups.looking(id))) return
        lookedAgain += token
        aheadLookups.again(item.toSong())
    }

    /**
     * A song ahead whose FLAC turned up after ExoPlayer had already preloaded it. Preloading
     * opens the next song's source while this one plays (with the song cache, often within
     * its first seconds) and [StartupSelection] fixes the source at that moment, so the song
     * would start on YouTube and then switch to the FLAC mid-song, which is heard. Pointed at
     * the FLAC while it still waits, it starts on it instead and nothing switches.
     */
    private fun startAheadOnLossless(id: String) {
        val player = mediaSession?.player as? ExoPlayer ?: return
        if (!AppSettings.playback.value.preloadUpcoming || id !in losslessAhead) return
        if (crossfade?.blending == true || !losslessWanted()) return
        // The same files StartupSelection would start the song on, had it been asked now.
        val rendition = ExternalStreams.cached(id)?.takeIf { it.lossless && it.mimeType == null } ?: return
        val indices = player.upcomingPlayOrder().drop(1).take(PREFETCH_LOSSLESS_AHEAD)
        val ahead = indices.map { index ->
            val item = player.getMediaItemAt(index)
            item.mediaId to openedAs(item.localConfiguration?.uri)
        }
        for (position in aheadToStartOnFlac(id, ahead)) {
            val index = indices[position]
            val item = player.getMediaItemAt(index)
            Log.d(TAG, "Song ahead $id was preloaded on YouTube; starting it on ${rendition.label} instead")
            player.replaceMediaItem(index, item.buildUpon().setUri(externalStreamUri(id, rendition.key)).setMimeType(rendition.mimeType).build())
        }
    }

    /**
     * Moves [id] onto the best of [candidates] (verified files of the same
     * recording) that actually serves its audio. All of them are pinged at
     * once; the song moves onto the best that has answered, and again onto a
     * better one that answers after, so a source that verified but won't
     * hand over its stream never keeps another from playing. A file whose
     * stream doesn't load is passed over for the next. True if it moved at all.
     */
    private suspend fun swapToBestAnswering(
        player: ExoPlayer,
        id: String,
        candidates: List<ExternalStreams.Rendition>,
        current: ExternalStreams.Rendition?,
        quiet: Boolean = false,
    ): Boolean {
        // A verified file whose stream didn't load in time often does a few seconds later, once
        // its server has it ready: tried again soon, in the background, rather than left till the next song.
        swapNotes.clear()
        repeat(SWAP_ROUNDS) { round ->
            if (round > 0) {
                if (!upgradeAsked) NerdStats.onUpgrade(null)
                delay(SWAP_ROUND_GAP_MS)
                if (player.currentMediaItem?.mediaId != id) return false
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) return false
            }
            if (swapRound(player, id, candidates, current, quiet || round > 0)) return true
        }
        return false
    }

    private suspend fun swapRound(
        player: ExoPlayer,
        id: String,
        candidates: List<ExternalStreams.Rendition>,
        current: ExternalStreams.Rendition?,
        quiet: Boolean,
    ): Boolean = kotlinx.coroutines.coroutineScope {
        fun score(r: ExternalStreams.Rendition) = com.opentune.data.addons.AddonResolver.qualityScore(r.bits, r.sampleRate, r.codec)
        var playing = if (current?.lossless == true) score(current) else -1L
        val upgrades = candidates.filter { score(it) > playing || current?.lossless != true }
        if (upgrades.isEmpty()) return@coroutineScope false
        val answers = kotlinx.coroutines.channels.Channel<ExternalStreams.Rendition?>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val pings = upgrades.map { r ->
            launch(Dispatchers.IO) {
                // Verified moments ago, its server is known to answer: loaded at once, not read again first.
                val failure = if (ExternalStreams.verifiedRecently(r)) null else pingFailure(ExternalStreams.urlOf(r))
                if (failure != null) swapNotes[r.provider] = failure
                answers.send(r.takeIf { failure == null })
            }
        }
        var waiting = pings.size
        var moved = false
        val pending = mutableListOf<ExternalStreams.Rendition>()
        fun take(r: ExternalStreams.Rendition?) { waiting--; if (r != null) pending += r }
        try {
            while (true) {
                if (pending.isEmpty()) {
                    if (waiting == 0) break
                    take(answers.receive())
                }
                // Whatever else has answered meanwhile is weighed too: the best of them goes first.
                while (true) {
                    val more = answers.tryReceive()
                    if (!more.isSuccess) break
                    take(more.getOrNull())
                }
                val best = pending.maxByOrNull(::score) ?: continue
                pending.remove(best)
                if (moved && score(best) <= playing) { pending.clear(); continue }
                if (player.currentMediaItem?.mediaId != id) break
                if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) break
                // The song stalled on one while this was looking for a better one.
                if (best.lossless && !best.picked && ExternalStreams.slowHold()) break
                if (swapToUpgrade(player, id, externalStreamUri(id, best.key), quiet = quiet)) {
                    moved = true
                    playing = score(best)
                    updateExternalStats()
                    pending.removeAll { score(it) <= playing }
                } else {
                    swapNotes[best.provider] = loadFailure ?: "its stream didn't load"
                    Log.w(TAG, "${best.provider}'s stream for $id didn't load (${swapNotes[best.provider]}); trying the next verified source")
                }
            }
        } finally {
            pings.forEach { it.cancel() }
        }
        moved
    }

    /** Why [url] couldn't be read from, or null when its start came back. */
    private suspend fun pingFailure(url: String): String? = try {
        when (kotlinx.coroutines.withTimeoutOrNull(PING_LIMIT_MS) { com.opentune.data.addons.AddonHttp.bytes(url, PING_BYTES, true).isNotEmpty() }) {
            true -> null
            false -> "its file came back empty"
            null -> com.opentune.i18n.Tr.f("its server didn't answer in {0} s", PING_LIMIT_MS / 1000)
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (e: com.opentune.data.addons.AddonHttp.Failure) { com.opentune.i18n.Tr.f("its server answered HTTP {0}", e.status) }
    catch (_: Exception) { "its server couldn't be reached" }

    /** Why each verified source a switch tried didn't take, by provider, for the pipeline report. */
    private val swapNotes = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Whether what [p] has opened for [item], from an add-on or JioSaavn, is a preview rather than the song (see [CutShort]). */
    private fun previewOnly(p: Player, item: MediaItem): Boolean =
        item.localConfiguration?.uri?.let(::selectedUri)?.let(::externalStreamKeyOf) != null &&
            CutShort.isPreview(item.toSong().durationMillis(), p.duration)

    /** Why the last stream [prebuffer] or the bridge tried didn't load. */
    private var loadFailure: String? = null

    /** What went wrong on [p], which was asked to load from [from]: an error, or how little arrived in time. */
    private fun whyNotLoaded(p: ExoPlayer, from: Long): String {
        val error = p.playerError
        if (error != null) {
            var cause: Throwable? = error
            while (cause != null) {
                if (cause is androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException) return com.opentune.i18n.Tr.f("its server answered HTTP {0}", cause.responseCode)
                cause = cause.cause
            }
            return com.opentune.i18n.Tr.f("playback error ({0})", error.errorCodeName.removePrefix("ERROR_CODE_").lowercase().replace('_', ' '))
        }
        if (p.currentMediaItem?.let { previewOnly(p, it) } == true) return "it has only a preview of this song"
        if (p.playbackState == Player.STATE_ENDED) return "its stream ended as soon as it started"
        val got = (p.bufferedPosition - from).coerceAtLeast(0L) / 1000
        return com.opentune.i18n.Tr.f("only {0}s of audio arrived in {1}s", got, AUDITION_TIMEOUT_MS / 1000)
    }

    /** Builds the silent player [prebuffer] loads an upgrade with; set in [onCreate]. */
    private var auditionPlayer: (() -> ExoPlayer)? = null

    /**
     * Loads [item] on a silent player from a little ahead of where [main] is,
     * until enough past [main]'s position is fetched to cover the swap, so the
     * swapped-in stream plays from the cache rather than the network. False
     * when the stream fails, ends, or doesn't fill in time: then there's no swap.
     */
    private suspend fun prebuffer(main: ExoPlayer, item: MediaItem, superseded: () -> Boolean): Boolean {
        val make = auditionPlayer ?: return true
        val audition = make()
        loadFailure = null
        val from = main.currentPosition + AUDITION_LEAD_MS
        return try {
            audition.setMediaItem(item)
            audition.seekTo(from)
            audition.prepare()
            val result = kotlinx.coroutines.withTimeoutOrNull(AUDITION_TIMEOUT_MS) {
                awaitUpgradeBuffer(
                    superseded = superseded,
                    invalid = { audition.playerError != null || audition.playbackState == Player.STATE_ENDED || previewOnly(audition, item) || main.currentMediaItem?.mediaId != item.mediaId },
                    ready = {
                        val covered = audition.bufferedPosition >= main.currentPosition + AUDITION_AHEAD_MS ||
                                (audition.duration > 0 && audition.bufferedPosition >= audition.duration - 500)
                        audition.playbackState == Player.STATE_READY && covered
                    },
                )
            }
            (result == UpgradeBufferResult.READY).also {
                if (!it && result != UpgradeBufferResult.SUPERSEDED && main.currentMediaItem?.mediaId == item.mediaId) loadFailure = whyNotLoaded(audition, from)
            }
        } finally {
            audition.release()
            // Let the cache's lock on what it wrote go before the main player reads it.
            delay(250)
        }
    }

    /** Moves [player]'s volume to [to] over [ms], in small steps. */
    private suspend fun rampVolume(player: ExoPlayer, to: Float, ms: Long) {
        val from = player.volume
        val steps = 8
        for (i in 1..steps) {
            player.volume = from + (to - from) * i / steps
            delay(ms / steps)
        }
    }

    /**
     * Swaps the playing song onto its better stream without a stall: the new
     * stream is fetched ahead by [prebuffer], the volume dips for a moment to
     * hide the seam, and the song carries on from where it was. Returns
     * whether it swapped.
     */
    private suspend fun swapToUpgrade(
        player: ExoPlayer, id: String, uri: android.net.Uri = youtubeFallbackUri(id, upgraded = true),
        superseded: () -> Boolean = { false },
        /** A background retry: the switch happens without "upgrading" showing. */
        quiet: Boolean = false,
    ): Boolean {
        if (superseded()) return false
        if (!quiet) NerdStats.onUpgrade(id)
        return try {
            // Done: a note from an earlier try that it couldn't be is no longer true.
            switchStream(player, id, uri, superseded).also { if (it) ExternalStreams.swapSucceeded(id) }
        } finally {
            if (!upgradeAsked && upgradeJob?.isActive != true) NerdStats.onUpgrade(null)
        }
    }

    /** Whether the running upgrade was asked for from the menu, so "upgrading" stays up through all of it. */
    private var upgradeAsked = false

    /**
     * Songs the listener put back on their original stream from the menu. The
     * quality guard and the automatic upgrade leave them there; asking for the
     * upgrade again from the menu is what lifts a song out. Session-only, and
     * capped oldest-first so the set can never grow without bound.
     */
    @Volatile private var revertHold: Set<String> = emptySet()

    private fun holdRevert(id: String) {
        val next = LinkedHashSet(revertHold)
        next += id
        while (next.size > REVERT_HOLD_MAX) next.remove(next.first())
        revertHold = next
    }

    /** What [uri] plays, for the log: the external source's label, or YouTube's better stream. */
    private fun streamName(id: String, uri: android.net.Uri): String =
        externalStreamKeyOf(uri)?.let { ExternalStreams.get(id, it)?.label } ?: "YouTube's better stream"

    private suspend fun switchStream(player: ExoPlayer, id: String, uri: android.net.Uri, superseded: () -> Boolean): Boolean {
        Log.d(TAG, "Switching $id to ${streamName(id, uri)}${if (player.isPlaying) "" else " (not playing yet, so without the bridge)"}")
        val index = player.currentMediaItemIndex
        val item = player.currentMediaItem?.takeIf { it.mediaId == id } ?: return false
        var bridged = false
        item.localConfiguration?.uri?.let(::selectedUri)?.let { beforeSwap = id to it }
        val next = item.buildUpon().setUri(uri).setMimeType(externalStreamKeyOf(uri)?.let { ExternalStreams.get(id, it)?.mimeType }).build()
        loadFailure = null
        // The spinner holds off while the stream switches (see PlayerConnection.refreshLoading).
        PlaybackRequests.switchingStream = true
        return try {
            performUpgradeHandoff(
                bridge = {
                    bridged = player.isPlaying && !BitPerfectUsb.active
                    if (bridged) bridgedSwap(player, index, id, next, superseded) else UpgradeBridgeResult.UNAVAILABLE
                },
                stillCurrent = {
                    !superseded() && player.currentMediaItemIndex == index && player.currentMediaItem?.mediaId == id &&
                            player.currentMediaItem?.localConfiguration?.uri == item.localConfiguration?.uri && crossfade?.blending != true
                },
                prebuffer = { prebuffer(player, next, superseded) },
                replace = {
                    // Started while the better stream loaded: the plain swap would leave it silent, for seconds.
                    if (!bridged && player.isPlaying && !BitPerfectUsb.active) when (bridgedSwap(player, index, id, next, superseded)) {
                        UpgradeBridgeResult.COMPLETED -> true
                        UpgradeBridgeResult.ABORTED -> false
                        UpgradeBridgeResult.READY_FOR_REPLACEMENT, UpgradeBridgeResult.UNAVAILABLE -> replaceUpgrade(player, index, id, next)
                    } else replaceUpgrade(player, index, id, next)
                },
            )
        } finally {
            PlaybackRequests.switchingStream = false
            PlaybackRequests.switchEndedAt = SystemClock.elapsedRealtime()
        }
    }

    private suspend fun replaceUpgrade(player: ExoPlayer, index: Int, id: String, next: MediaItem): Boolean {
        val original = player.currentMediaItem ?: return false
        // The queue may have moved on, or a blend begun, while it loaded.
        if (player.currentMediaItemIndex != index || player.currentMediaItem?.mediaId != id || crossfade?.blending == true) return false
        val smooth = player.isPlaying && !BitPerfectUsb.active
        // Outside a blend (ruled out above) the main player plays at full level.
        val level = 1f
        swapRamping = smooth
        try {
            if (smooth) rampVolume(player, 0f, SWAP_DIP_MS)
            // Skipped during the dip: the swap would bring the last song back.
            if (player.currentMediaItemIndex != index || player.currentMediaItem?.mediaId != id) return false
            val position = player.currentPosition
            // Through the switch the song is silent but carries on; the lyrics carry on with it.
            if (smooth) {
                val at = SystemClock.elapsedRealtime()
                PlaybackRequests.soundingPosition = { position + (SystemClock.elapsedRealtime() - at) }
            }
            swappingTo = id
            // If the player updates the item in place there's no transition to clear this.
            scope.launch { delay(2_000); if (swappingTo == id) swappingTo = null }
            player.swapStream(index, next)
            applyLoudness()
            if (player.currentMediaItemIndex != index || player.currentPosition < position - 1_000) player.seekTo(index, position)
            if (!awaitUpgradeReady(player, next)) {
                restoreFailedUpgrade(player, index, original, next, position)
                return false
            }
            PlaybackRequests.soundingPosition = null
            if (smooth) rampVolume(player, level, SWAP_RISE_MS)
            // Only now does the label say the better quality: it's what's heard.
            updateExternalStats()
            Log.d(TAG, "Swapped $id to ${streamName(id, next.localConfiguration!!.uri)} at ${position}ms")
            return true
        } finally {
            PlaybackRequests.soundingPosition = null
            swapRamping = false
            // Cancelled or failed between the dip and the rise: never leave the music silent.
            if (smooth && crossfade?.blending != true && player.volume < level) player.volume = level
        }
    }

    /** Do not report a queue URI change as success before the new stream is decoding. */
    private suspend fun awaitUpgradeReady(player: ExoPlayer, next: MediaItem): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(BRIDGE_CATCH_UP_MS) {
            val uri = next.localConfiguration?.uri
            val lossless = uri?.let(::externalStreamKeyOf)?.let { ExternalStreams.get(next.mediaId, it)?.lossless } == true
            while (true) {
                if (player.currentMediaItem?.mediaId != next.mediaId ||
                    player.currentMediaItem?.localConfiguration?.uri != uri || player.playerError != null ||
                    player.playbackState == Player.STATE_ENDED) return@withTimeoutOrNull false
                if (player.playbackState == Player.STATE_READY && !player.atRest()) {
                    val codec = player.audioFormat?.sampleMimeType
                    if (upgradeFormatReady(lossless, codec)) return@withTimeoutOrNull true
                }
                delay(30)
            }
            @Suppress("UNREACHABLE_CODE") false
        } == true

    private fun restoreFailedUpgrade(player: ExoPlayer, index: Int, original: MediaItem, attempted: MediaItem, position: Long) {
        loadFailure = "the main player did not start decoding the requested stream"
        // Never overwrite a user skip or the error listener's newer fallback.
        if (player.currentMediaItemIndex == index && player.currentMediaItem?.mediaId == original.mediaId &&
            player.currentMediaItem?.localConfiguration?.uri == attempted.localConfiguration?.uri) {
            swappingTo = original.mediaId
            scope.launch { delay(2_000); if (swappingTo == original.mediaId) swappingTo = null }
            player.swapStream(index, original)
            player.seekTo(index, position)
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
        }
        updateExternalStats()
    }

    /** True while a swap has the volume dipped, so nothing else puts it back mid-ramp. */
    private var swapRamping = false

    /**
     * The swap with nothing to hear: a second player (the "bridge") loads the
     * better stream ahead, starts it silently in step with the song, and takes
     * the sound over in a short crossfade. The main player changes streams
     * while silent, catches up with the bridge, and takes the sound back the
     * same way. Its rebuffering after the change happens while the bridge is
     * the one sounding, so no gap or dip reaches the ears.
     *
     * One that stays a little out of step takes over with a small step in the song, never a silence.
     * A failed load moves to the next verified candidate instead of loading the same file twice.
     */
    private suspend fun bridgedSwap(player: ExoPlayer, index: Int, id: String, next: MediaItem, superseded: () -> Boolean): UpgradeBridgeResult {
        val make = auditionPlayer ?: return UpgradeBridgeResult.UNAVAILABLE
        val original = player.currentMediaItem?.takeIf { it.mediaId == id } ?: return UpgradeBridgeResult.ABORTED
        val bridge = make()
        swapRamping = true
        var handedOver = false
        // While the bridge is what's heard, it pauses and seeks with the player the listener controls.
        // [moving]: the seeks made here to catch up with it aren't the listener's.
        var ownMove = false
        fun moving(act: () -> Unit) { ownMove = true; try { act() } finally { ownMove = false } }
        val follow = object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { bridge.playWhenReady = playWhenReady }
            override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                if (ownMove || reason != Player.DISCONTINUITY_REASON_SEEK || newPosition.mediaItem?.mediaId != id) return
                // Put back on another stream where it stood (see recover): not a move either.
                if (kotlin.math.abs(newPosition.positionMs - bridge.currentPosition) > BRIDGE_STEP_MAX_MS) bridge.seekTo(newPosition.positionMs)
            }
        }
        try {
            if (player.audioSessionId != C.AUDIO_SESSION_ID_UNSET) bridge.setAudioSessionId(player.audioSessionId)
            bridge.playbackParameters = player.playbackParameters
            // Skipping silence as the main player does, or at the hand-back the two copies are apart.
            bridge.skipSilenceEnabled = player.skipSilenceEnabled
            bridge.setMediaItem(next)
            val from = player.currentPosition + AUDITION_LEAD_MS
            bridge.seekTo(from)
            bridge.prepare()
            val prepared = kotlinx.coroutines.withTimeoutOrNull(AUDITION_TIMEOUT_MS) {
                awaitUpgradeBuffer(
                    superseded = superseded,
                    invalid = { bridge.playerError != null || bridge.playbackState == Player.STATE_ENDED || previewOnly(bridge, next) || player.currentMediaItem?.mediaId != id },
                    ready = {
                        val covered = bridge.bufferedPosition >= player.currentPosition + AUDITION_AHEAD_MS ||
                                (bridge.duration > 0 && bridge.bufferedPosition >= bridge.duration - 500)
                        bridge.playbackState == Player.STATE_READY && covered
                    },
                )
            }
            if (prepared == UpgradeBufferResult.SUPERSEDED || superseded()) return UpgradeBridgeResult.ABORTED
            val loaded = prepared == UpgradeBufferResult.READY
            if (!loaded) {
                if (player.currentMediaItem?.mediaId == id) loadFailure = whyNotLoaded(bridge, from)
                Log.w(TAG, "The better stream for $id didn't load ($loadFailure); trying another verified source")
                return UpgradeBridgeResult.ABORTED
            }
            // The queue may have moved on or a blend begun while it loaded.
            if (player.currentMediaItemIndex != index || player.currentMediaItem?.mediaId != id || crossfade?.blending == true) return UpgradeBridgeResult.ABORTED
            // Paused while it loaded: the plain swap needs no bridge.
            if (!player.isPlaying) return UpgradeBridgeResult.READY_FOR_REPLACEMENT

            // 1. The bridge plays, silent, in step with the song as it is heard now.
            bridge.volume = 0f
            bridge.playWhenReady = true
            val alignment = lineUp(follower = bridge, leader = player, sought = false) { bridge.seekTo(it) }
            if (superseded()) return UpgradeBridgeResult.ABORTED
            if (player.currentMediaItemIndex != index || player.currentMediaItem?.mediaId != id ||
                player.currentMediaItem?.localConfiguration?.uri != original.localConfiguration?.uri || crossfade?.blending == true
            ) return UpgradeBridgeResult.ABORTED
            if (!player.isPlaying) return UpgradeBridgeResult.READY_FOR_REPLACEMENT
            if (alignment == UpgradeAlignment.SEEK) {
                // Never the plain swap while the song plays: it is silent until the new stream has loaded
                // again, for seconds. A small step in the song is taken instead, or the switch is left.
                val off = bridge.currentPosition - player.currentPosition
                Log.w(TAG, "The better stream for $id is ${off}ms out of step with the song")
                if (!bridge.isPlaying || kotlin.math.abs(off) > BRIDGE_STEP_MAX_MS) {
                    loadFailure = "it couldn't be lined up with the song"
                    return UpgradeBridgeResult.ABORTED
                }
            }
            // 2. The sound moves onto it. From here the bridge is what's heard, so it's
            // also where the lyrics and seek bar read the song's position.
            PlaybackRequests.soundingPosition = { bridge.currentPosition }
            player.addListener(follow)
            if (alignment == UpgradeAlignment.BLEND) crossfadeVolumes(from = player, to = bridge, BRIDGE_FADE_MS)
            else {
                rampVolume(player, 0f, BRIDGE_CUT_MS)
                rampVolume(bridge, 1f, BRIDGE_CUT_MS)
            }
            handedOver = true
            // Skipped during the fade: the swap would bring the last song back.
            if (player.currentMediaItemIndex != index || player.currentMediaItem?.mediaId != id) return UpgradeBridgeResult.ABORTED

            // 3. Silent now, the main player changes streams and catches up with the bridge.
            swappingTo = id
            scope.launch { delay(4_000); if (swappingTo == id) swappingTo = null }
            moving {
                player.swapStream(index, next)
                applyLoudness()
                player.seekTo(index, bridge.currentPosition + BRIDGE_SEEK_LEAD_MS)
            }
            // Lined up within a few milliseconds, or the two would be heard as an echo.
            suspend fun line() = lineUp(follower = player, leader = bridge, sought = true) { at -> moving { player.seekTo(index, at) } } == UpgradeAlignment.BLEND
            var switched = awaitUpgradeReady(player, next)
            var aligned = switched && line()
            // The last seek of the lining up may still be loading.
            if (switched) switched = awaitUpgradeReady(player, next)
            if (!switched) {
                // Back on the stream it had, which has to load again: the bridge plays on until it has.
                moving { restoreFailedUpgrade(player, index, original, next, bridge.currentPosition) }
                aligned = awaitSongReady(player, id) && line()
                awaitSongReady(player, id)
                if (player.currentMediaItem?.mediaId != id) return UpgradeBridgeResult.ABORTED
            }

            // 4. The sound comes back to the main player, now on the better stream: blended
            // when the two play the same moment, otherwise one out before the other comes
            // in, so two copies of the song are never heard at once out of step.
            if (aligned) crossfadeVolumes(from = bridge, to = player, BRIDGE_FADE_MS)
            else {
                Log.w(TAG, "Main player for $id didn't line up with the bridge; handing back without a blend")
                rampVolume(bridge, 0f, BRIDGE_CUT_MS)
                rampVolume(player, 1f, BRIDGE_CUT_MS)
            }
            PlaybackRequests.soundingPosition = null
            handedOver = false
            updateExternalStats()
            if (!switched) return UpgradeBridgeResult.ABORTED
            Log.d(TAG, "Swapped $id to ${next.localConfiguration?.uri?.let { streamName(id, it) }} at ${player.currentPosition}ms, bridged")
            return UpgradeBridgeResult.COMPLETED
        } finally {
            PlaybackRequests.soundingPosition = null
            swapRamping = false
            player.removeListener(follow)
            bridge.release()
            // However it ended, the main player sounds at full level again.
            if (crossfade?.blending != true && player.volume < 1f) player.volume = 1f
            if (handedOver) Log.w(TAG, "Bridge for $id ended early; the main player took the sound back")
        }
    }

    /** Small offsets take a short fade immediately; only a large offset needs another seek. */
    private suspend fun lineUp(follower: ExoPlayer, leader: ExoPlayer, sought: Boolean, seek: (Long) -> Unit): UpgradeAlignment = boundedUpgradeAlignment {
        alignFollower(
            BRIDGE_ALIGN_TRIES, BRIDGE_SEEK_LEAD_MS, sought,
            // Paused or skipped meanwhile: there's nothing to line up.
            drift = {
                if (follower.playWhenReady && settledPlaying(follower) && follower.currentMediaItem?.mediaId == leader.currentMediaItem?.mediaId)
                    follower.currentPosition - leader.currentPosition
                else null
            },
            seek = { lead -> seek(leader.currentPosition + lead) },
        )
    }

    /** Waits for [player], still on [id], to have audio ready to play, whichever stream it is on. */
    private suspend fun awaitSongReady(player: ExoPlayer, id: String): Boolean =
        kotlinx.coroutines.withTimeoutOrNull(BRIDGE_CATCH_UP_MS) {
            while (player.currentMediaItem?.mediaId == id && player.playbackState != Player.STATE_ENDED) {
                if (player.playbackState == Player.STATE_READY && !player.atRest()) return@withTimeoutOrNull true
                delay(30)
            }
            false
        } == true

    /** Waits for [p] to be playing from a buffer, then a moment more for its position to settle. */
    private suspend fun settledPlaying(p: ExoPlayer): Boolean {
        val ok = kotlinx.coroutines.withTimeoutOrNull(3_000) {
            while (p.playbackState != Player.STATE_READY || !p.isPlaying) delay(15)
            true
        } == true
        if (ok) delay(BRIDGE_SETTLE_MS)
        return ok
    }

    /** Equal-power fade from [from] to [to] over [ms]: the level stays even through it. */
    private suspend fun crossfadeVolumes(from: ExoPlayer, to: ExoPlayer, ms: Long) {
        val start = SystemClock.elapsedRealtime()
        while (true) {
            val p = ((SystemClock.elapsedRealtime() - start).toFloat() / ms).coerceIn(0f, 1f)
            from.volume = kotlin.math.cos(p * Math.PI / 2).toFloat()
            to.volume = kotlin.math.sin(p * Math.PI / 2).toFloat()
            if (p >= 1f) break
            delay(10)
        }
    }

    /**
     * The song's average bitrate from its size and length, for a file or stream that
     * doesn't say (most local files, downloads and cached streams): the file's size on
     * disk, the media index's for a song on the phone, or the song cache's record of the
     * stream's length. Null when neither is known.
     */
    private fun averageKbps(item: MediaItem, uri: Uri?): Int? = runCatching {
        val player = mediaSession?.player
        val ms = player?.duration?.takeIf { it > 0 && player.currentMediaItem?.mediaId == item.mediaId }
            ?: item.toSong().durationMillis().takeIf { it > 0 } ?: return@runCatching null
        val bytes: Long? = when {
            uri?.scheme == "file" -> uri.path?.let { path -> sizeOf(path) { java.io.File(path).length() } }
            LocalMusic.isLocal(item.mediaId) -> sizeOf(item.mediaId) {
                contentResolver.query(LocalMusic.contentUri(item.mediaId), arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)
                    ?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
            }
            com.opentune.data.telegram.Telegram.isTelegram(item.mediaId) -> com.opentune.data.telegram.Telegram.track(item.mediaId)?.size?.takeIf { it > 0 }
            else -> uri?.let { u -> cacheKeyOf(withoutStartup(selectedUri(u))) }?.let { key ->
                sizeOf(key) { androidx.media3.datasource.cache.ContentMetadata.getContentLength(AudioCache.get(this).getContentMetadata(key)) }
            }
        }
        bytes?.let { (it * 8 / ms).toInt() }?.takeIf { it in 8..20_000 }
    }.getOrNull()

    /** The sizes read so far, and those being read, by path, id or cache key; only touched on the main thread. */
    private val sizes = HashMap<String, Long>()
    private val sizesAsked = HashSet<String>()

    /**
     * The size kept for [key], or null while [read] fetches it on another thread; the stats are
     * told again once it's in. Never read on the main thread: the song cache answers nobody
     * until it has gone through all its files, which after a start held up the whole app.
     */
    private fun sizeOf(key: String, read: () -> Long?): Long? {
        sizes[key]?.let { return it }
        if (!sizesAsked.add(key)) return null
        scope.launch {
            val size = withContext(Dispatchers.IO) { runCatching(read).getOrNull() } ?: 0L
            sizesAsked.remove(key)
            if (size <= 0) return@launch
            if (sizes.size > 256) sizes.clear()
            sizes[key] = size
            updateExternalStats()
        }
        return null
    }

    private fun updateExternalStats() {
        val item = mediaSession?.player?.currentMediaItem
        val uri = item?.localConfiguration?.uri?.let(::selectedUri)
        val key = uri?.let(::externalStreamKeyOf)
        val rendition = if (item != null && key != null) ExternalStreams.get(item.mediaId, key) else null
        // The lookup label can say "lossless requested" long after decoding starts.
        // Stats describe the playing source; codec/quality come from the decoder.
        ExternalStreams.playing(item?.mediaId, key)
        NerdStats.onExternalSource(rendition?.provider)
        val downloaded = item?.let { Downloads.playbackEntry(it.mediaId) }
            ?.takeIf { uri?.scheme == "file" && it.path == uri.path }
        val provider = when {
            item == null -> "No track selected"
            rendition != null -> rendition.provider
            uri?.let(::startupToken) != null -> "Loading audio…"
            LocalMusic.isLocal(item.mediaId) -> "Local file"
            Radio.isRadio(item.mediaId) -> "Internet radio"
            uri?.scheme == "file" && spokenDownload(item.mediaId) -> "Downloaded file"
            com.opentune.data.audiobooks.Audiobooks.isChapter(item.mediaId) -> "Audiobook"
            com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(item.mediaId) -> "Podcast feed"
            Subsonic.isSubsonic(item.mediaId) -> "Your music server"
            com.opentune.data.telegram.Telegram.isTelegram(item.mediaId) -> "Telegram"
            uri?.scheme == "file" -> downloaded?.source?.let { "$it · downloaded" } ?: "Downloaded file"
            else -> StreamResolver.engineFor(item.mediaId, uri?.let(::isUpgradedUri) == true)?.let { "YouTube · $it" } ?: "YouTube · cached stream or resolving"
        }
        NerdStats.onPlaybackSource(NerdStats.Source(provider, rendition?.bits ?: downloaded?.bits, rendition?.sampleRate ?: downloaded?.sampleRate,
            rendition?.kbps ?: (if (rendition == null && item != null && uri?.let(::videoIdOf) != null)
                StreamResolver.bitrateFor(item.mediaId, isUpgradedUri(uri)) else null) ?: item?.let { averageKbps(it, uri) },
            selectionDetail = if (item != null && uri?.let(::videoIdOf) != null && uri.let(::startupToken) == null)
                ExternalStreams.selectionDetail(item.mediaId) else null, mediaId = item?.mediaId))
    }

    // ---- Latency -----------------------------------------------------------------

    /** When the current item was asked for, to time how long it took to sound. */
    private var startRequestedAt = 0L

    private var warmJob: Job? = null

    /** Video ids whose stream URL was warmed, and when; StreamResolver holds them 20 minutes. */
    private val warmedAt = ConcurrentHashMap<String, Long>()

    /**
     * Resolve stream URLs for the tracks either side of this one in play
     * order (the next two and the previous one) before they're asked for.
     * Finding a working stream is the slow part of starting a track, a few
     * YouTube requests; with the URL already in [StreamResolver]'s cache a
     * skip or a jump back only has to fetch audio. ExoPlayer's own preload
     * then buffers the very next one.
     */
    private fun isWifiBoosted(): Boolean {
        val pb = AppSettings.playback.value
        return pb.preloadBoostOnWifi && unmeteredAndFree()
    }

    /** On an unmetered network, and not saving data there (Data saver set to Always): what's only done on Wi-Fi. */
    private fun unmeteredAndFree(): Boolean = !AppSettings.onMeteredNetwork() && !com.opentune.data.DataPolicy.saving()

    private fun preloadDurationUs(): Long {
        if (!AppSettings.playback.value.preloadUpcoming) return 0L
        // How likely the next song is to be heard decides it (see planQueue); the old rule until it's been worked out.
        return queuePlan.nextBufferUs.takeIf { it > 0 } ?: if (isWifiBoosted()) PRELOAD_WIFI_US else PRELOAD_STANDARD_US
    }

    private fun warmAheadCount(): Int =
        if (isWifiBoosted()) WARM_WIFI_AHEAD else WARM_STANDARD_AHEAD

    /**
     * Songs ahead fetch their FLAC as far as a YouTube song (see [LosslessPreload]); read on
     * the playback thread, so worked out here, when the settings or the network change.
     */
    @Volatile private var wholeFlacAhead = false

    private fun updatePreload(target: ExoPlayer? = null) {
        val pb = AppSettings.playback.value
        wholeFlacAhead = pb.preloadUpcoming && when (pb.losslessPreload) {
            com.opentune.data.settings.LosslessPreload.START -> false
            com.opentune.data.settings.LosslessPreload.UNMETERED -> unmeteredAndFree()
            // Chosen for any network, so saving data doesn't take it away (see LossyHoldBack).
            com.opentune.data.settings.LosslessPreload.ALWAYS -> true
        }
        val player = target ?: (mediaSession?.player as? ExoPlayer) ?: return
        // The network may have changed with it: the next song's buffer depends on it.
        planQueue(player)
        val durationUs = preloadDurationUs()
        player.preloadConfiguration =
            if (durationUs > 0) ExoPlayer.PreloadConfiguration(durationUs) else ExoPlayer.PreloadConfiguration.DEFAULT
        if (AppSettings.playback.value.preloadUpcoming) warmNeighbours()
        PreloadPlanner.poke()
    }

    /**
     * The queue's Telegram songs: their files stay out of cache clearing, and the next one's
     * start is fetched ahead when Preload upcoming songs is on (and Data saver allows).
     */
    private fun tellTelegram() {
        val player = mediaSession?.player ?: return
        val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        if (ids.none(com.opentune.data.telegram.Telegram::isTelegram) && com.opentune.data.telegram.Telegram.inUse.all().isEmpty()) return
        val next = if (AppSettings.playback.value.preloadUpcoming) player.upcomingPlayOrder(2).getOrNull(1)?.let { player.getMediaItemAt(it).mediaId } else null
        com.opentune.data.telegram.Telegram.onQueue(ids, player.currentMediaItem?.mediaId, next)
    }

    private fun warmNeighbours() {
        // Maximum also starts immediately; warm its normal stream while quality
        // searches run independently, so next/previous do not repeat resolution.
        if (!AppSettings.playback.value.preloadUpcoming) return
        val player = mediaSession?.player ?: return
        val timeline = player.currentTimeline
        if (timeline.isEmpty) return
        val current = player.currentMediaItemIndex
        val previous = timeline.getPreviousWindowIndex(current, Player.REPEAT_MODE_OFF, player.shuffleModeEnabled)
        // The songs ahead whose chance earns it (see planQueue), or as many as before until that's worked out.
        val plan = queuePlan
        val ahead = player.upcomingPlayOrder(maxOf(warmAheadCount(), (plan.warm.maxOrNull() ?: 0) + 1) + 1).drop(1)
        val indices = (if (plan.warm.isEmpty()) ahead.take(warmAheadCount()) else ahead.filterIndexed { i, _ -> i in plan.warm }) +
                listOfNotNull(previous.takeIf { it != C.INDEX_UNSET })
        val now = SystemClock.elapsedRealtime()
        val ids = indices.map { player.getMediaItemAt(it).mediaId }
            .filter { isYouTubeId(it) && now - (warmedAt[it] ?: 0L) > WARM_TTL_MS }
            .distinct()
        if (ids.isEmpty()) return
        if (warmedAt.size > 64) warmedAt.entries.removeAll { now - it.value > WARM_TTL_MS }
        // A song the cache holds whole (the one just played, a song coming round again on
        // repeat) plays from the phone and never asks for its address: looking it up anyway
        // was a request to YouTube for nothing. Asked further down, off the main thread: the
        // cache answers nobody until it has gone through all its files.
        val songs = indices.map { player.getMediaItemAt(it).toSong() }.filter { it.videoId in ids }.distinctBy { it.videoId }
        warmJob?.cancel()
        warmJob = scope.launch(Dispatchers.IO) {
            // Settle delay: if skipping rapidly, do not warm neighbours for passed-over tracks
            delay(WARM_SETTLE_MS)
            // Prepare the preferred source independently of YouTube URL warm-up.
            if (AppSettings.effectiveAudioQuality == com.opentune.data.settings.AudioQuality.MAX) launch {
                for (song in songs) {
                    ensureActive()
                    kotlinx.coroutines.withTimeoutOrNull(3_000) {
                        ExternalStreams.findJioSaavn(song, song.durationMillis())
                    }
                }
            }
            val cache = runCatching { AudioCache.get(this@PlaybackService) }.getOrNull()
            // One at a time: these compete with the playing track for bandwidth.
            for (id in ids) {
                if (cache != null && cacheKeyOf(streamUri(id, false))?.let { AudioCache.holdsWhole(cache, it) } == true) continue
                ensureActive()
                runCatching {
                    StreamResolver.resolveAhead(id)
                    warmedAt[id] = SystemClock.elapsedRealtime()
                }.onFailure { e ->
                    if (e is CancellationException) throw e
                    if (e !is com.opentune.data.NotNowException) Log.w(TAG, "Warm-up for $id failed: ${e.message}")
                    warmedAt.remove(id)
                }
            }
        }
    }

    /**
     * The picture of [link]'s music video for [picture] (an art track's item): its
     * pieces one after another, so what isn't the song (a scene with no music) is
     * left out and the picture keeps in step with the song's own audio.
     */
    private fun linkedPicture(
        sources: androidx.media3.exoplayer.source.MediaSource.Factory,
        picture: MediaItem,
        link: com.opentune.data.innertube.VideoLink,
    ): androidx.media3.exoplayer.source.MediaSource {
        val pieces = link.pieces()
        if (pieces.size == 1 && pieces[0].first == 0L) return sources.createMediaSource(picture)
        val all = androidx.media3.exoplayer.source.ConcatenatingMediaSource2.Builder().setMediaItem(picture)
        for ((from, to) in pieces) {
            val piece = androidx.media3.exoplayer.source.ClippingMediaSource.Builder(sources.createMediaSource(picture))
                .setStartPositionMs(from)
                .setEndPositionMs(to)
                .build()
            all.add(piece, to - from)
        }
        return all.build()
    }

    // ---- SponsorBlock ------------------------------------------------------------

    private var segmentsJob: Job? = null

    /**
     * Looks up [item]'s SponsorBlock segments and, while it plays, jumps
     * over each one as playback enters it. Seeking back into a segment
     * afterwards plays it: that was asked for. Back before its start (the
     * song played again from the top), it's skipped again.
     */
    private fun watchSegments(item: MediaItem?) {
        segmentsJob?.cancel()
        val id = item?.mediaId ?: return
        val pb = AppSettings.playback.value
        if (!pb.sponsorBlock || !isYouTubeId(id)) return
        segmentsJob = scope.launch {
            val segments = SponsorBlock.segments(id, pb.sponsorBlockCategories)
            if (segments.isEmpty()) return@launch
            val player = mediaSession?.player ?: return@launch
            var skipped: Set<String> = emptySet()
            while (player.currentMediaItem?.mediaId == id) {
                delay(if (player.isPlaying) SEGMENT_POLL_MS else SEGMENT_IDLE_POLL_MS)
                if (!player.isPlaying) continue
                val at = player.currentPosition
                skipped = SponsorBlock.stillSkipped(skipped, segments, at)
                val duration = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L
                val segment = segments.firstOrNull {
                    it.uuid !in skipped && at >= it.startMs && at < it.endMs - SEGMENT_END_SLACK_MS && SponsorBlock.fits(it, duration)
                } ?: continue
                skipped += segment.uuid
                Log.i(TAG, "SponsorBlock: skipping ${segment.category} ${segment.startMs}-${segment.endMs} ms")
                if (duration > 0 && segment.endMs >= duration - SEGMENT_END_SLACK_MS) {
                    // The segment runs to the end: that's the song over, so it ends the way
                    // the song itself would. Seeking to the next song outright steamrollers
                    // repeat one, which a natural end honours.
                    player.seekTo(duration)
                } else {
                    player.seekTo(segment.endMs)
                }
                com.opentune.data.Pills.done(com.opentune.i18n.Tr.f("Skipped {0}", SponsorBlock.CATEGORIES[segment.category]?.one?.let(com.opentune.i18n.Tr::t) ?: com.opentune.i18n.Tr.t("a segment")), this@PlaybackService)
            }
        }
    }

    // ---- Output device ---------------------------------------------------------

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            if (devicesListed) recheckLoudnessRoute()
            val added = addedDevices.orEmpty()
            applyPreferredDevice()
            // An HDMI or optical output may take Dolby as it is.
            DolbyOutput.refresh(this@PlaybackService)
            val usbAdded = added.any { it.type in USB_OUTPUTS }
            val directMode = com.opentune.playback.nativeout.NativeOutputProvider.mode == com.opentune.data.settings.BitPerfectOutput.USB_DIRECT
            val rebuild = UsbRoutePolicy.rebuildOnDevicesAdded(devicesListed, usbAdded, directMode, BitPerfectUsb.wanted)
            Log.i(TAG, "Audio devices added: ${added.joinToString { "${it.type}:${it.productName}:${it.id}" }}; usb=$usbAdded direct=$directMode rebuild=$rebuild listed=$devicesListed")
            if (rebuild) rebuildOutput(force = true)
            // The callback reports every device already there as it's
            // registered; only one that turns up afterwards is a connection.
            if (!devicesListed) {
                devicesListed = true
                return
            }
            outputsChanged(addedDevices)
            if (addedDevices.orEmpty().any { it.isSink && it.type in LISTENING_DEVICES }) resumeOnConnect()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            recheckLoudnessRoute()
            val removed = removedDevices.orEmpty()
            Log.i(TAG, "Audio devices removed: ${removed.joinToString { "${it.type}:${it.productName}:${it.id}" }}")
            applyPreferredDevice()
            DolbyOutput.refresh(this@PlaybackService)
            if (removed.any { it.type in USB_OUTPUTS }) BitPerfectUsb.devicesChanged()
            outputsChanged(removedDevices)
        }
    }
    private var devicesListed = false

    /**
     * An output came or went: the phone-speaker rule follows where media is routed, and the
     * route can change after this callback (a Bluetooth headset connects, then becomes the
     * media route), so loudness is applied again once it has settled. An unchanged level
     * isn't set again (see [setLoudnessGain]).
     */
    private fun recheckLoudnessRoute() {
        loudnessRouteCheck?.cancel()
        loudnessRouteCheck = scope.launch {
            for (wait in LOUDNESS_ROUTE_CHECKS_MS) {
                delay(wait)
                applyLoudness()
            }
        }
    }

    /**
     * Headphones or a Bluetooth device came on: play the paused queue, if
     * the setting is on and there's something to play. Audio routes to the
     * new device the moment it appears, so this doesn't start on the speaker.
     */
    private fun resumeOnConnect() {
        // The phone's own output connecting has nothing to do with a speaker that has the queue.
        if (maPlayer != null) return
        val player = mediaSession?.player ?: return
        if (!AppSettings.playback.value.resumeOnConnect || player.mediaItemCount == 0 || player.playWhenReady) return
        Log.i(TAG, "Output device connected; resuming")
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        player.play()
    }

    // ---- Playing again after other apps ----------------------------------------

    /** When another app's audio paused playback for good (elapsed realtime), or 0 (see [ResumeAfterOthers]). */
    private var pausedForOthersAt = 0L
    private var resumeCheck: Job? = null

    /** Told whenever any app's players start, pause or stop; each change starts the quiet period afresh. */
    private val otherAudioCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
            if (pausedForOthersAt == 0L) return
            resumeCheck?.cancel()
            resumeCheck = scope.launch {
                delay(ResumeAfterOthers.QUIET_MS)
                resumeAfterOthers()
            }
        }
    }

    private fun resumeAfterOthers() {
        val player = mediaSession?.player ?: return
        val am = audioManager ?: return
        val decision = ResumeAfterOthers.decide(
            enabled = AppSettings.playback.value.resumeAfterOtherApps,
            pausedAt = pausedForOthersAt,
            now = SystemClock.elapsedRealtime(),
            playing = player.playWhenReady,
            // Paused, this app plays nothing itself: any music playing is another app's.
            otherAudioPlaying = am.isMusicActive,
            inCall = am.mode != AudioManager.MODE_NORMAL,
        )
        when (decision) {
            ResumeAfterOthers.Decision.WAIT -> Unit
            ResumeAfterOthers.Decision.FORGET -> pausedForOthersAt = 0L
            ResumeAfterOthers.Decision.RESUME -> {
                pausedForOthersAt = 0L
                if (player.mediaItemCount == 0) return
                Log.i(TAG, "The other app's sound stopped; resuming")
                if (player.playbackState == Player.STATE_IDLE) player.prepare()
                player.play()
            }
        }
    }

    /** Bumped when the volume keys move, so the bit-perfect software volume follows. */
    private val volumeTick = MutableStateFlow(0)

    /** Set while paused by "Pause at zero volume", so raising it again resumes. */
    private var pausedAtZero = false

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            volumeTick.value++
            if (intent?.getIntExtra(EXTRA_VOLUME_STREAM, AudioManager.STREAM_MUSIC) == AudioManager.STREAM_MUSIC) onMusicVolume()
        }
    }

    private fun onMusicVolume() {
        // The volume keys move the speaker's volume then, not the phone's.
        if (maPlayer != null) return
        val player = mediaSession?.player ?: return
        val volume = audioManager?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: return
        if (!AppSettings.playback.value.pauseAtZeroVolume) {
            pausedAtZero = false
            return
        }
        if (volume == 0 && player.playWhenReady) {
            pausedAtZero = true
            player.pause()
        } else if (volume > 0 && pausedAtZero) {
            pausedAtZero = false
            player.play()
        }
    }

    private var exclusiveWas: com.opentune.data.settings.BitPerfectOutput? = null

    /** Whether the output actually open right now is a native bit-perfect one. */
    @Volatile private var bitPerfectDsp = false

    /** Set the DSP chain synchronously as a bit-perfect output opens or falls back. */
    private val bitPerfectDspHook: (Boolean) -> Unit = { active ->
        bitPerfectDsp = active
        applyDspParams()
    }

    /** Pending resume after handing the USB DAC from the direct driver back to Android's audio stack. */
    private var usbHandoffJob: Job? = null

    /**
     * Stops the current direct output now so UsbDirect releases the DAC, then
     * prepares the fallback output once Android has had time to re-register the
     * USB audio sink. Opening the fallback AudioTrack immediately can attach it
     * to a USB route whose kernel stream is not back yet, leaving it silent
     * while the player clock keeps running.
     */
    private fun rebuildOutputAfterUsbHandoff() {
        val player = mediaSession?.player as? ExoPlayer ?: return
        if (player.currentMediaItem == null) return
        if (player.atRest() || (player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_BUFFERING)) return
        val id = player.currentMediaItem?.mediaId
        val at = player.currentPosition
        usbHandoffJob?.cancel()
        Log.i(TAG, "Handing USB DAC back to Android; rebuilding output after ${USB_HANDOFF_SETTLE_MS} ms at $at ms")
        player.stop()
        usbHandoffJob = scope.launch {
            delay(USB_HANDOFF_SETTLE_MS)
            val currentId = player.currentMediaItem?.mediaId ?: return@launch
            val state = player.playbackState
            if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) {
                if (currentId == id) {
                    Log.i(TAG, "Rebuilding output after USB handoff at $at ms")
                    player.prepare()
                    player.seekTo(at)
                } else {
                    // A skip during the wait changed the item while the player was stopped.
                    Log.i(TAG, "Rebuilding output after USB handoff for $currentId")
                    player.prepare()
                }
            }
        }
    }

    /**
     * Sets the same DSP chain on all three players. Bit-perfect output bypasses
     * Android's system volume, so it gets the matching software gain. The state
     * changes only when a new output actually opens, not when the mode toggles,
     * so the old sink keeps its gain right up until it is stopped.
     */
    /**
     * How far behind the player's clock the stem room puts the
     * sound, read from the processor's plan and engine in force —
     * never from the tier that was asked for. A plan that degraded
     * the stem tier or stood the stem room down, and a stream that
     * is not stereo, therefore report the delay the sound really
     * carries instead of the requested window.
     */
    private val stemLatencyMs: Long get() = dsp.stemLatencyMs

    /** The device tier, read once from its signals; Auto quality goes by it. */
    private val deviceTier: DeviceTier by lazy {
        val activityManager = getSystemService(ActivityManager::class.java)
        val memory = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memory)
        DeviceTier.fromSignals(
            cores = Runtime.getRuntime().availableProcessors(),
            totalRamMb = (memory.totalMem / (1024L * 1024L)).toInt(),
            isLowRamDevice = activityManager?.isLowRamDevice ?: false,
        )
    }

    /** The tier the engines may spend: the listener's quality, or the device's. */
    private fun engineTier(engines: EngineSettings): DeviceTier = when (engines.quality) {
        EffectsQuality.AUTO -> deviceTier
        EffectsQuality.LOW -> DeviceTier.LOW
        EffectsQuality.MEDIUM -> DeviceTier.MID
        EffectsQuality.HIGH -> DeviceTier.HIGH
    }

    /**
     * The loudness gain in dB: ReplayGain where a tag exists, plus the
     * free preamp. No tag source reaches the service yet — neither the
     * media item nor the stream carries ReplayGain values — so the tag
     * side honestly reads as untagged (0 dB) and only the preamp is
     * heard. When tag extraction lands, its tags go in here and
     * [applyDspParams] must also run on track changes.
     */
    private fun loudnessDbFor(engines: EngineSettings): Float {
        val mode = when (engines.replayGain) {
            ReplayGainChoice.OFF -> ReplayGainMode.OFF
            ReplayGainChoice.TRACK -> ReplayGainMode.TRACK
            ReplayGainChoice.ALBUM -> ReplayGainMode.ALBUM
        }
        val replayGainDb = ReplayGain.gainDb(ReplayGainTags(), mode, engines.preventClipping)
        return replayGainDb + engines.loudnessPreampDb.coerceIn(-15f, 15f)
    }

    /** The studio rack as its settings stand; null while the rack is off. */
    private fun rackParamsFor(engines: EngineSettings): StudioRackParams? {
        // Mono is a rack utility, but a listener who asks for mono
        // alone hears mono: it does not wait for the whole rack.
        if (!engines.studioRack && !engines.mono) return null
        val on = engines.studioRack
        return StudioRackParams(
            gate = GateParams(enabled = on && engines.gate, thresholdDb = engines.gateThresholdDb),
            compressor = CompressorParams(
                enabled = on && engines.compressor,
                // One knob: amount 0.5 is the rack's own tuning
                // (-18 dB, 3:1); gentler above it, firmer below.
                thresholdDb = -6f - 24f * engines.compressorAmount.coerceIn(0f, 1f),
                ratio = 1f + 4f * engines.compressorAmount.coerceIn(0f, 1f),
            ),
            transient = TransientParams(
                enabled = on && engines.transient,
                attack = engines.transientAttack.coerceIn(-1f, 1f),
            ),
            saturation = SaturationParams(
                enabled = on && engines.saturation,
                drive = engines.saturationDrive.coerceIn(1f, 24f),
            ),
            filter = TptFilterParams(
                enabled = on && engines.filter,
                cutoffHz = engines.filterCutoffHz.coerceIn(40f, 18_000f),
            ),
            chorus = ChorusParams(
                enabled = on && engines.chorus,
                mix = engines.chorusMix.coerceIn(0f, 1f),
            ),
            delay = DelayParams(
                enabled = on && engines.delay,
                timeMs = engines.delayTimeMs.coerceIn(1f, 2_000f),
                mix = engines.delayMix.coerceIn(0f, 1f),
            ),
            stereo = StereoParams(
                enabled = on && engines.stereo,
                width = engines.stereoWidth.coerceIn(0f, 2f),
            ),
            utility = UtilityParams(enabled = engines.mono, mono = engines.mono),
        )
    }

    /** The stem room as its settings stand; null while it is off. */
    private fun stemRoomParamsFor(engines: EngineSettings): StemRoomParams? {
        if (!engines.stemRoom) return null
        val size = engines.stemSize.coerceIn(0.4f, 2.5f)
        val sides = engines.stemSidesAzimuth.coerceIn(0f, 90f)
        return StemRoomParams(
            widthM = 5f * size,
            depthM = 6f * size,
            heightM = 3f * size,
            absorption = engines.stemAbsorption.coerceIn(0.05f, 1f),
            wet = engines.stemWet.coerceIn(0f, 1f),
            placements = listOf(
                StemPlacement(azimuthDeg = 0f, elevationDeg = -20f, distanceM = 1.5f),
                StemPlacement(
                    azimuthDeg = engines.stemVoiceAzimuth.coerceIn(-90f, 90f),
                    elevationDeg = 0f,
                    distanceM = 1.8f,
                ),
                StemPlacement(azimuthDeg = 0f, elevationDeg = 5f, distanceM = 2.6f),
                StemPlacement(azimuthDeg = -sides, elevationDeg = 0f, distanceM = 2.4f),
                StemPlacement(azimuthDeg = sides, elevationDeg = 0f, distanceM = 2.4f),
            ),
        )
    }

    private fun applyDspParams() {
        val pb = AppSettings.playback.value
        val sound = AppSettings.sound.value
        val eq = AppSettings.equalizer.value
        val params = if (bitPerfectDsp) {
            DspParams(outputGainDb = audioManager?.let(BitPerfectUsb::softwareGainDb) ?: 0f)
        } else {
            // Bit-perfect means nothing but the volume touches the samples. Saving an
            // output's settings (OutputEqualizer) doesn't change the sound.
            DspParams(
                eq.forSound(), sound.bassBoost, pb.spatialAudio, pb.clarity,
                eightDPeriod = sound.eightD.periodSeconds, spacePeriod = sound.space.periodSeconds,
                // One tail engine, two ways into it: the room placed, or
                // the reverb unplaced around the untouched direct sound.
                // The room wins while it is on — its tail is already the
                // reverb — and switching between them keeps the tail
                // ringing, because the engine never stops. Bit-perfect
                // above bypasses both, as it bypasses everything here.
                room = pb.room.takeIf { it.enabled }?.let { room ->
                    com.opentune.playback.dsp.RoomParams(
                        azimuth = room.azimuth, front = room.front, distance = room.distance,
                        elevation = room.elevation,
                        size = room.heardSize, wet = room.heardWet, damping = room.heardDamping,
                        decay = room.heardDecay, tail = room.heardTail,
                    )
                } ?: sound.reverb.roomParams(sound.reverbAmount, sound.reverbPreDelayMs),
                crossfeed = CrossfeedParams(
                    mode = when (pb.engines.crossfeed) {
                        CrossfeedChoice.OFF -> CrossfeedMode.OFF
                        CrossfeedChoice.CROSSFEED -> CrossfeedMode.CROSSFEED
                        CrossfeedChoice.VIRTUAL_SPEAKERS -> CrossfeedMode.VIRTUAL_SPEAKERS
                    },
                    amount = pb.engines.crossfeedAmount.coerceIn(0f, 1f),
                    cutoffHz = pb.engines.crossfeedCutoffHz.coerceIn(
                        CrossfeedParams.MIN_CUTOFF_HZ,
                        CrossfeedParams.MAX_CUTOFF_HZ,
                    ),
                    feedDb = pb.engines.crossfeedFeedDb.coerceIn(
                        CrossfeedParams.MIN_FEED_DB,
                        CrossfeedParams.MAX_FEED_DB,
                    ),
                    speakerAngleDeg = pb.engines.speakerAngleDeg.coerceIn(
                        CrossfeedParams.MIN_SPEAKER_ANGLE_DEG,
                        CrossfeedParams.MAX_SPEAKER_ANGLE_DEG,
                    ),
                ),
                stemRoom = stemRoomParamsFor(pb.engines),
                stemTier = when (engineTier(pb.engines)) {
                    DeviceTier.LOW -> StemTier.LOW
                    DeviceTier.MID -> StemTier.MEDIUM
                    DeviceTier.HIGH, DeviceTier.FLAGSHIP -> StemTier.HIGH
                },
                studioRack = rackParamsFor(pb.engines),
                mixer = if (pb.engines.mixer) {
                    MixerParams(
                        dry = pb.engines.mixerDry.coerceIn(0f, 2f),
                        rackSend = pb.engines.mixerRackSend.coerceIn(0f, 2f),
                        roomSend = pb.engines.mixerRoomSend.coerceIn(0f, 2f),
                        midSide = pb.engines.mixerMidSide,
                    )
                } else {
                    null
                },
                loudnessDb = loudnessDbFor(pb.engines),
                tier = engineTier(pb.engines),
                watchdog = pb.engines.watchdog,
            )
        }
        if (dsp.params != params) dsp.params = params
        if (bridgeDsp.params != params) bridgeDsp.params = params
        if (tailDsp.params != params) tailDsp.params = params
        // No stem latency is stated here: it is read live from the
        // processor (see stemLatencyMs), whose plan decides what
        // actually stands.
    }

    /**
     * Turns exclusive USB output on or off. With [reopen], a song already
     * playing has its sink rebuilt at the same place, so the change is heard
     * now and not from the next song.
     */
    private fun applyBitPerfect(reopen: Boolean = false) {
        val pb = AppSettings.playback.value
        val mode = pb.bitPerfectMode
        val directWasHeld = com.opentune.playback.nativeout.UsbDirect.status.value.let {
            it is com.opentune.playback.nativeout.UsbDirect.Status.Ready ||
                    it is com.opentune.playback.nativeout.UsbDirect.Status.Streaming
        }
        com.opentune.playback.nativeout.NativeOutputProvider.mode = mode
        // The jack goes the same way as a USB DAC where Android 14 offers its bit-perfect mixer for it.
        BitPerfectUsb.setJack(mode == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK)
        BitPerfectUsb.setWanted(mode == com.opentune.data.settings.BitPerfectOutput.USB_ANDROID || mode == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK)
        com.opentune.playback.nativeout.UsbDirect.setWanted(mode == com.opentune.data.settings.BitPerfectOutput.USB_DIRECT)
        applyLoudness()
        val player = mediaSession?.player as? ExoPlayer ?: return
        // Refresh the preferred output as well: the direct driver's claim can make the
        // USB DAC disappear and come back with a new id, and a stale preferred device
        // would leave the fallback AudioTrack on the phone speaker.
        val usb = preferredUsbDevice()
        player.setPreferredAudioDevice(usb)
        openEffectSession(player.audioSessionId)
        val changed = exclusiveWas != null && exclusiveWas != mode
        exclusiveWas = mode
        val rebuild = reopen && (changed || mode != com.opentune.data.settings.BitPerfectOutput.OFF)
        Log.i(TAG, "Bit-perfect mode=$mode preferredUsb=${usb?.let { "${it.productName}:${it.id}" }} changed=$changed rebuild=$rebuild")
        if (rebuild) {
            val handedToAndroidUsb = directWasHeld && mode != com.opentune.data.settings.BitPerfectOutput.USB_DIRECT &&
                    mode != com.opentune.data.settings.BitPerfectOutput.BUILT_IN &&
                    mode != com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK
            if (handedToAndroidUsb) rebuildOutputAfterUsbHandoff() else rebuildOutput(force = true)
        }
    }

    private fun stretching(): Boolean = isStretched(
        AppSettings.sound.value, AppSettings.playback.value.skipSilence, com.opentune.data.together.Together.room.value != null,
    )

    /**
     * The player's output set up afresh at the same place: a seek keeps the sink as
     * it is, so the player is stopped and prepared again. Used for a change in
     * whether the song is stretched (only when float could be in use), and forced
     * for a route or bit-perfect change that must open a new sink now.
     */
    private fun rebuildOutput(force: Boolean = false) {
        val player = mediaSession?.player as? ExoPlayer ?: return
        val pb = AppSettings.playback.value
        if (!force && !pb.floatOutput && !pb.bitPerfectUsb && pb.bitPerfectOutput == com.opentune.data.settings.BitPerfectOutput.OFF) return
        if (player.currentMediaItem == null) return
        if (player.atRest() || (player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_BUFFERING)) return
        Log.i(TAG, "Rebuilding output at ${player.currentPosition} ms (force=$force, state=${player.playbackState})")
        val at = player.currentPosition
        player.stop()
        player.prepare()
        player.seekTo(at)
    }


    /**
     * What plays is checked against the settings and the output again: an external stream
     * no longer allowed goes back to YouTube's, and one newly allowed is looked for.
     */
    private suspend fun recheckExternal(player: ExoPlayer) {
        val item = player.currentMediaItem
        val uri = item?.localConfiguration?.uri?.let(::selectedUri)
        if (item != null && uri != null) {
            val rendition = externalStreamKeyOf(uri)?.let { ExternalStreams.get(item.mediaId, it) }
            if (rendition != null && !ExternalStreams.allowed(rendition.lossless)) {
                swapToUpgrade(player, item.mediaId, youtubeFallbackUri(item.mediaId))
            }
        }
        scheduleUpgrade()
    }

    /** Headphones on or off with Not on the phone's speaker set: lossless follows the output. */
    private fun outputsChanged(devices: Array<out AudioDeviceInfo>?) {
        if (!AppSettings.playback.value.losslessOffSpeaker || devices.orEmpty().none { it.isSink && it.type in EXTERNAL_OUTPUTS }) return
        val player = mediaSession?.player as? ExoPlayer ?: return
        scope.launch { recheckExternal(player) }
    }

    /** The USB output to prefer, when the setting asks for one and it is attached. */
    private fun preferredUsbDevice(): AudioDeviceInfo? = if (AppSettings.playback.value.preferUsbDac) {
        audioManager?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    } else {
        null
    }

    /** Route to a USB DAC when one is plugged in and the setting asks for it. */
    private fun applyPreferredDevice() {
        // Keep the Android bit-perfect and headphone-jack status current on device changes
        // without re-running the direct driver's setWanted or restarting playback.
        val mode = AppSettings.playback.value.bitPerfectMode
        if (mode == com.opentune.data.settings.BitPerfectOutput.USB_ANDROID ||
            mode == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK) {
            BitPerfectUsb.setJack(mode == com.opentune.data.settings.BitPerfectOutput.HEADPHONE_JACK)
            BitPerfectUsb.refreshDevices()
        }
        val player = mediaSession?.player as? ExoPlayer ?: return
        player.setPreferredAudioDevice(preferredUsbDevice())
    }

    // ---- Autoplay ----------------------------------------------------------------

    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    /**
     * The connection coming back while the queue waits at its end for radio: ask again now,
     * not when the next round's wait is up.
     */
    private fun networkWatch() {
        val manager = getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: android.net.Network) {
                scope.launch {
                    if (radioJob?.isActive == true && !radioWaiting) return@launch
                    radioJob?.cancel()
                    radioSeed = null
                    exhaustedSeeds.clear()
                    extendQueueIfNeeded()
                }
                scope.launch(Dispatchers.Main) { updatePreload() }
            }

            override fun onCapabilitiesChanged(network: android.net.Network, networkCapabilities: android.net.NetworkCapabilities) {
                scope.launch(Dispatchers.Main) {
                    updatePreload()
                    // Whether there's a connection is remembered for two seconds (see AppSettings.isOnline).
                    delay(2_100)
                    car.networkChanged()
                }
            }
        }
        if (runCatching { manager.registerDefaultNetworkCallback(callback) }.isSuccess) networkCallback = callback
    }

    /**
     * Append radio for the last queued track once playback nears the end, so
     * the music doesn't stop. Starting a single song goes through here too:
     * a one-track queue is already "near the end". With repeat on the queue
     * never ends, so there is nothing to extend.
     */
    /**
     * Whether the queue should be carried on with radio. A song started on its own
     * (from search, or Start radio) always gets its radio, as in YouTube Music: with
     * AutoPlay off it otherwise played alone and stopped, with an empty queue. AutoPlay
     * decides whether music carries on after an album or playlist that was chosen.
     */
    private fun radioWanted(player: Player): Boolean {
        if (AppSettings.playback.value.autoplay) return true
        val chosen = (0 until player.mediaItemCount).count { player.getMediaItemAt(it).queueTier != QueueTier.AUTOPLAY }
        return chosen == 1
    }

    private fun extendQueueIfNeeded() {
        val player = mediaSession?.player ?: return
        if (!radioWanted(player) || player.repeatMode != Player.REPEAT_MODE_OFF) return
        val remaining = player.upcomingPlayOrder(Autoplay.TRACKS_BEFORE_END + 2).size - 1
        if (!Autoplay.shouldExtend(remaining, player.mediaItemCount)) return
        val seedItem = player.getMediaItemAt(player.mediaItemCount - 1)
        val seed = seedItem.mediaId
        // Radio is a YouTube feature; a local file has none. A song on your own
        // server carries on with more of the server's songs, picked at random.
        if (LocalMusic.isLocal(seed) || Radio.isRadio(seed) || com.opentune.data.audiobooks.Audiobooks.isChapter(seed) ||
            com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(seed)) return
        if (seed in exhaustedSeeds) return
        if (radioJob?.isActive == true && radioSeed == seed) return

        // A request for an older seed is answering a queue that no longer exists.
        radioJob?.cancel()
        radioSeed = seed
        radioJob = scope.launch {
            // A song started on its own asks for radio while its own stream is
            // still loading, which is when a request is most likely to fail; a
            // failure must not leave the song to end in silence, so ask again.
            // The last song leads; a couple of earlier ones in the queue, by other
            // artists, are asked for too, so what comes next follows the whole
            // queue rather than only its last song.
            val engine = AppSettings.playback.value.recommender
            val queue = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).toSong() }
            // What the listener let play this session leads over what they skipped (see QueueEngine.seeds).
            val picked = if (Subsonic.isSubsonic(seed)) emptyList() else QueueEngine.seeds(queue, com.opentune.data.reco.ListeningSession.snapshot()) { s ->
                isYouTubeId(s.videoId) && !Podcasts.isEpisode(s.videoId)
            }
            // After AutoPlay's songs made way for new ones, the song the music moved to leads.
            val lead = restyleLead?.takeIf { isYouTubeId(it.videoId) }
            val seeds = (listOfNotNull(lead) + (if (picked.any { it.videoId == seed }) picked else listOf(seedItem.toSong()) + picked))
                .distinctBy { it.videoId }.take(Autoplay.MAX_SEEDS)
            val queuedAtStart = queue.mapTo(HashSet()) { it.videoId }
            val dropped = droppedAutoplay.toSet()
            fun usable(song: Song): Boolean = song.videoId !in queuedAtStart && song.videoId !in dropped &&
                    !LibraryStore.isDisliked(song.videoId) && !LibraryStore.hidden.value.hides(song.videoId, song.artist)
            fun ask() = seeds.mapIndexed { index, song ->
                async {
                    var answer = emptyList<Song>()
                    val waits = if (index == 0) RADIO_RETRY_MS else longArrayOf(0)
                    for ((attempt, wait) in waits.withIndex()) {
                        if (wait > 0) delay(wait)
                        answer = try {
                            kotlinx.coroutines.withTimeoutOrNull(RADIO_REQUEST_MS) {
                                if (Subsonic.isSubsonic(song.videoId)) Subsonic.randomSongs(RADIO_FROM_SERVER)
                                else Recommendations.after(song, engine).songs
                            }.orEmpty()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Radio for ${song.videoId} failed (try ${attempt + 1})", e)
                            emptyList()
                        }
                        if (answer.any(::usable)) break
                    }
                    answer
                }
            }
            // A fast secondary seed is useful even if the primary is retrying.
            // Preserve seed order for ranking, but don't await every slow catalogue.
            // Nothing at all (the network was down, every catalogue busy) is asked
            // again a little later while the song plays, rather than waiting for the
            // next thing the player happens to do: that left a single song with no
            // queue after it until something, such as opening the player, stirred it.
            // Rounds go on (a minute apart after the first few) for as long as this song is still
            // the last: a fixed number of rounds used to end with nothing on a bad connection,
            // and the queue then ran dry with Next greyed out until the song had finished.
            // The connection coming back cuts the wait short (see [networkWatch]).
            var ready: List<List<Song>> = emptyList()
            var round = 0
            while (true) {
                val pause = Autoplay.radioPause(round)
                if (pause > 0) {
                    radioWaiting = true
                    try { delay(pause) } finally { radioWaiting = false }
                }
                val count = player.mediaItemCount
                if (!radioWanted(player) || count == 0 || player.getMediaItemAt(count - 1).mediaId != seed) return@launch
                // Paused a long while, or the last song over: stop asking; playing again asks afresh.
                if (round >= Autoplay.EAGER_ROUNDS && (!player.playWhenReady || player.playbackState == Player.STATE_ENDED)) return@launch
                ready = Autoplay.readyRadios(ask(), ::usable)
                if (ready.any { it.isNotEmpty() }) break
                round++
                Log.i(TAG, "No radio for $seed yet (round $round), asking again shortly")
            }
            // The radios blended, then put in the order this listener most likely plays through
            // (learned on the phone from their history, likes, playlists, this session and how
            // the songs sound), spaced by artist and album, flowing from one to the next.
            val records = History.records.value
            val likedSongs = LibraryStore.liked.value
            val blended = Autoplay.blend(ready, queue)
            val style = styleTarget(player)
            val radio = withContext(Dispatchers.Default) {
                QueueEngine.upNext(blended, com.opentune.data.reco.TasteModel.Taste.now(records, likedSongs), queue.takeLast(QueueEngine.ARTIST_GAP), style)
            }
            if (!radioWanted(player) || AppSettings.playback.value.recommender != engine ||
                player.repeatMode != Player.REPEAT_MODE_OFF) return@launch
            // The queue may have been replaced while the request was out; radio
            // for a track that's no longer last doesn't belong at the end.
            val count = player.mediaItemCount
            if (count == 0 || player.getMediaItemAt(count - 1).mediaId != seed) return@launch

            val queued = (0 until count).mapTo(HashSet()) { player.getMediaItemAt(it).mediaId }
            // Disliked and hidden songs and artists are never queued on their own.
            val liked = LibraryStore.hidden.value.songs(radio.filterNot { LibraryStore.isDisliked(it.videoId) })
            // Songs already heard this session are skipped when asked, unless that leaves nothing to play.
            val fresh = Autoplay.newTracks(if (AppSettings.playback.value.noRepeatInSession) queued + sessionIds + dropped else queued + dropped, liked)
                .ifEmpty { Autoplay.newTracks(queued, liked) }
            // Not the same song again in another version (its video, a lyric video, a live take,
            // a cover) of one already in the queue, one heard in the last few hours, or another
            // in this batch; unless that leaves nothing.
            val queuedSongs = (0 until count).map { player.getMediaItemAt(it).toSong() }
            val since = System.currentTimeMillis() - Autoplay.RECENT_MS
            val heardSongs = records.asSequence().filter { it.playedAt >= since }.map { it.toSong() }.distinctBy { it.videoId }.take(Autoplay.RECENT_SONGS).toList()
            val radioAdditions = com.opentune.data.reco.SongIdentity.distinct(fresh, queuedSongs + heardSongs)
                .ifEmpty { com.opentune.data.reco.SongIdentity.distinct(fresh, queuedSongs) }
            // Every song the radios had is in the queue already (a long session on one radio):
            // carry on with your own most played that aren't, artists from this queue first,
            // rather than letting the music stop.
            val additions = radioAdditions.ifEmpty {
                com.opentune.data.reco.SongIdentity.distinct(
                    Autoplay.fromHistory(History.records.value, queuedSongs) { song ->
                        song.videoId in queued || !isYouTubeId(song.videoId) || LibraryStore.isDisliked(song.videoId) ||
                                LibraryStore.hidden.value.hides(song.videoId, song.artist)
                    },
                    queuedSongs,
                )
            }
            if (additions.isEmpty()) {
                exhaustedSeeds += seed
                return@launch
            }
            restyleLead = null
            // Ten to twenty songs lined up: the rest of the round isn't kept, the next round asks
            // again from where the queue has got to.
            val toAdd = additions.take(Autoplay.batchSize(player.upcomingPlayOrder().size - 1))
            val ended = player.playbackState == Player.STATE_ENDED
            player.addMediaItems(toAdd.map { it.copy(queueTier = QueueTier.AUTOPLAY).toMediaItem() })
            // The song finished before the next ones came; carry on into them.
            if (ended && player.playWhenReady) {
                player.seekToNextMediaItem()
                player.prepare()
                player.play()
            }
        }
    }

    /**
     * What to do when the current track fails:
     *  - an upgraded stream goes back to the stream the track started on, at
     *    the same place, rather than costing the track;
     *  - anything that may pass is retried once, a stream YouTube refused a few
     *    times (see [RetryRule]);
     *  - then the track is skipped, but only up to [MAX_FAILED_IN_ROW] tracks
     *    in a row. Past that, every stream is failing for the same reason
     *    (network, a YouTube change), and skipping on would only run through
     *    the queue and autoplay without a sound. Playback stops on the error
     *    instead, so it's shown, and play tries again.
     */
    private var stallJob: Job? = null

    /** The song whose better stream last stalled, and how many times. */
    private var stalls: Pair<String, Int> = "" to 0

    /**
     * The song the connection turned out too slow to play in better quality: it stays on the stream
     * it fell back to, unless the upgrade is asked for from the menu. Going up again each time, it
     * stopped, dropped and climbed over and over to its end.
     */
    private var tooSlowFor: String? = null

    /** Stops too short for [STALL_FALLBACK_MS], which cut the song in and out for as long as it played. */
    private val shortStalls = ShortStalls(SHORT_STALLS_HOLD, SHORT_STALLS_WITHIN_MS, SEEK_SETTLE_MS, SystemClock::elapsedRealtime)

    private fun noteStall(mediaId: String, tooOften: Boolean, rendition: ExternalStreams.Rendition?) {
        stalls = mediaId to (if (stalls.first == mediaId) stalls.second + 1 else 1)
        if (tooOften || stalls.second >= STALLS_HOLD) {
            tooSlowFor = mediaId
            // A search still going would put the song back up. A switch under way ends by itself: it may be what's heard.
            if (!PlaybackRequests.switchingStream) { upgradeJob?.cancel(); NerdStats.onUpgrade(null) }
            Log.i(TAG, "The better streams of $mediaId kept stalling; it stays on the one it has")
        }
        // On mobile data once is enough: what stopped this song would stop the next. On Wi-Fi it's more likely this file's server.
        if (rendition?.lossless == true && ExternalStreams.onMobileData()) {
            holdLossless(rendition, onMobile = true)
            // One still looking for a better file would put the song back up.
            if (!PlaybackRequests.switchingStream) { upgradeJob?.cancel(); NerdStats.onUpgrade(null) }
        }
    }

    /** Songs play in normal quality until the connection has been fast for a while (see [LosslessHold]), the next ones too if they were readied on a FLAC. */
    private fun holdLossless(rendition: ExternalStreams.Rendition?, onMobile: Boolean) {
        // Where its bitrate isn't known, about what a stereo FLAC of its kind takes.
        val kbps = rendition?.kbps ?: rendition?.sampleRate?.let { rate -> (rate / 1000.0 * (rendition.bits ?: 16) * 2 * 0.65).roundToInt() }
        LosslessHold.now.begin(onMobile, kbps)
        Log.i(TAG, "The connection is too slow for lossless; songs play in normal quality until it's steady")
        scope.launch {
            // A blend under way keeps the queue as it is until it's over.
            while (crossfade?.blending == true) delay(500)
            if (ExternalStreams.slowHold()) aheadToNormalQuality()
        }
    }

    /** The next songs, where they were readied on a FLAC, start in normal quality. */
    private suspend fun aheadToNormalQuality() {
        val player = mediaSession?.player as? ExoPlayer ?: return
        for (index in player.upcomingPlayOrder().drop(1).take(PREFETCH_LOSSLESS_AHEAD)) {
            if (index >= player.mediaItemCount) return
            val item = player.getMediaItemAt(index)
            val uri = item.localConfiguration?.uri?.let(::selectedUri) ?: continue
            val ahead = externalStreamKeyOf(uri)?.let { ExternalStreams.get(item.mediaId, it) }?.takeIf { it.lossless && !it.picked } ?: continue
            // All of it is on the phone: it plays whatever the connection does.
            if (withContext(Dispatchers.IO) { keptWhole(uri) }) continue
            // The queue changed, or this song started, while the cache was asked.
            if (mediaSession?.player !== player || index == player.currentMediaItemIndex || index >= player.mediaItemCount || player.getMediaItemAt(index) != item) continue
            Log.d(TAG, "Song ahead ${item.mediaId} was readied on ${ahead.label}; it starts in normal quality instead")
            // Opened afresh where JioSaavn's isn't known yet, so it's still asked for.
            val address = ExternalStreams.saavnFor(item.mediaId)?.let { externalStreamUri(item.mediaId, it.key) } ?: trackUri(item.mediaId)
            player.replaceMediaItem(index, item.buildUpon().setUri(address).setMimeType(null).build())
        }
    }

    /** Whether all of the stream [uri] is in the song cache. */
    private fun keptWhole(uri: Uri): Boolean = preloadCache?.cache?.let { cache ->
        // A song opened on its FLAC from the start is there under its whole address.
        listOfNotNull(cacheKeyOf(uri), uri.toString()).any { AudioCache.holdsWhole(cache, it) }
    } == true

    /** Whether a song may be started on lossless, or moved to it. */
    private fun losslessWanted() = ExternalStreams.allowed(true) && !ExternalStreams.slowHold()

    private val draining = Draining()

    /** Moves a lossless song coming in slower than it plays onto normal quality while there's still some of it left to play. */
    private suspend fun guardBuffer() {
        while (true) {
            delay(1_000)
            val player = mediaSession?.player as? ExoPlayer ?: continue
            if (!player.playWhenReady) playWhenReadyFlow(player).first { it }
            if (!player.isPlaying || PlaybackRequests.switchingStream || swapRamping || crossfade?.blending == true) continue
            val item = player.currentMediaItem ?: continue
            val id = item.mediaId
            val uri = item.localConfiguration?.uri?.let(::selectedUri) ?: continue
            // Once a song. One picked by hand is left until it really stops (see [watchStall]).
            if (id == tooSlowFor) continue
            val rendition = externalStreamKeyOf(uri)?.let { ExternalStreams.get(id, it) }?.takeIf { it.lossless } ?: continue
            // All of it is in already.
            if (player.duration > 0 && player.bufferedPosition >= player.duration - 1_000) continue
            // Asked at each look while a lossless song is still coming in, so it's known which it was on when
            // the signal goes; not for any other song, as it takes several calls into Android each time.
            // On Wi-Fi too, at the edge of its reach: there it may also be that file's server, and the hold is soon over.
            val mobile = ExternalStreams.onMobileData()
            if (rendition.picked) continue
            // How it came in on one connection says nothing about the other.
            if (!draining.look("$mobile $uri", player.bufferedPosition - player.currentPosition, player.isLoading)) continue
            Log.w(TAG, "Lossless stream for $id is running out at ${player.currentPosition}ms; moving to normal quality")
            tooSlowFor = id
            stalls = id to 0
            holdLossless(rendition, mobile)
            upgradeJob?.cancel()
            upgradeAsked = false
            NerdStats.onUpgrade(null)
            if (player.duration > 0 && player.duration - player.currentPosition < UPGRADE_MIN_REMAINING_MS) continue
            upgradeJob = scope.launch { swapToUpgrade(player, id, fallbackUri(id, uri), quiet = true) }
        }
    }

    /**
     * A better stream that stops to buffer mid-song and doesn't come back
     * within [STALL_FALLBACK_MS] goes back to the stream the song started on,
     * from where it stopped, the way a failed one does: a hi-res file over a
     * weak connection shouldn't leave the music standing still. One that keeps
     * stopping for less goes back too, after [SHORT_STALLS_HOLD] stops.
     */
    private fun watchStall(state: Int) {
        stallJob?.cancel()
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem
        val uri = item?.localConfiguration?.uri
        // A song started on its better stream has it behind its start-up address.
        val better = uri?.let(::selectedUri)?.takeIf { isUpgradedUri(it) || externalStreamKeyOf(it) != null }
        val at = player.currentPosition
        // Only mid-song: the start and a seek buffer by design.
        // Nor while another stream is loading beside it, which is what may be starving it.
        val counts = at >= STALL_MIN_POSITION_MS && !PlaybackRequests.switchingStream
        val tooOften = shortStalls.state(state, player.playWhenReady, better?.takeIf { counts }?.toString())
        if (state != Player.STATE_BUFFERING || item == null || better == null || at < STALL_MIN_POSITION_MS) return
        Log.d(TAG, "Better stream for ${item.mediaId} buffers at ${at}ms")
        stallJob = scope.launch {
            if (!tooOften) delay(STALL_FALLBACK_MS)
            if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return@launch
            if (player.currentMediaItem?.localConfiguration?.uri != uri || kotlin.math.abs(player.currentPosition - at) > 1_000) return@launch
            Log.w(TAG, "Better stream for ${item.mediaId} ${if (tooOften) "kept stopping" else "stalled for ${STALL_FALLBACK_MS}ms"} at ${at}ms; back to the one before it")
            StreamResolver.dropUpgrade(item.mediaId)
            val stalled = selectedUri(uri)
            // Before it's let go of, and before the stream to go back to is chosen: this says whether that may be lossless.
            noteStall(item.mediaId, tooOften, externalStreamKeyOf(stalled)?.let { ExternalStreams.get(item.mediaId, it) })
            externalStreamKeyOf(stalled)?.let { ExternalStreams.failed(item.mediaId, it) }
            val index = player.currentMediaItemIndex
            swappingTo = item.mediaId
            player.swapStream(index, item.buildUpon().setUri(fallbackUri(item.mediaId, stalled)).setMimeType(null).build())
            updateExternalStats()
            applyLoudness()
            player.seekTo(index, at)
            player.prepare()
            PlaybackRequests.report("The better stream kept stopping, so this song went back to the one before it")
            if (item.mediaId != tooSlowFor && !ExternalStreams.slowHold()) upgradeAgainSoon(item.mediaId)
        }
    }

    private var savedCopyJob: Job? = null

    /** When a downloaded song last went to its file because its stream didn't come. */
    private var savedCopyAt = 0L

    /**
     * A downloaded song set to stream, whose stream doesn't come: after [SAVED_COPY_MS] it plays
     * its file, from where it stands. A connection that is there but gives nothing (a weak signal,
     * mobile data turned off for the app) throws no error, so [recover] never sees it, and the
     * song stood still with its file on the phone. The songs after it go to theirs sooner.
     */
    private fun watchSavedCopy() {
        savedCopyJob?.cancel()
        val player = mediaSession?.player as? ExoPlayer ?: return
        if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        // A music video is asked for by hand, and its file has no picture.
        if (videoIdOf(uri) == null || isVideoUri(uri) || isVideoOnlyUri(uri)) return
        if (Downloads.playbackEntry(item.mediaId)?.state != com.opentune.data.download.DownloadState.DONE) return
        val again = savedCopyAt != 0L && SystemClock.elapsedRealtime() - savedCopyAt < SAVED_COPY_AGAIN_MS
        savedCopyJob = scope.launch {
            delay(if (again) SAVED_COPY_SOON_MS else SAVED_COPY_MS)
            // Another player may be sounding the song while this one loads its new stream.
            while (PlaybackRequests.switchingStream) delay(200)
            if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return@launch
            if (player.currentMediaItem?.localConfiguration?.uri != uri) return@launch
            val file = com.opentune.data.download.Downloads.fileFor(item.mediaId) ?: return@launch
            Log.w(TAG, "Stream for ${item.mediaId} didn't come; playing its download")
            savedCopyAt = SystemClock.elapsedRealtime()
            upgradeJob?.cancel()
            NerdStats.onUpgrade(null)
            stallJob?.cancel()
            val index = player.currentMediaItemIndex
            val at = player.currentPosition
            swappingTo = item.mediaId
            player.swapStream(index, item.buildUpon().setUri(android.net.Uri.fromFile(file)).setMimeType(null).build())
            updateExternalStats()
            applyLoudness()
            player.seekTo(index, at)
            player.prepare()
        }
    }

    private var videoStallJob: Job? = null

    /**
     * A music video that stops to buffer mid-song and doesn't come back
     * within [VIDEO_STALL_MS] steps its picture down a rung, from where it
     * stopped: the resolver forgets the stalled stream and picks a lighter
     * one (see [StreamResolver.stepDownVideo]), and the item is rebuilt on
     * it, the way a stalled better stream falls back. At most
     * [MAX_VIDEO_STEPS] a song — a connection that can't hold the lightest
     * useful picture won't be fixed by another swap.
     */
    private fun watchVideoStall(state: Int) {
        videoStallJob?.cancel()
        if (state != Player.STATE_BUFFERING) return
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem ?: return
        val uri = item.localConfiguration?.uri ?: return
        // Once prepared, the item reads as its picture side (the merged source's lead).
        if (!isVideoUri(uri) && !isVideoOnlyUri(uri)) return
        if (videoStepOf(uri) >= MAX_VIDEO_STEPS) return
        // Even a chosen size steps down when it cannot play: a picture that
        // moves beats a chosen one frozen. It stays there: climbing back, it
        // stalled again, over and over.
        // Only mid-song: the start and a seek buffer by design.
        if (player.currentPosition < STALL_MIN_POSITION_MS) return
        val at = player.currentPosition
        videoStallJob = scope.launch {
            delay(VIDEO_STALL_MS)
            if (player.playbackState != Player.STATE_BUFFERING || !player.playWhenReady) return@launch
            if (player.currentMediaItem?.localConfiguration?.uri != uri || kotlin.math.abs(player.currentPosition - at) > 1_000) return@launch
            if (!StreamResolver.stepDownVideo(item.mediaId)) return@launch
            Log.w(TAG, "Music video for ${item.mediaId} stalled for ${VIDEO_STALL_MS}ms at ${at}ms; stepping its picture down")
            val index = player.currentMediaItemIndex
            stepUpJob?.cancel()
            swappingTo = item.mediaId
            StreamResolver.clearVideoRefusal(item.mediaId)
            player.swapStream(index, item.buildUpon().setUri(videoStreamUri(item.mediaId, videoStepOf(uri) + 1)).build())
            updateExternalStats()
            applyLoudness()
            player.seekTo(index, at)
            player.prepare()
            PlaybackRequests.report("The video kept stopping, so its quality stepped down to match the connection")
        }
    }

    /** The stream the song last switched from, to go back to if the new one fails. */
    private var beforeSwap: Pair<String, android.net.Uri>? = null

    /**
     * Where [mediaId] goes when its better stream [failed] or stalled: back to the stream it
     * played before the switch (a lower FLAC, or JioSaavn), else JioSaavn while it has the
     * song, and YouTube's own only when there's neither. It went straight to YouTube when
     * JioSaavn's link was more than a few minutes old.
     */
    private fun fallbackUri(mediaId: String, failed: android.net.Uri?): android.net.Uri {
        beforeSwap?.takeIf { it.first == mediaId }?.second?.takeIf { it != failed }
            ?.let(::externalStreamKeyOf)?.takeIf { key -> ExternalStreams.get(mediaId, key)?.let { !(it.lossless && ExternalStreams.slowHold()) } == true }
            ?.let { return externalStreamUri(mediaId, it) }
        ExternalStreams.saavnFor(mediaId)?.let { return externalStreamUri(mediaId, it.key) }
        return youtubeFallbackUri(mediaId)
    }

    /**
     * After a fallback, the upgrade runs again once the song is sounding: the file that
     * failed is off the list, so the next verified one is tried, rather than the song
     * staying on the fallback to its end.
     */
    private fun upgradeAgainSoon(mediaId: String) {
        // A few tries a song: a link that keeps failing on a weak signal otherwise went round
        // fetch, fall back and fetch again for as long as the song played.
        val tries = if (againSoon.first == mediaId) againSoon.second + 1 else 1
        againSoon = mediaId to tries
        if (tries > AGAIN_SOON_TRIES) { Log.i(TAG, "Not upgrading $mediaId again: it fell back $AGAIN_SOON_TRIES times"); return }
        scope.launch {
            delay(FALLBACK_RETRY_MS * (1L shl (tries - 1)))
            val player = mediaSession?.player ?: return@launch
            if (player.currentMediaItem?.mediaId == mediaId && upgradeJob?.isActive != true) scheduleUpgrade(quiet = true)
        }
    }

    private var againSoon: Pair<String, Int> = "" to 0

    private var offlineRecovery: Job? = null

    /** The song whose stream last lost its connection, and how many times in a row. */
    private var networkTries: Pair<String, Int> = "" to 0

    /** The add-on file last renewed after breaking partway, and how many times; see [recover]. */
    private var addonRetries: Pair<String, Int> = "" to 0
    private var addonRetry: Job? = null

    /** Chapters and episodes whose file was found broken and fetched again, this run. */
    private val repaired = HashSet<String>()

    private fun recover(error: PlaybackException) {
        val player = mediaSession?.player as? ExoPlayer ?: return
        val item = player.currentMediaItem ?: return
        val mediaId = item.mediaId
        val logId = if (spokenDownload(mediaId)) "spoken audio" else mediaId
        fun fallbackUri() = if (spokenDownload(mediaId)) trackUri(mediaId) else streamUri(mediaId, upgraded = false)
        val uri = item.localConfiguration?.uri?.let(::selectedUri)
        if (uri?.scheme == "file" && error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND &&
            com.opentune.data.download.downloadable(mediaId) && Downloads.playbackEntry(mediaId)?.path != uri.path) {
            // A removed file may have been replaced under another ID while it was queued.
            val replacement = Downloads.fileFor(mediaId)?.let { android.net.Uri.fromFile(it) }
                ?: fallbackUri()
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            player.swapStream(index, item.buildUpon().setUri(replacement).setMimeType(null).build())
            player.seekTo(index, position)
            player.prepare()
            return
        }
        if (uri?.scheme == "file" &&
            error.errorCode in setOf(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED, PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED) &&
            Downloads.playbackEntry(mediaId)?.path == uri.path) {
            // Old versions could mark a bad ranged response as complete. Repair it
            // and let playback use the network instead of retrying the same file. Under whichever
            // of its IDs it was played: left as it was, the next try offline would find it again.
            Downloads.playbackEntry(mediaId)?.song?.let { owner ->
                Downloads.markBroken(owner.videoId)
                // A long file the host itself has broken would come back the same each time: once, then it's streamed.
                if (!spokenDownload(owner.videoId) || repaired.add(owner.videoId)) Downloads.enqueue(this, owner.toSong())
            }
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            player.swapStream(index, item.buildUpon().setUri(fallbackUri()).setMimeType(null).build())
            player.seekTo(index, position)
            player.prepare()
            return
        }
        // A downloaded song that couldn't stream (no internet, or the connection dropped)
        // plays on from its file.
        val file = if (uri?.scheme != "file") com.opentune.data.download.Downloads.fileFor(mediaId) else null
        if (file != null && (error.errorCode in IO_ERRORS || !AppSettings.isOnline())) {
            Log.w(TAG, "Stream for $logId failed (${error.errorCodeName}); playing its download")
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            player.swapStream(index, item.buildUpon().setUri(android.net.Uri.fromFile(file)).setMimeType(null).build())
            updateExternalStats()
            applyLoudness()
            player.seekTo(index, position)
            player.prepare()
            return
        }
        // Loss of connectivity is not evidence that this recording or source is bad: a
        // lossless stream that lost its connection is not marked failed or swapped for a
        // lesser one. Keep the queue, source and position; resume only if the listener still
        // wants play. The error can come before Android notices the network is gone, so one
        // that reads as a dropped connection counts too, for a few tries on the same song.
        val dropped = NetworkFailure.of(error) && networkTries.let { (id, n) -> id != mediaId || n < MAX_NETWORK_TRIES }
        if (error.errorCode in IO_ERRORS && (!AppSettings.isOnline() || dropped)) {
            networkTries = mediaId to (if (networkTries.first == mediaId) networkTries.second + 1 else 1)
            // One connection dropped is mostly just that, and the song is silent by now.
            var wait = if (networkTries.second == 1 && AppSettings.isOnline()) RECONNECT_FIRST_MS else RECONNECT_MS
            offlineRecovery?.cancel()
            offlineRecovery = scope.launch {
                while (player.currentMediaItem?.mediaId == mediaId && player.playWhenReady) {
                    delay(wait)
                    wait = RECONNECT_MS
                    if (AppSettings.isOnline()) {
                        if (player.currentMediaItem?.mediaId == mediaId && player.playWhenReady && player.playerError != null) player.prepare()
                        break
                    }
                }
            }
            return
        }
        val raw = item.localConfiguration?.uri
        val chosenHeight = raw?.let(::videoHeightOf) ?: 0
        if (raw != null && chosenHeight > 0 && (isVideoUri(raw) || isVideoOnlyUri(raw))) {
            // A size the listener chose wouldn't play (this phone couldn't decode it after all,
            // or its link was refused): the video goes on at Auto, where it stands, and stays on
            // Auto for the session. If Auto fails too, the branch below takes it back to the song.
            Log.w(TAG, "Music video for $logId failed at ${chosenHeight}p (${error.errorCodeName}); trying Auto")
            autoVideoOnly += mediaId
            StreamResolver.forgetVideo(mediaId)
            val cache = AudioCache.get(this)
            scope.launch(Dispatchers.IO) { runCatching { cacheKeyOf(videoOnlyUri(mediaId, height = chosenHeight))?.let(cache::removeResource) } }
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            swappingTo = mediaId
            StreamResolver.clearVideoRefusal(mediaId)
            player.swapStream(index, item.buildUpon().setUri(videoStreamUri(mediaId)).setMimeType(null).build())
            player.seekTo(index, position)
            player.prepare()
            PlaybackRequests.report(com.opentune.i18n.Tr.f("The video couldn't play at {0}, so it's back on Auto", "${chosenHeight}p"))
            return
        }
        if (raw != null && (isVideoUri(raw) || isVideoOnlyUri(raw))) {
            // The music video wouldn't play (no stream unlocked, the link was refused, or
            // this phone can't decode it). The song itself is fine: back to its audio at the
            // same place, out of video mode, rather than the retry and skip below, which
            // took the listener to the next song for tapping Video. The held picture is
            // forgotten, so the next tap resolves afresh.
            Log.w(TAG, "Music video for $logId failed (${error.errorCodeName}); back to the song")
            StreamResolver.forgetVideo(mediaId)
            // The video's cache key doesn't say which format filled it: a half-cached
            // picture from one format, finished from another, never parses. Cleared, so
            // the next try starts clean.
            val cache = AudioCache.get(this)
            scope.launch(Dispatchers.IO) {
                (0..MAX_VIDEO_STEPS).forEach { step ->
                    runCatching { cacheKeyOf(videoOnlyUri(mediaId, step))?.let(cache::removeResource) }
                }
            }
            if (videoModeSongId == mediaId) videoModeSongId = null
            val back = audioUriFor(mediaId)
            if (videoAudioStash?.first == mediaId) videoAudioStash = null
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            swappingTo = mediaId
            player.swapStream(index, item.buildUpon().setUri(back).setMimeType(null).build())
            updateExternalStats()
            applyLoudness()
            player.seekTo(index, position)
            player.prepare()
            return
        }
        // An add-on's file that broke partway (its link expired, the server dropped it): the add-on is
        // asked for a new link to the same file and the song carries on from where it stopped, before
        // it's given up for JioSaavn or YouTube's Opus. A couple of times a file; a link the add-on
        // can't renew, or one that breaks again after that, falls back as before.
        val addonKey = uri?.let(::externalStreamKeyOf)
        val addonFile = addonKey?.let { ExternalStreams.get(mediaId, it) }?.takeIf { it.addonId != null }
        if (addonKey != null && addonFile != null && error.errorCode in IO_ERRORS &&
            addonRetries.let { (key, n) -> key != addonKey || n < ADDON_RETRIES }) {
            addonRetries = addonKey to (if (addonRetries.first == addonKey) addonRetries.second + 1 else 1)
            val raw = item.localConfiguration?.uri
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            Log.w(TAG, "Add-on stream for $logId failed (${error.errorCodeName}) at ${position}ms; asking ${addonFile.provider} again")
            addonRetry?.cancel()
            addonRetry = scope.launch {
                val fresh = withContext(Dispatchers.IO) { runCatching { ExternalStreams.renewPlaying(mediaId, addonKey) }.getOrNull() }
                // Skipped, swapped or already playing again meanwhile: nothing to do.
                if (player.currentMediaItem?.mediaId != mediaId || player.currentMediaItem?.localConfiguration?.uri != raw || player.playerError == null) return@launch
                if (fresh != null) {
                    Log.i(TAG, "${addonFile.provider} gave $logId a new link; carrying on at ${position}ms")
                    player.seekTo(index, position)
                    player.prepare()
                } else {
                    // No new link to be had: on to the fallback below.
                    addonRetries = addonKey to ADDON_RETRIES
                    recover(error)
                }
            }
            return
        }
        if (uri != null && (isUpgradedUri(uri) || externalStreamKeyOf(uri) != null)) {
            Log.w(TAG, "Upgraded stream for $logId failed (${error.errorCodeName}); back to the one before it")
            StreamResolver.dropUpgrade(mediaId)
            externalStreamKeyOf(uri)?.let { ExternalStreams.failed(mediaId, it) }
            val index = player.currentMediaItemIndex
            val position = player.currentPosition
            swappingTo = mediaId
            player.swapStream(index, item.buildUpon().setUri(fallbackUri(mediaId, uri)).setMimeType(null).build())
            updateExternalStats()
            applyLoudness()
            player.seekTo(index, position)
            player.prepare()
            upgradeAgainSoon(mediaId)
            return
        }
        val permanent = generateSequence<Throwable>(error) { it.cause }
            .any { it is StreamResolver.PermanentlyUnplayableException }

        val tries = if (retried.first == mediaId) retried.second else 0
        if (!permanent && tries < RetryRule.tries(error)) {
            Log.w(TAG, "Retrying $logId after ${error.errorCodeName}")
            retried = mediaId to tries + 1
            player.prepare()
            return
        }
        failedInRow++
        if (failedInRow >= MAX_FAILED_IN_ROW) {
            Log.w(TAG, "$failedInRow tracks in a row failed (last: $logId, ${error.errorCodeName}); stopping")
            failedInRow = 0
            return
        }
        if (player.hasNextMediaItem()) {
            Log.w(TAG, "Skipping $logId after ${error.errorCodeName}")
            player.seekToNextMediaItem()
            player.prepare()
        }
    }

    /** Tracks in a row that failed and were skipped; see [recover]. */
    private var failedInRow = 0
    private var playedCheck: Job? = null

    /**
     * A track counts as working once it has really played for a while, not
     * when it first reports ready: a stream refused a few seconds in is
     * ready first and fails after. Until then its retry stays spent and
     * the failures in a row stand.
     */
    private fun watchPlayed(player: Player, playing: Boolean) {
        playedCheck?.cancel()
        if (!playing) return
        val id = player.currentMediaItem?.mediaId ?: return
        playedCheck = scope.launch {
            delay(PLAYED_OK_MS)
            if (player.isPlaying && player.currentMediaItem?.mediaId == id) {
                failedInRow = 0
                retried = "" to 0
                networkTries = "" to 0
            }
        }
    }

    private companion object {
        const val TAG = "PlaybackService"
        /** How long after music stops the service keeps Connect going with the app closed. */
        const val CONNECT_KEEP_MS = 10 * 60_000L

        /** How long another device's session waits for this phone's player to start after a hand-over. */
        const val HAND_OVER_WAIT_MS = 4_000L

        /** How long into a song with no figure YouTube is asked for one again. */
        const val LOUDNESS_RETRY_MS = 6_000L
        /** A change of level this far into a song is eased in; before, it's simply the song's level. */
        const val LOUDNESS_EASE_AFTER_MS = 1_500L
        /** What AutoMix may take of a song's start and end when it picks the length itself. */
        const val AUTOMIX_BLEND_MS = 20_000L
        /** When loudness is applied again after an output came or went: half a second on, then two seconds on. */
        val LOUDNESS_ROUTE_CHECKS_MS = listOf(500L, 1_500L)
        /** How long after a crossfade the song it carried in may still take over its level. */
        const val LOUDNESS_HAND_OVER_MS = 3_000L
        /** How long a file that didn't measure is left before it's tried again. */
        const val LOUDNESS_GIVE_UP_MS = 60_000L
        /** Easing a change of level in: a decibel a step, a step every 60 ms. */
        const val LOUDNESS_EASE_STEP_MB = 100
        const val LOUDNESS_EASE_STEP_MS = 60L
        /**
         * The volume broadcast comes from the system, so the receiver is
         * exported; a spoofed one only makes the gain re-read the real volume.
         */
        val VOLUME_RECEIVER_FLAGS = if (android.os.Build.VERSION.SDK_INT >= 33) Context.RECEIVER_EXPORTED else 0
        const val QUEUE_SAVE_MS = 5_000L
        /** A swap waits for the song to have played this much, with [UPGRADE_BUFFERED_MS] ahead of it... */
        const val UPGRADE_SETTLE_MS = 300L
        const val UPGRADE_BUFFERED_MS = 2_000L
        /** ...or for this long at most, when it's paused or slow to start. */
        const val UPGRADE_START_WAIT_MS = 6_000L
        /**
         * How many of those also have their FLAC found ahead, to start on it: each search asks every
         * add-on and reads the start of each file it verifies, and five songs' worth at once had the
         * file servers answering HTTP 429 by the time a song came to play.
         */
        const val PREFETCH_LOSSLESS_AHEAD = 2
        /** A near-ready verified FLAC gets priority before beginning an intermediate handoff. */
        const val SAAVN_HOLD_MS = 3_000L
        /** How often [guardQuality] looks, how far into a song it starts, how long between its tries, and how many a song gets. */
        const val GUARD_EVERY_MS = 1_000L
        const val VERIFIED_RETRY_GAP_MS = 2_000L
        const val GUARD_SETTLE_MS = 8_000L
        const val GUARD_GAP_MS = 12_000L
        const val GUARD_TRIES = 4
        /** After a fallback, how long the song sounds before the upgrade runs again. */
        const val FALLBACK_RETRY_MS = 3_000L
        /** Fallbacks a song may have before it stays on the stream that works. */
        const val AGAIN_SOON_TRIES = 3
        /** New links asked of an add-on for a file that broke partway, before it falls back. */
        const val ADDON_RETRIES = 2
        /** Paused this long, the player is stopped until Play (see [releaseWhenIdle]). */
        const val IDLE_RELEASE_MS = 10 * 60_000L
        /** Time Android's audio stack needs to see a USB DAC again after the direct driver releases it. */
        const val USB_HANDOFF_SETTLE_MS = 500L
        /** Songs ahead looked up at once; the nearest go first. */
        const val PREFETCH_AT_ONCE = 2
        /** How long the queue has to rest on a song before the ones after it are looked up. */
        const val PREFETCH_SETTLE_MS = 1_500L
        /** Songs a server queue carries on with when it runs out. */
        const val RADIO_FROM_SERVER = 25
        const val RADIO_REQUEST_MS = 12_000L
        /** How long after a skip AutoPlay's songs to come are put back in order. */
        const val STEER_AFTER_MS = 400L

        /**
         * Skip silence as the setting says: gaps of a second or more, below about -54 dBFS.
         * Media3's own default took anything under -30 dBFS for 0.1 s as silence, so quiet
         * intros, fade-ins and soft passages were cut and ducked and songs stuttered.
         */
        fun quietSilenceSkipper() = androidx.media3.exoplayer.audio.SilenceSkippingAudioProcessor(
            /* minimumSilenceDurationUs= */ 1_000_000L,
            /* silenceRetentionRatio= */ 0.2f,
            /* maxSilenceToKeepDurationUs= */ 2_000_000L,
            /* minVolumeToKeepPercentageWhenMuting= */ 0,
            /* silenceThresholdLevel= */ 64,
        )
        /** AutoPlay's songs are replaced at most this often, so the queue doesn't churn. */
        const val RESTYLE_GAP_MS = 2 * 60_000L
        /** How much a song the listener chose themselves teaches the taste model, against one the queue chose. */
        const val OWN_CHOICE_WEIGHT = 0.4
        /** With "end of song", how long the song fades out before it stops. */
        const val END_FADE_MS = 15_000L
        /** Waits before each ask for radio: at once, then twice more if it fails. */
        val RADIO_RETRY_MS = longArrayOf(0L, 3_000L, 10_000L)
        /** An episode only jumps to its saved place if it hasn't got going yet. */
        const val RESUME_SLACK_MS = 5_000L
        /** A seek shorter than this goes nowhere. */
        const val SAME_PLACE_MS = 1_000L
        const val SEGMENT_POLL_MS = 250L
        const val SEGMENT_IDLE_POLL_MS = 1_000L
        const val SEGMENT_END_SLACK_MS = 500L
        /** The stream a VOLUME_CHANGED_ACTION is about (a hidden AudioManager extra). */
        const val EXTRA_VOLUME_STREAM = "android.media.EXTRA_VOLUME_STREAM_TYPE"
        /**
         * Outputs a person listens on privately, as opposed to the phone's
         * speaker. The BLE types are plain ints that older Android never reports.
         */
        val LISTENING_DEVICES get() = AudioOutputs.LISTENING
        /** A USB DAC or headset, the outputs exclusive mode takes. */
        val USB_OUTPUTS = setOf(AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET)
        val EXTERNAL_OUTPUTS get() = AudioOutputs.EXTERNAL
        const val ACTION_LIKE = "com.opentune.LIKE"
        /** The most songs a widget's start command plays. */
        private const val MAX_SENT_SONGS = 300
        const val ACTION_REPEAT = "com.opentune.REPEAT"
        val REPEAT_COMMAND = SessionCommand(ACTION_REPEAT, Bundle.EMPTY)
        const val ACTION_SHUFFLE = "com.opentune.SHUFFLE"
        val LIKE_COMMAND = SessionCommand(ACTION_LIKE, Bundle.EMPTY)
        val SHUFFLE_COMMAND = SessionCommand(ACTION_SHUFFLE, Bundle.EMPTY)
        /** Failed tracks in a row before playback stops on the error. */
        const val MAX_FAILED_IN_ROW = 3
        /** Playing this long means the track's stream really works. */
        const val PLAYED_OK_MS = 10_000L
        const val UPGRADE_MIN_REMAINING_MS = 20_000L
        /** Most songs a listener can have put back on their original stream at once (see revertHold). */
        const val REVERT_HOLD_MAX = 256
        /** A FLAC search that failed only on server errors: its erring add-ons are asked again after each of these waits. */
        val LOSSLESS_RETRY_MS = longArrayOf(3_000L, 6_000L, 12_000L)
        /** With a FLAC already found, the add-ons that erred are asked again after each of these waits. */
        val ERRED_RETRY_MS = longArrayOf(4_000L, 10_000L, 20_000L, 40_000L)
        /** A source's file is pinged with a read this size... */
        const val PING_BYTES = 65_536
        /** How much of a warmed 360p picture is cached ahead of the switch: its opening, not the whole file. */
        const val VIDEO_WARM_BYTES = 2L * 1024 * 1024
        /** ...and counted as not answering after this long. */
        const val PING_LIMIT_MS = 8_000L
        /**
         * An upgrade is fetched this far past the playing position before it's swapped in. With two
         * seconds, a connection too slow for the FLAC still got it, and the song stopped soon after.
         */
        const val AUDITION_AHEAD_MS = 6_000L
        /** It starts loading a little ahead, for the time the loading itself takes. */
        const val AUDITION_LEAD_MS = 1_500L
        const val AUDITION_TIMEOUT_MS = 12_000L
        /** Network and input errors (Media3's 2000s): what a lost connection fails with. */
        val IO_ERRORS = 2000..2999
        /** Errors in a row on one song that read as a dropped connection, while Android says it's online, before they count as the source failing. */
        const val MAX_NETWORK_TRIES = 4
        /** The first try again after a dropped connection comes almost at once; the ones after it wait. */
        const val RECONNECT_FIRST_MS = 200L
        const val RECONNECT_MS = 2_000L
        /** Tries at switching to the verified files, this far apart, before giving up for the song. */
        const val SWAP_ROUNDS = 4
        const val SWAP_ROUND_GAP_MS = 3_000L
        /** The volume dip around a swap: quickly down, gently back. */
        /** Each crossfade between the main player and the bridge. */
        const val BRIDGE_FADE_MS = 160L
        /** Each half of a hand-back without a blend: one player out, then the other in. */
        const val BRIDGE_CUT_MS = 70L
        /** Seeks at most to line the silent player up; the first says how long a seek takes here. */
        const val BRIDGE_ALIGN_TRIES = 4
        /** A stream further than this from the song's place isn't switched to. */
        const val BRIDGE_STEP_MAX_MS = 1_500L
        /** A first guess at how long a seek takes to sound, landed ahead by. */
        const val BRIDGE_SEEK_LEAD_MS = 120L
        const val BRIDGE_SETTLE_MS = 120L
        /** How long the bridge carries the song while the main player loads the new stream. */
        const val BRIDGE_CATCH_UP_MS = 8_000L
        const val SWAP_DIP_MS = 120L
        const val SWAP_RISE_MS = 260L
        /** Stuck buffering this long mid-song, a better stream gives way to the regular one. */
        const val STALL_FALLBACK_MS = 6_000L
        const val STALL_MIN_POSITION_MS = 3_000L
        /** A downloaded song waits this long for its stream before playing its file... */
        const val SAVED_COPY_MS = 4_000L
        /** ...and only this long when another one just did. */
        const val SAVED_COPY_SOON_MS = 1_000L
        const val SAVED_COPY_AGAIN_MS = 2 * 60_000L
        /** Stalls of its better streams after which a song stays on the regular one. */
        const val STALLS_HOLD = 2
        /** Short stops of its better stream after which a song goes back to the regular one. */
        const val SHORT_STALLS_HOLD = 3
        /** ...when they come within this long: three in an hour's mix are no trouble. */
        const val SHORT_STALLS_WITHIN_MS = 5 * 60_000L
        /** Buffering this soon after playing on from a seek is still the seek's. */
        const val SEEK_SETTLE_MS = 2_000L
        /** Stuck buffering this long mid-song, a music video's picture steps down a rung. */
        const val VIDEO_STALL_MS = 6_000L
        /** How often, a second apart, songs put back without an address are looked at again. */
        const val READDRESS_TRIES = 30
        /** How many times one song's picture may step down after stalls. */
        const val MAX_VIDEO_STEPS = 2
        const val FAR_BUFFER_MS = 15 * 60 * 1000
        const val FAR_BUFFER_BYTES = 48 * 1024 * 1024
        /** How far ahead a stream that a FLAC may replace is fetched; past the 30 s the player wants at least. */
        const val LOSSY_AHEAD_MS = 60_000L
        /** How far ahead a FLAC is fetched: a skip partway costs the part heard and this much. */
        const val FLAC_AHEAD_MS = 120_000L
        /** How much of a song ahead's FLAC is fetched before it plays, unless the whole of it is asked for. */
        const val FLAC_START_AHEAD_MS = 10_000L
        const val BACK_BUFFER_MS = 30_000
        /** Bounds on the loudness gain, in millibels: down 15 dB, up 9 dB at most (see loudnessGainDb for each level's own cap). */
        const val MIN_LOUDNESS_GAIN_MB = -1500
        const val MAX_LOUDNESS_GAIN_MB = 900

        /** Standard preload duration ahead (10s baseline on mobile data). */
        const val PRELOAD_STANDARD_US = 10_000_000L
        /** Boosted preload duration ahead on Wi-Fi (20s). */
        const val PRELOAD_WIFI_US = 20_000_000L
        const val DISCORD_SETTLE_MS = 800L
        /** How often a playing song's Discord card is re-anchored to the player's place. */
        const val DISCORD_REANCHOR_MS = 20_000L

        /** Codecs that are lossless whatever the stream around them says. */
        val DISCORD_LOSSLESS_CODECS = listOf("FLAC", "ALAC", "WAV", "AIFF", "DSD", "WavPack", "APE")

        /** Tracks ahead whose stream URLs are resolved early (2 baseline on mobile). */
        const val WARM_STANDARD_AHEAD = 2
        /** Tracks ahead resolved early on Wi-Fi (boosted to 3). */
        const val WARM_WIFI_AHEAD = 3

        /** Delay before warming neighbours, avoiding wasted fetches during rapid skips. */
        const val WARM_SETTLE_MS = 600L

        /** A little under StreamResolver's 20-minute URL lifetime. */
        const val WARM_TTL_MS = 15 * 60 * 1000L
    }
}

/**
 * The gain, in dB, for a song measured at [loudnessDb] against the -14 LUFS
 * reference: brought to the reference, moved by [level]'s offset, and lifted
 * no more than its cap. With the recording's [truePeakDb] known, Quiet and
 * Normal lift it as far as its peaks have room below [PEAK_CEILING_DB] instead,
 * so nothing is squeezed; Loud keeps its own cap, held by the limiter. With
 * [speakerHold] (the phone speaker, normalization held off there) it's never
 * negative: a song is only lifted, never cut.
 */
internal fun loudnessGainDb(
    loudnessDb: Double,
    level: com.opentune.data.settings.VolumeLevel,
    speakerHold: Boolean,
    truePeakDb: Double? = null,
): Double {
    val cap = if (truePeakDb != null && level != com.opentune.data.settings.VolumeLevel.LOUD)
        (PEAK_CEILING_DB - truePeakDb).coerceAtLeast(0.0)
    else level.maxGainDb.toDouble()
    val target = (-loudnessDb + level.offsetDb).coerceAtMost(cap)
    return if (speakerHold) target.coerceAtLeast(0.0) else target
}

/** The true peak, in dBTP, a lift may bring a measured recording's peaks up to. */
internal const val PEAK_CEILING_DB = -1.0


