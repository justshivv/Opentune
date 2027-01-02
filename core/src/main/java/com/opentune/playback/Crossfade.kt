package com.opentune.playback

import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.DebugLog as Log
import com.opentune.data.settings.AppSettings
import com.opentune.playback.mix.AutomixOptions
import com.opentune.playback.mix.MixAnalyzer
import com.opentune.playback.mix.MixLog
import com.opentune.playback.mix.MixPlan
import com.opentune.playback.mix.automixPlan
import com.opentune.playback.mix.blendTargets
import com.opentune.playback.mix.crossfadePlan
import com.opentune.playback.mix.mixGains

import com.opentune.playback.mix.stepCorrection
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/**
 * Blends the end of each song into the start of the next: a crossfade of a
 * set length, or Automix, which reads both songs and shapes the blend to them.
 *
 * The main player remains the media session's player. A second player buffers
 * the incoming song before its cue point, blends it over the outgoing song,
 * then keeps it audible until the main player is ready to take over the same
 * stream. Buffering and pauses do not advance the blend clock.
 *
 * A seek, or a skip once the blend is under way, cancels it; a pause or
 * audio-focus loss pauses both players. With fades on pause, play and skip
 * turned on, a skip by hand is itself a short blend (see [blendSkip]). Songs
 * of one album played in its order are never blended (see [albumRunsOn]).
 * The second player is released when playback returns to the main one.
 */
@OptIn(UnstableApi::class)
internal class Crossfade(
    private val scope: CoroutineScope,
    private val main: ExoPlayer,
    /** A second player built like the main one, with its own effects and the playing song's loudness. */
    private val newTail: () -> Tail,
    /** The exact stream the main player is playing for [item], so the tail plays the same file. */
    private val sameStream: (MediaItem) -> MediaItem?,
    /** The stream address to analyze for [item], or null to skip analysis. */
    private val analysisUri: (MediaItem) -> Uri?,
    private val analyzer: MixAnalyzer,
    /**
     * The main player's bass and the rest of its sound, each 0..1 against its volume, 1 and 1
     * untouched, for the bass swap (see [com.opentune.playback.dsp.BassSwap]).
     */
    private val mainBass: (bass: Float, rest: Float) -> Unit,
    /** True while something else (a quality swap) is moving the main player. */
    private val busy: () -> Boolean,
    /** True while the service itself puts the main player's song on another stream where it stands: no move of the listener's. */
    private val restreaming: () -> Boolean = { false },
    /** How long the main player's sound has been silent, as it's decoded (see DspAudioProcessor.meter). */
    private val silentMs: () -> Long = { 0L },
    /** How long the main player's sound has been silent as it's heard (see DspAudioProcessor.heardSilentMs). */
    private val heardSilentMs: () -> Long = { 0L },
    /** True when loudness normalization already brings both songs to one level, so a mix needn't. */
    private val levelled: (MediaItem, MediaItem) -> Boolean = { _, _ -> false },
    /** A song's length from its details, for a stream that doesn't say how long it is. */
    private val durationOf: (MediaItem) -> Long? = { null },
    /** Called as a mix starts: a search for a better stream for the ending song is called off, as it can't help now. */
    private val beforeMix: () -> Unit = {},
    /**
     * True while songs aren't to be mixed for now: casting, where another device makes the
     * sound and follows this player's every seek, so a mix's line-up seeks made it skip the
     * first seconds of each song and jump about, and the next song showed while it still
     * played the last.
     */
    private val held: () -> Boolean = { false },
) {
    /**
     * A second player and what to do when it's finished with. [level] gives it the
     * loudness gain of the song it has loaded, the same the main player will give
     * that song, so nothing jumps when the main player takes it over.
     */
    class Tail(
        val player: ExoPlayer,
        /** Its bass and the rest of its sound, against its volume, 1 and 1 untouched, for the bass swap. */
        val bass: (bass: Float, rest: Float) -> Unit,
        val level: () -> Unit = {},
        /** How long its sound has been silent, as it's decoded. */
        val silentMs: () -> Long = { 0L },
        /** How long its sound has been silent as it's heard. */
        val heardSilentMs: () -> Long = { 0L },
        val release: () -> Unit,
    )

    /** Where a transition is: the next song loading, the two blending, or the main player taking it over. */
    private enum class Phase { IDLE, LOADING, BLENDING, HANDOVER }

    /** The second player, carrying the next song in from its first moment until the main player takes it. */
    private var tail: Tail? = null
    private var mix: Job? = null
    private var ticker: Job? = null
    private var expectedNext: Pair<Int, String>? = null
    /** The queue entry of the song a transition under way is leaving. */
    private var playingIndex = C.INDEX_UNSET
    private var lastMixed: Pair<Int, String>? = null
    /** Tries at a transition for the song in [triesFor]: a next song that didn't load gets another go. */
    private var tries = 0
    /** A skip by hand that's waiting for its song to load: made the plain way if the blend can't be. */
    private var skipFallback: (() -> Unit)? = null
    private var triesFor: Pair<Int, String>? = null
    /** True while this class moves the main player itself, so its own seeks aren't read as the listener's. */
    private var handingOver = false
    @Volatile private var phase = Phase.IDLE
    /** The playing song went silent while the next one loaded: start now rather than at the mix point. */
    @Volatile private var urgent = false
    /** The transition view's clock through the blend under way, once the next song is heard. */
    @Volatile private var blendClock: com.opentune.playback.mix.BlendClock? = null

    // The plan for the playing song, worked out once it's near its end.
    private var plan: MixPlan? = null
    /** [plan] was made without the readings, time being short; the reading goes on, and a late plan is still taken. */
    private var planIsQuick = false
    /** A plan read after the quick one was already loading the next song: taken over if it can still be. */
    @Volatile private var latePlan: MixPlan? = null
    /** The readings [plan] was made from, for the log line at the mix. */
    private var readFor: Pair<com.opentune.playback.mix.Ending?, com.opentune.playback.mix.Opening?>? = null
    /**
     * How long, from asking the second player to play, until its sound is heard, learned from
     * each mix: the next song is cued this much further in, so it comes in on the beat rather
     * than being moved onto it once it plays.
     */
    private var startLagMs = START_LAG_MS
    /** Where the playing song's sound stops, as read from it; null when it couldn't be read. */
    @Volatile private var soundEndsMs: Long? = null
    /** For a song that couldn't be read: whether the rest of it, from where it went quiet, is silent. */
    private var restSilent: Boolean? = null
    private var restCheck: Job? = null
    private var restCheckFor: Pair<Int, String>? = null
    private var restCheckFrom = 0L
    private var planFor: Triple<Int, String, String>? = null
    /** Each reading for [planFor] as soon as it's in, before the other, for a plan that can't wait. */
    @Volatile private var gotEnding: com.opentune.playback.mix.Ending? = null
    @Volatile private var gotOpening: com.opentune.playback.mix.Opening? = null
    private var readingSince = 0L
    private var planning: Job? = null

    /** True while two songs are blending, when nothing else should move the main player's volume. */
    val blending: Boolean get() = tail != null

    private val settings get() = AppSettings.playback.value
    private val enabled get() = (settings.automix || settings.crossfadeSeconds > 0) && !held()

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            if (handingOver || tail == null || restreamed()) return
            // The old song ran to its end under the blend: the main player is on the next one now,
            // which the second player is already playing; it stays silent until the hand-over.
            if ((reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) && phase == Phase.BLENDING) {
                main.volume = 0f
                return
            }
            // The song ran out while a skip's song was still loading: the skip is still made.
            val skip = skipFallback.takeIf { reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT }
            bail()
            skip?.invoke()
        }

        override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK || handingOver || tail == null || restreamed()) return
            // Its stream opened again where it stood (a new link for a broken one): the hand-over goes on.
            if (phase == Phase.HANDOVER && old.mediaItemIndex == new.mediaItemIndex && abs(new.positionMs - old.positionMs) <= SAME_PLACE_MS) return
            bail()
        }

        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) {
            if (!handingOver && tail != null) bail(keepPlace = true, why = "the main player's speed changed")
        }

        override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
            if (handingOver || tail == null) return
            if (!stillExpected()) bail(keepPlace = true, why = "the queue changed")
        }

        override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
            if (phase != Phase.LOADING) tail?.player?.playWhenReady = main.playWhenReady && playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val t = tail?.player ?: return
            // Loading, the next song waits paused at its cue point whatever the player does.
            if (phase == Phase.LOADING) return
            t.playWhenReady = playWhenReady && main.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
        }
    }

    /**
     * Whether the change just told of is the service putting the main player's song on another
     * stream (it stalled, its link broke), and what that means for the mix. Taken for the
     * listener's own seek, it dropped the second player while that was the one being heard, and
     * the song went back to where the main player had stopped to load. During the hand-over the
     * second player plays on, and the main one is lined up with it once it sounds.
     */
    private fun restreamed(): Boolean {
        if (!restreaming()) return false
        when (phase) {
            Phase.HANDOVER -> Unit
            Phase.BLENDING -> bail(keepPlace = true, why = "the playing song went onto another stream")
            else -> bail()
        }
        return true
    }

    /** Where the second player has the song while it plays it for the main one, which is loading it; null otherwise. */
    fun carriedTo(): Long? = tail?.player?.takeIf { phase == Phase.HANDOVER && it.isPlaying }?.let { it.currentPosition + TAIL_LEAD_MS }

    fun start() {
        if (ticker?.isActive == true) return
        main.addListener(listener)
        // The playing song's time for the transition view; through a blend, the song coming in
        // carries it on, as it's what's heard.
        MixState.clock = {
            val c = blendClock
            val t = tail?.player
            if (c != null && t != null && phase != Phase.LOADING) c.at(t.currentPosition)
            else main.currentPosition
        }
        ticker = scope.launch {
            while (isActive) {
                // Mixing off, there's nothing to look out for until it's turned on.
                if (tail == null && mix?.isActive != true) AppSettings.playback.first { it.automix || it.crossfadeSeconds > 0 }
                val wait = runCatching { check() }.onFailure { Log.w(TAG, "Crossfade check failed", it) }.getOrDefault(POLL_MS)
                delay(wait)
            }
        }
    }

    fun release() {
        main.removeListener(listener)
        MixState.clock = null
        ticker?.cancel()
        ticker = null
        mix?.cancel()
        planning?.cancel()
        restCheck?.cancel()
        releaseTail()
        mainBass(1f, 1f)
        main.volume = 1f
    }

    /** Looks at where the song is and starts what's due; returns how long to wait before looking again. */
    private fun check(): Long {
        if (tail != null) {
            val expected = expectedNext
            if (!enabled || BitPerfectUsb.active ||
                (main.repeatMode == Player.REPEAT_MODE_ONE && expected != (main.currentMediaItemIndex to (main.currentMediaItem?.mediaId ?: ""))) ||
                (phase == Phase.LOADING && main.pauseAtEndOfMediaItems) ||
                !stillExpected()) {
                // A skip still loading its song is made the plain way: it was asked for.
                val skip = skipFallback
                bail(keepPlace = true, why = "mixing was turned off or the queue changed")
                skip?.invoke()
                return POLL_MS
            }
            // The next song is loading and the playing one's sound has ended for good: go now.
            if (phase == Phase.LOADING && !urgent && silentMs() >= SILENCE_NOTICED_MS) {
                val item = main.currentMediaItem
                val duration = main.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: item?.let(durationOf)
                val position = main.currentPosition
                if (item != null && duration != null && endedForGood(item, position, duration) && silentMs() >= silenceNeeded(position)) {
                    urgent = true
                    Log.d(TAG, "Automix: ${item.mediaId} went silent for good at ${MixLog.time(position)} while the next song loaded; starting it now")
                }
            }
            return SOON_MS
        }
        if (mix?.isActive == true || !enabled || BitPerfectUsb.active) return POLL_MS
        // Under repeat one the song is its own next entry — the player's own
        // next-entry index still names the queue's next song, which repeat
        // never reaches, and a lone song has no next entry at all. It is
        // brought in over its own ending, like any other next song.
        if (!main.isPlaying) return POLL_MS
        if (main.repeatMode != Player.REPEAT_MODE_ONE && !main.hasNextMediaItem()) return POLL_MS
        // The sleep timer stops at the end of this song: nothing of the next is brought in. A mix
        // played its first seconds, then the pause at the song's end stopped both halfway in.
        if (main.pauseAtEndOfMediaItems) return POLL_MS
        val item = main.currentMediaItem ?: return POLL_MS
        // Some streams (a FLAC sent as it's read) don't say how long they are; the song's details do.
        val duration = main.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: durationOf(item) ?: return POLL_MS
        if (duration < MIN_SONG_MS) return POLL_MS
        val key = main.currentMediaItemIndex to item.mediaId
        if (key == lastMixed) return POLL_MS
        val position = main.currentPosition
        val left = duration - position
        if (left > analyzeAhead()) return POLL_MS

        val nextIndex = if (main.repeatMode == Player.REPEAT_MODE_ONE) main.currentMediaItemIndex else main.nextMediaItemIndex
        val next = main.getMediaItemAt(nextIndex)
        // One album played in its order runs on as recorded.
        if (albumGuarded(main.currentMediaItemIndex, nextIndex)) return POLL_MS
        // Planned again if the next song changes (the queue was edited).
        val planKey = Triple(key.first, key.second, next.mediaId)
        if (planFor != planKey) {
            planFor = planKey
            plan = null
            planIsQuick = false
            latePlan = null
            readFor = null
            soundEndsMs = null
            gotEnding = null
            gotOpening = null
            readingSince = SystemClock.elapsedRealtime()
            planning?.cancel()
            // The pair shows in the transition view at once, its waves filled in once read.
            MixState.picture(MixState.Picture(
                MixState.Side.of(item, duration, null, null), MixState.Side.of(next, null, null, null),
                quickPlan(duration), settings.automix, reading = true,
            ))
            planning = scope.launch {
                val made = makePlan(item, next, duration)
                when {
                    plan == null || (planIsQuick && tail == null) -> { plan = made; planIsQuick = false }
                    // Too late for the mix point, but the next song is still only loading: it's cued again.
                    planIsQuick && phase == Phase.LOADING -> latePlan = made
                }
            }
        }
        // The song has gone silent near its end (a long fade to nothing, silence before the file
        // stops): the next song is loaded and started straight away. Seen as the sound is decoded,
        // so it works whether or not the song could be read ahead.
        val silent = left in MIN_LEFT_MS..SILENCE_WINDOW_MS && position > duration / 2 && silentMs() >= SILENCE_NOTICED_MS &&
                endedForGood(item, position, duration) && silentMs() >= silenceNeeded(position)
        // Still reading the songs: plan without them if time is short. The reading goes on, and
        // its plan is still taken if it comes in before the mix (see latePlan).
        // Whichever of the two readings is in already is used: one slow side (the next song's start
        // fetched over a slow network) held back the other, and both songs were mixed blind.
        val p = plan ?: if (silent || left <= quickPlanLeft()) quickPlan(duration, gotEnding, gotOpening).also {
            plan = it
            planIsQuick = true
            gotEnding?.let { e -> soundEndsMs = e.endMs }
            val without = when {
                gotEnding == null && gotOpening == null -> "without the readings"
                gotEnding == null -> "without the ending's reading"
                gotOpening == null -> "without the opening's reading"
                else -> "from the readings in so far"
            }
            Log.d(TAG, "Automix: planned $without " +
                "(${if (silent) "the song went silent" else "${left / 1000} s left"}, read for ${(SystemClock.elapsedRealtime() - readingSince) / 1000} s): " +
                MixLog.plan(item.mediaId, next.mediaId, gotEnding, gotOpening, it))
            MixState.upcoming.value?.let { pic -> MixState.picture(pic.copy(plan = it, reading = false)) }
        } else return SOON_MS
        if (!silent && position < p.mixAtMs - PREP_MS) return ((p.mixAtMs - PREP_MS - position) / 2).coerceIn(SOON_MS, POLL_MS)
        if (busy()) return SOON_MS
        if (triesFor != key) { triesFor = key; tries = 0 }
        tries++
        lastMixed = key
        beforeMix()
        begin(p, now = silent, into = nextIndex)
        return POLL_MS
    }

    private fun quickPlanLeft(): Long = PREP_MS + (if (settings.automix) maxOf(MAX_QUICK_MS, settings.automixSeconds * 1000L) else settings.crossfadeSeconds * 1000L) + 1_000

    private fun quickPlan(duration: Long, ending: com.opentune.playback.mix.Ending? = null, opening: com.opentune.playback.mix.Opening? = null): MixPlan =
        if (settings.automix) automixPlan(duration, ending, opening, automixOptions()) else crossfadePlan(duration, settings.crossfadeSeconds * 1000L, ending, opening)

    /** Automix as set in Settings: its length, how far it matches tempos, and whether it always mixes. */
    private fun automixOptions() = AutomixOptions(
        lengthMs = settings.automixSeconds.takeIf { it > 0 }?.times(1000L),
        tempoStretch = settings.tempoMatch.maxStretch,
        alwaysMix = settings.automixAlwaysMix,
    )

    /** Whether the entries at [from] and [to] are one album running on in its order, with the guard on. */
    private fun albumGuarded(from: Int, to: Int): Boolean {
        if (!settings.gaplessAlbums || from !in 0 until main.mediaItemCount || to !in 0 until main.mediaItemCount) return false
        return albumRunsOn(main.getMediaItemAt(from).albumSpot, main.getMediaItemAt(to).albumSpot,
            adjacent = to == from + 1 && !main.shuffleModeEnabled)
    }

    /**
     * A skip by hand to entry [target], blended: the song picked comes in on the second player
     * over [lengthMs], then the main player takes it over as at a song's end. False when it
     * can't be (nothing to blend with, a blend already under way, songs not to be mixed, one
     * album running on), and the skip is made the caller's way. Once true, the skip is made
     * whatever happens: if the song can't be brought in, [fallback] makes it the plain way.
     */
    fun blendSkip(target: Int, lengthMs: Long, fallback: () -> Unit): Boolean {
        if (!enabled || BitPerfectUsb.active || tail != null || mix?.isActive == true || busy()) return false
        if (!main.isPlaying || main.repeatMode == Player.REPEAT_MODE_ONE || main.pauseAtEndOfMediaItems) return false
        val from = main.currentMediaItemIndex
        if (target == from || target !in 0 until main.mediaItemCount) return false
        if (albumGuarded(from, target)) return false
        val item = main.currentMediaItem ?: return false
        val now = main.currentPosition
        val length = lengthMs.coerceIn(MIN_SKIP_BLEND_MS, MAX_SKIP_BLEND_MS)
        planning?.cancel()
        lastMixed = from to item.mediaId
        tries = MAX_TRIES
        return begin(MixPlan(mixAtMs = now, outEndMs = now + length, inFromMs = 0L, blendMs = length), now = false, into = target, onSkipFailed = fallback)
    }

    /**
     * How long the playing song, at [position], must have been silent (as it's decoded) to start
     * the next one now: a moment once its reading, or a read of the rest of its file, says its sound
     * is over; longer when nothing is known, so a pause before a last chord isn't taken for the end.
     * Decoded ahead of being heard, a short silence starts the next song about as the quiet is heard.
     */
    private fun silenceNeeded(position: Long): Long = when {
        soundEndsMs?.let { position >= it - END_SLACK_MS } == true -> SURE_SILENCE_MS
        restSilent == true -> SURE_SILENCE_MS
        else -> SILENCE_SKIP_MS
    }

    /**
     * Whether the quiet the playing song has gone into is its end, not a pause in it. Read
     * from the song: past where its sound stops. Not read: the rest of the file is checked
     * to be silent first (in the background; false until it's known), and failing that the
     * quiet has to last [UNSURE_SILENCE_MS]. So a quiet moment before a last chord never
     * starts the next song early.
     */
    private fun endedForGood(item: MediaItem, position: Long, duration: Long): Boolean {
        soundEndsMs?.let { return position >= it - END_SLACK_MS }
        val key = main.currentMediaItemIndex to item.mediaId
        // Sound was still to come after the last quiet spell; a later one is checked again.
        if (restCheckFor == key && restSilent == false && position - restCheckFrom > RECHECK_MS) restCheckFor = null
        if (restCheckFor != key) {
            restCheckFor = key
            restCheckFrom = position
            restSilent = null
            restCheck?.cancel()
            val uri = analysisUri(item)
            restCheck = if (uri == null) null else scope.launch {
                restSilent = runCatching { analyzer.restIsSilent(uri, position, duration) }
                    .onFailure { if (it is CancellationException) throw it }.getOrNull()
                Log.d(TAG, "Rest of ${item.mediaId} from ${position}ms silent: $restSilent")
            }
        }
        return when (restSilent) {
            true -> true
            false -> false
            null -> restCheck?.isActive != true && silentMs() >= UNSURE_SILENCE_MS
        }
    }

    /** How long before a song's end the two songs are read: sooner the harder Automix is set to work. */
    private fun analyzeAhead(): Long = when (settings.automixPerformance) {
        com.opentune.data.settings.AutomixPerformance.EFFICIENT -> ANALYZE_AHEAD_MS
        com.opentune.data.settings.AutomixPerformance.BALANCED -> ANALYZE_AHEAD_MS + 15_000
        com.opentune.data.settings.AutomixPerformance.PERFORMANCE -> ANALYZE_AHEAD_MS + 45_000
    }

    private suspend fun makePlan(item: MediaItem, next: MediaItem, duration: Long): MixPlan = kotlinx.coroutines.coroutineScope {
        val outUri = analysisUri(item)
        val inUri = analysisUri(next)
        suspend fun <T> read(block: suspend () -> T): T? = runCatching { block() }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        // Both songs at once, unless Automix is set to work one thread at a time.
        val together = settings.automixPerformance.threads > 1
        var ending: com.opentune.playback.mix.Ending? = null
        var opening: com.opentune.playback.mix.Opening? = null
        // A reading that fails (the end not fetched yet, a network blip) is tried again while
        // there's time: planned without it, the blend ran into the song's silent end or the next
        // one's silent start. The playing song's end comes from the network only once it's near,
        // by when the player would be fetching it anyway.
        var tries = 0
        while (true) {
            tries++
            val left = duration - main.currentPosition
            // Read early (Automix set to work harder), the end isn't in the cache yet: from the second
            // try it's fetched, as the player will fetch it anyway, rather than tried from the cache
            // until 45 s were left, and the plan was late.
            val network = left <= ENDING_FROM_NETWORK_MS || tries >= READ_TRIES || (tries >= 2 && analyzeAhead() > ENDING_FROM_NETWORK_MS)
            val endingRead = async(start = if (together) kotlinx.coroutines.CoroutineStart.DEFAULT else kotlinx.coroutines.CoroutineStart.LAZY) {
                (ending ?: outUri?.let { read { analyzer.ending(it, duration, network) } })?.also { gotEnding = it }
            }
            val openingRead = async(start = if (together) kotlinx.coroutines.CoroutineStart.DEFAULT else kotlinx.coroutines.CoroutineStart.LAZY) {
                (opening ?: inUri?.let { read { analyzer.opening(it) } })?.also { gotOpening = it }
            }
            ending = endingRead.await()
            opening = openingRead.await()
            if ((ending != null || outUri == null) && (opening != null || inUri == null)) break
            val now = duration - main.currentPosition
            if (tries >= READ_TRIES || now - READ_AGAIN_MS <= quickPlanLeft() + 2_000) break
            Log.d(TAG, "Automix: reading ${listOfNotNull("the ending of ${item.mediaId}".takeIf { ending == null }, "the start of ${next.mediaId}".takeIf { opening == null }).joinToString(" and ")} again in ${READ_AGAIN_MS / 1000} s (try $tries)")
            delay(READ_AGAIN_MS)
        }
        soundEndsMs = ending?.endMs
        readFor = ending to opening
        Log.d(TAG, "Automix: ${item.mediaId} → ${next.mediaId} read in ${"%.1f".format((SystemClock.elapsedRealtime() - readingSince) / 1000.0)} s " +
            "($tries ${if (tries == 1) "try" else "tries"}, ${(duration - main.currentPosition) / 1000} s left)")
        val p = if (settings.automix) automixPlan(duration, ending, opening, automixOptions())
        else crossfadePlan(duration, settings.crossfadeSeconds * 1000L, ending, opening)
        Log.d(TAG, MixLog.plan(item.mediaId, next.mediaId, ending, opening, p))
        MixState.picture(MixState.Picture(
            MixState.Side.of(item, duration, ending?.beat, ending?.wave, ending?.key),
            MixState.Side.of(next, null, opening?.beat, opening?.wave, opening?.key), p, settings.automix,
        ))
        p
    }

    /** What the player says while two songs blend, in place of the quality badge. */
    private fun label() = "Mixing"

    /**
     * One transition, start to finish:
     *
     * 1. The next song loads on the second player, paused at its cue point, while the
     *    playing song carries on: by the mix point it's buffered and starts at once.
     * 2. At the mix point (or straight away, when the playing song has gone silent) it
     *    starts, silent, at the playing song's tempo, and is put on its beat.
     * 3. The two blend, the bass traded over, until the playing song's end.
     * 4. The next song eases back to its own tempo.
     * 5. The main player moves to the same stream of the next song, silently, lines up
     *    with the second player, and takes the sound over in a crossover of two copies of
     *    the same moment, which can't be heard.
     *
     * If the next song can't load before the playing one ends, nothing is blended and the
     * songs play back to back as without a crossfade.
     *
     * For a skip by hand, [into] is the song picked and [onSkipFailed] makes the skip the
     * plain way if it can't be brought in. False when nothing was started.
     */
    private fun begin(p: MixPlan, now: Boolean, into: Int = main.nextMediaItemIndex, onSkipFailed: (() -> Unit)? = null): Boolean {
        val nextIndex = into
        if (nextIndex == C.INDEX_UNSET) return false
        val next = main.getMediaItemAt(nextIndex)
        val skip = onSkipFailed != null
        val t = runCatching { newTail() }.onFailure { Log.w(TAG, "Couldn't make the second player", it) }.getOrNull()
        if (t == null) { if (tries < MAX_TRIES) lastMixed = null; return false }
        skipFallback = onSkipFailed
        expectedNext = nextIndex to next.mediaId
        tail = t
        urgent = now
        phase = Phase.LOADING
        val tp = t.player
        tp.volume = 0f
        tp.playWhenReady = false
        // While they blend, the next song runs at the playing one's tempo; it eases back after.
        val baseSpeed = main.playbackParameters.speed
        var inSpeed = baseSpeed / p.outSpeed
        tp.playbackParameters = androidx.media3.common.PlaybackParameters(inSpeed, main.playbackParameters.pitch)
        // Its bass held back from the first moment, when the plan trades it over.
        if (p.bassSwap) t.bass(0f, 1f)
        tp.setMediaItem(next, p.inFromMs + cueLead(p, inSpeed))
        tp.prepare()
        val playing = main.currentMediaItemIndex
        playingIndex = playing
        val playingKey = main.currentMediaItemIndex to (main.currentMediaItem?.mediaId ?: "")
        val outId = main.currentMediaItem?.mediaId ?: "?"
        // Set once the next song is heard; a transition that ends before then may be tried again.
        var started = false
        // A skip whose song couldn't be brought in: it's made the plain way instead.
        var failed = false
        val loadingSince = SystemClock.elapsedRealtime()
        mix = scope.launch {
            var cur = p
            try {
                // 1. Loading, until it's due. A skip is due at once, and waits only so long.
                var lastPos = main.currentPosition
                var toldLate = false
                while (true) {
                    if (main.currentMediaItemIndex != playing) {
                        failed = skip
                        Log.d(TAG, "Automix $outId → ${next.mediaId}: the song ended before the next one could come in " +
                            "(${if (tp.playbackState == Player.STATE_READY) "it was ready" else "it hadn't loaded"}; " +
                            "${"%.1f".format((tp.bufferedPosition - tp.currentPosition) / 1000.0)} s buffered): played back to back")
                        return@launch
                    }
                    // Repeat one looped the song back to its start while its next
                    // play was still loading: the moment has passed unblended.
                    val posNow = main.currentPosition
                    if (posNow < lastPos - 2_000L) { failed = skip; return@launch }
                    lastPos = posNow
                    // The reading came in after a plan made without it: the next song is cued again, still paused.
                    latePlan?.let { late ->
                        latePlan = null
                        if (!skip && !urgent && posNow < late.mixAtMs - LATE_PLAN_MARGIN_MS) {
                            cur = late
                            inSpeed = baseSpeed / late.outSpeed
                            tp.playbackParameters = androidx.media3.common.PlaybackParameters(inSpeed, main.playbackParameters.pitch)
                            if (late.bassSwap) t.bass(0f, 1f)
                            tp.seekTo(late.inFromMs + cueLead(late, inSpeed))
                            Log.d(TAG, "Automix $outId → ${next.mediaId}: the readings came in late; taken over: " +
                                MixLog.plan(outId, next.mediaId, readFor?.first, readFor?.second, late))
                        }
                    }
                    val ready = tp.playbackState == Player.STATE_READY && (tp.bufferedPosition - tp.currentPosition >= READY_AHEAD_MS || tp.isLoading.not())
                    val due = skip || urgent || main.currentPosition >= cur.mixAtMs
                    if (ready && due) break
                    if (due && !ready && !toldLate) {
                        toldLate = true
                        Log.d(TAG, "Automix $outId → ${next.mediaId}: the next song isn't ready at the mix point " +
                            "(state ${tp.playbackState}, ${"%.1f".format((tp.bufferedPosition - tp.currentPosition) / 1000.0)} s buffered); waiting")
                    }
                    tp.playerError?.let { Log.w(TAG, "The next song didn't load (try $tries)", it); failed = skip; return@launch }
                    if (skip && SystemClock.elapsedRealtime() - loadingSince > SKIP_READY_MS) { failed = true; return@launch }
                    delay(FRAME_MS * 2)
                }
                skipFallback = null
                val dueAt = main.currentPosition
                val buffered = (tp.bufferedPosition - tp.currentPosition) / 1000.0
                // 2. In, silent, on the beat, at its own loudness gain.
                runCatching { t.level() }.onFailure { Log.w(TAG, "Couldn't set the next song's level", it) }
                phase = Phase.BLENDING
                MixState.start(label())
                // From here on the player shows the song coming in, with its own time.
                MixState.show(MixState.Showing(next, nextIndex,
                    durationMs = { tp.duration.takeIf { it > 0 } ?: durationOf(next) ?: 0L },
                    positionMs = { tp.currentPosition }))
                val askedAt = SystemClock.elapsedRealtime()
                tp.playWhenReady = main.playWhenReady && main.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE
                if (!sounding(tp, START_TIMEOUT_MS)) {
                    Log.w(TAG, "The next song didn't start sounding (try $tries)")
                    failed = skip
                    return@launch
                }
                started = true
                val lag = SystemClock.elapsedRealtime() - askedAt
                // The view's clock goes on from where the playing song is now, not the planned mix point.
                val outNow = if (main.currentMediaItemIndex == playing) main.currentPosition else cur.outEndMs
                blendClock = com.opentune.playback.mix.BlendClock(outNow, tp.currentPosition, cur.outSpeed)
                val step = if (cur.beatMs != null && !urgent) putOnBeat(tp, cur, inSpeed) else null
                Log.d(TAG, MixLog.start(outId, next.mediaId, cur, dueAt, outNow, buffered, lag, step, urgent, skip))
                // 3. The blend, over what's left of the playing song.
                val left = (cur.outEndMs - main.currentPosition).coerceAtLeast(MIN_LEFT_MS)
                val length = ((if (skip) cur.blendMs else if (urgent) minOf(cur.blendMs, URGENT_BLEND_MS) else minOf(cur.blendMs, left)) / baseSpeed).toLong().coerceAtLeast(1L)
                val levels = com.opentune.playback.mix.BlendLevels(main.volume, tp.volume)
                // Levelled here only when loudness normalization isn't doing it already.
                val matchLevels = cur.levelDb != 0f && main.currentMediaItem?.let { !levelled(it, next) } == true
                var gainAt = SystemClock.elapsedRealtime()
                fun setLevels(out: Float, into: Float) {
                    val at = SystemClock.elapsedRealtime()
                    val (a, b) = levels.towards(out, into, at - gainAt)
                    gainAt = at
                    main.volume = a
                    tp.volume = b
                }
                fun outgoingEnded() = main.currentMediaItemIndex != playing || main.playbackState == Player.STATE_ENDED
                val plan = cur
                var guarded = false
                // What the guard adds is let go of slowly, and the incoming song is held up for good
                // only once the outgoing one is over, never after a moment's quiet in it.
                val hold = com.opentune.playback.mix.GuardHold()
                var holdAt = SystemClock.elapsedRealtime()
                ramp(length, stop = { outgoingEnded() && tp.isPlaying },
                    canAdvance = { com.opentune.playback.mix.blendCanAdvance(main.isPlaying, tp.isPlaying, outgoingEnded()) },
                    onWaiting = {
                        tp.playerError?.let { throw it }
                        // The outgoing song is over and the main player is on the next one (muted, from
                        // its start) while the second player waits for its stream: the main player takes
                        // the song from where the second one has it, not from where it is itself.
                        if (outgoingEnded() && main.isPlaying && !tp.isPlaying) throw Interrupted("the next song stalled on the second player after the outgoing one ended")
                        // Either stream may buffer. Never mute the only one still sounding.
                        com.opentune.playback.mix.bufferingGains(main.isPlaying, tp.isPlaying)?.let { (out, into) -> setLevels(out, into) }
                        mainBass(1f, 1f)
                        t.bass(1f, 1f)
                    }) { q ->
                    MixState.progress(q * 0.92f)
                    val ended = outgoingEnded()
                    val outPos = if (ended) plan.outEndMs else main.currentPosition
                    val inPos = tp.currentPosition
                    // Silence as it's heard: the guard steps in for what's heard, not for what's
                    // decoded the better part of a second ahead of it.
                    val outQuiet = if (ended) Long.MAX_VALUE else heardSilentMs()
                    val inQuiet = t.heardSilentMs()
                    // The rest of each song by the plan, the bass traded over, and whatever the
                    // reading missed made safe: the two are never quiet together.
                    val now = blendTargets(plan, q, outPos, inPos, matchLevels, urgent, outQuiet, inQuiet, ended)
                    val planned = blendTargets(plan, q, outPos, inPos, matchLevels, urgent)
                    val (out, inc) = mixGains(plan, q, outPos, inPos, matchLevels, urgent)
                    if (!guarded && (now.inRest > inc + 0.01f || now.outRest > out + 0.01f)) {
                        guarded = true
                        Log.d(TAG, "Automix $outId → ${next.mediaId}: " + (if (now.inRest > inc) "the outgoing song has been silent ${if (ended) "(ended)" else "$outQuiet ms"} as heard; the next one brought up"
                            else "the next song has been silent $inQuiet ms as heard; the outgoing one kept up") +
                            " at ${(q * 100).toInt()}% (outgoing at ${MixLog.time(outPos)}, next at ${MixLog.time(inPos)})")
                    }
                    val clock = SystemClock.elapsedRealtime()
                    val (vo, vi) = hold.volumes(planned.outVolume to planned.inVolume, now.outVolume to now.inVolume, clock - holdAt,
                        outGone = ended || outQuiet >= com.opentune.playback.mix.GUARD_GONE_MS)
                    holdAt = clock
                    setLevels(vo, vi)

                    if (plan.bassSwap) {
                        // The bands are set in the effects, as the sound is processed, ahead of being heard.
                        val aheadQ = (q + BASS_LEAD_MS.toFloat() / length).coerceAtMost(1f)
                        // Ahead, so by the silence as it's decoded.
                        val ahead = blendTargets(plan, aheadQ, outPos + BASS_LEAD_MS, inPos + (BASS_LEAD_MS * inSpeed).toLong(),
                            matchLevels, urgent, if (ended) Long.MAX_VALUE else silentMs(), t.silentMs(), ended)
                        if (ahead.outVolume > 1e-3f) ahead.outBands.let { (b, r) -> mainBass(b, r) }
                        if (ahead.inVolume > 1e-3f) ahead.inBands.let { (b, r) -> t.bass(b, r) }
                    }
                }
                main.volume = 0f
                tp.volume = 1f
                mainBass(1f, 1f)
                t.bass(1f, 1f)
                // 4. Back to its own tempo.
                if (inSpeed != baseSpeed) easeSpeed(tp, baseSpeed)
                // 5. The main player takes the next song over.
                phase = Phase.HANDOVER
                handOver(tp, next, nextIndex)
                MixState.progress(1f)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is Interrupted) Log.w(TAG, "Mix $outId → ${next.mediaId} interrupted: ${e.message}")
                else Log.w(TAG, "Mix $outId → ${next.mediaId} interrupted; returning to the main player", e)
                // Once the next song has been heard, the main player goes on with it from where it
                // was heard, never from its start (nor back to the end of the outgoing one).
                if (started && tail === t) takeBack(t, next, nextIndex, playing, e.message ?: e.javaClass.simpleName)
            } finally {
                MixState.end()
                // That transition is over: the view waits for the next one to be planned.
                if (started) MixState.picture(null)
                blendClock = null
                phase = Phase.IDLE
                urgent = false
                if (skipFallback === onSkipFailed) skipFallback = null
                // However it ended, the main player is left at full level. A bail has taken the second player already.
                if (tail === t) {
                    mainBass(1f, 1f)
                    main.volume = 1f
                    releaseTail()
                    // The next song never came in, and the playing one still has time: another go.
                    val stillOn = main.currentMediaItemIndex to (main.currentMediaItem?.mediaId ?: "")
                    if (!started && tries < MAX_TRIES && stillOn == playingKey) lastMixed = null
                }
                // A blend into the song itself (repeat one) leaves that same song
                // playing: its next ending is another transition, not this one again.
                if (started && nextIndex == playingKey.first && next.mediaId == playingKey.second) {
                    lastMixed = null
                    triesFor = null
                    tries = 0
                }
                // The skip asked for is still made, the plain way.
                if (failed && !started) onSkipFailed?.invoke()
            }
        }
        return true
    }

    /**
     * How much further into the next song to cue it for [plan], played at [inSpeed]: by as much
     * as it plays in the time its player takes to be heard, so it comes in on the beat it was cued
     * on. Only for a plan that keeps the two in step.
     */
    private fun cueLead(plan: MixPlan, inSpeed: Float): Long = if (plan.beatMs == null) 0L else (startLagMs * inSpeed).toLong()

    /**
     * The main player, silent, onto the next song at the second player's place, on the very
     * stream the second player chose (so the two are the same recording), lined up with it,
     * then a crossover in a breath.
     */
    private suspend fun handOver(tp: ExoPlayer, next: MediaItem, nextIndex: Int) {
        val chosen = tp.currentMediaItem?.let(sameStream)
        handingOver = true
        try {
            val index = incomingIndex(next.mediaId, expectedNext?.first ?: nextIndex)
                ?: throw Interrupted("the next song is no longer in the queue")
            if (chosen != null && main.getMediaItemAt(index).mediaId == chosen.mediaId) {
                main.replaceMediaItem(index, chosen.buildUpon().setMediaMetadata(main.getMediaItemAt(index).mediaMetadata).build())
            }
            main.seekTo(index, tp.currentPosition + TAIL_LEAD_MS)
        } finally {
            handingOver = false
        }
        lineUp(follower = main, leader = tp)
        // A failed line-up may mean buffering, not merely a few milliseconds of drift.
        // Never fade away the audible tail until the replacement is actually sounding.
        var retryAt = 0L
        while (!main.isPlaying && tp.playbackState != Player.STATE_ENDED && tp.playerError == null) {
            if (!main.playWhenReady) { delay(FRAME_MS * 5); continue }
            val now = SystemClock.elapsedRealtime()
            if (main.playerError != null && now >= retryAt) {
                main.prepare()
                retryAt = now + 3_000L
            }
            if (sounding(main, START_TIMEOUT_MS)) lineUp(follower = main, leader = tp)
        }
        if (!main.isPlaying) {
            // The second player stopped (an error, or the song's end) before the main one sounded:
            // the main one is already at its place in the song, and is left to go on from there.
            Log.w(TAG, "Hand-over of ${next.mediaId}: the second player stopped (state ${tp.playbackState}, ${tp.playerError?.errorCodeName ?: "no error"}) " +
                "at ${MixLog.time(tp.currentPosition)} before the main player sounded; main player at ${MixLog.time(main.currentPosition)}")
            return
        }
        val d = drift(follower = main, leader = tp)
        // Two copies of one moment, crossed; a wider cross if they couldn't be brought closer.
        ramp(if (abs(d) <= MAX_DRIFT_MS) CROSSOVER_MS else WIDE_CROSSOVER_MS,
            canAdvance = { main.isPlaying },
            onWaiting = { tp.volume = 1f; main.volume = 0f }) { q ->
            tp.volume = 1f - q
            main.volume = q
        }
    }

    /** Eases [tp]'s speed to [speed] in small steps, so a tempo change is heard as a drift, not a jump. */
    private suspend fun easeSpeed(tp: ExoPlayer, speed: Float) {
        val from = tp.playbackParameters.speed
        for (i in 1..TEMPO_STEPS) {
            tp.playbackParameters = androidx.media3.common.PlaybackParameters(from + (speed - from) * i / TEMPO_STEPS, tp.playbackParameters.pitch)
            delay(TEMPO_STEP_MS)
        }
    }

    /**
     * Moves the next song (still all but silent) so its beats fall on the playing song's, and
     * learns from how far off it came in how late its player starts (see [startLagMs]), so the
     * next mix needs no move. Says how far off the beat it was, before and after.
     */
    private suspend fun putOnBeat(tp: ExoPlayer, p: MixPlan, inSpeed: Float): MixLog.Step {
        // A seek restarts the sound a little after the moment asked for; learned from each try.
        var lead = SEEK_LEAD_MS
        delay(SETTLE_MS)
        val first = stepCorrection(p, main.currentPosition, tp.currentPosition)
        // Behind by a little is the player starting late; by a lot, more likely a misread beat.
        if (abs(first) <= MAX_START_LAG_MS) startLagMs = (startLagMs + first / inSpeed * LAG_LEARNING).toLong().coerceIn(0L, MAX_START_LAG_MS)
        var off = first
        var moved = false
        for (i in 0 until STEP_TRIES) {
            if (abs(off) <= IN_STEP_MS) break
            tp.seekTo((tp.currentPosition + off + lead).coerceAtLeast(0L))
            moved = true
            if (!sounding(tp, START_TIMEOUT_MS)) break
            delay(SETTLE_MS)
            off = stepCorrection(p, main.currentPosition, tp.currentPosition)
            lead += off.coerceIn(-200L, 200L)
        }
        return MixLog.Step(first, off, moved)
    }


    /**
     * Brings [follower] to [leader]'s place in the same song, to within [ALIGNED_MS].
     * Each position counts from when its sound is heard, so once both have been playing a
     * moment they can be compared directly; a seek puts the follower right, and its
     * start-up delay is learned from each try.
     */
    private suspend fun lineUp(follower: ExoPlayer, leader: ExoPlayer): Boolean {
        var lead = TAIL_LEAD_MS
        repeat(ALIGN_TRIES) {
            if (!sounding(follower, START_TIMEOUT_MS * 2)) return false
            delay(SETTLE_MS)
            val d = drift(follower, leader)
            if (abs(d) <= ALIGNED_MS) return true
            // Further off than any start-up takes, it's in another place, and says nothing of the delay.
            if (abs(d) <= MAX_LEAD_MS) lead = (lead - d).coerceIn(0L, MAX_LEAD_MS)
            handingOver = true
            try { follower.seekTo(leader.currentPosition + lead) } finally { handingOver = false }
        }
        if (!sounding(follower, START_TIMEOUT_MS)) return false
        delay(SETTLE_MS)
        return abs(drift(follower, leader)) <= ALIGNED_MS
    }

    /** How far [follower] is ahead of [leader], the middle of a few readings so one odd reading doesn't count. */
    private suspend fun drift(follower: ExoPlayer, leader: ExoPlayer): Long {
        val readings = LongArray(DRIFT_READINGS)
        for (i in readings.indices) {
            readings[i] = follower.currentPosition - leader.currentPosition
            if (i < readings.lastIndex) delay(DRIFT_GAP_MS)
        }
        readings.sort()
        return readings[readings.size / 2]
    }

    /** Waits until [p] is playing and its position is moving, i.e. its sound is being heard. */
    private suspend fun sounding(p: ExoPlayer, timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs.coerceAtLeast(FRAME_MS)) {
        while (p.playbackState != Player.STATE_READY || !p.isPlaying) delay(FRAME_MS)
        val from = p.currentPosition
        while (p.currentPosition <= from) delay(FRAME_MS)
        true
    } == true

    /** Runs [step] from 0 to 1 over [ms] of playing time; paused time doesn't count, and [stop] skips to the end. */
    private suspend fun ramp(ms: Long, stop: () -> Boolean = { false },
                             canAdvance: () -> Boolean = { main.isPlaying || tail?.player?.isPlaying == true },
                             onWaiting: () -> Unit = {}, step: (Float) -> Unit) {
        var done = 0L
        var last = SystemClock.elapsedRealtime()
        while (true) {
            val now = SystemClock.elapsedRealtime()
            val advance = canAdvance()
            if (advance) done += (now - last).coerceAtLeast(0L)
            last = now
            if (!advance && !stop()) {
                onWaiting()
                delay(FRAME_MS)
                continue
            }
            val q = if (stop()) 1f else (done.toFloat() / ms).coerceIn(0f, 1f)
            step(q)
            if (q >= 1f) break
            delay(FRAME_MS)
        }
    }

    /** A mix ended by something other than its own course, after the next song was heard. */
    private class Interrupted(message: String) : Exception(message)

    /**
     * Whether the song the transition is bringing in is still in the queue where it's expected.
     * Once it's being heard, a change elsewhere in the queue (a song played by hand dropped from
     * before it, one added) only moves it: it's followed to its new place rather than given up.
     */
    private fun stillExpected(): Boolean {
        val expected = expectedNext ?: return true
        if (expected.first in 0 until main.mediaItemCount && main.getMediaItemAt(expected.first).mediaId == expected.second) return true
        if (phase == Phase.LOADING) return false
        val moved = incomingIndex(expected.second, expected.first) ?: return false
        expectedNext = moved to expected.second
        Log.d(TAG, "Automix: the queue changed under the mix; ${expected.second} moved from ${expected.first} to $moved, followed")
        return true
    }

    /** Where in the main player's queue the song [id] coming in is: the one playing, at [hint], or the next of that name. */
    private fun incomingIndex(id: String, hint: Int): Int? {
        val count = main.mediaItemCount
        if (count == 0) return null
        if (main.currentMediaItem?.mediaId == id) return main.currentMediaItemIndex
        if (hint in 0 until count && main.getMediaItemAt(hint).mediaId == id) return hint
        val from = main.currentMediaItemIndex.coerceAtLeast(0)
        return (0 until count).map { (from + it) % count }.firstOrNull { main.getMediaItemAt(it).mediaId == id }
    }

    /** True once the song coming in has been heard: from the outgoing song's end, or at a real share of the sound. */
    private fun heard(t: Tail, playing: Int): Boolean =
        phase == Phase.HANDOVER || t.player.volume >= HEARD_VOLUME ||
            (phase == Phase.BLENDING && (main.currentMediaItemIndex != playing || main.playbackState == Player.STATE_ENDED))

    /**
     * Puts the main player onto [next] at the place the second player has it, for a mix that
     * can't finish its own way once the next song has been heard: the main player was otherwise
     * left at full level wherever it was, on the outgoing song (which then ran into the next one
     * from its start) or on the next song from its own start, muted while the second player
     * played it. A second player still playing keeps the sound until the main one is heard.
     * Logs both places. False when there's nothing to keep (the song isn't in the queue, or it
     * was barely heard while the outgoing one still plays).
     */
    private suspend fun takeBack(t: Tail, next: MediaItem, nextIndex: Int, playing: Int, why: String, known: Boolean = false): Boolean {
        val tp = t.player
        val mainAt = main.currentPosition
        val mainOn = main.currentMediaItem?.mediaId
        if (!known && !heard(t, playing)) {
            Log.d(TAG, "Automix → ${next.mediaId}: $why before it was heard (at ${"%.2f".format(tp.volume)}); main player stays on $mainOn at ${MixLog.time(mainAt)}")
            return false
        }
        val index = incomingIndex(next.mediaId, expectedNext?.first ?: nextIndex)
        if (index == null) {
            Log.w(TAG, "Automix → ${next.mediaId}: $why, and it's no longer in the queue; main player stays on $mainOn at ${MixLog.time(mainAt)}")
            return false
        }
        val sounding = tp.playerError == null && tp.isPlaying
        val at = tp.currentPosition + if (sounding) TAIL_LEAD_MS else 0L
        Log.w(TAG, "Automix → ${next.mediaId}: $why; the main player takes it over at ${MixLog.time(at)} " +
            "(second player at ${MixLog.time(tp.currentPosition)}${if (sounding) ", still playing" else ", stopped"}; main player was on $mainOn at ${MixLog.time(mainAt)})")
        mainBass(1f, 1f)
        handingOver = true
        try {
            if (main.playerError != null || main.playbackState == Player.STATE_IDLE) main.prepare()
            if (sounding) main.volume = 0f
            main.seekTo(index, at)
        } finally {
            handingOver = false
        }
        if (!sounding) { main.volume = 1f; return true }
        // The second player carries the sound until the main one is heard, then a short crossover.
        if (!sounding(main, START_TIMEOUT_MS * 2)) { main.volume = 1f; return true }
        val v = tp.volume
        ramp(CROSSOVER_MS * 2, canAdvance = { main.isPlaying }) { q ->
            tp.volume = v * (1f - q)
            main.volume = q
        }
        return true
    }

    /**
     * The mix is given up: the second player's song fades out quickly. The listener moved on
     * (a seek, a skip), or, with [keepPlace], something else ended it ([why]): then, once the
     * next song has been heard, the main player goes on with it from where it was heard.
     */
    private fun bail(keepPlace: Boolean = false, why: String = "") {
        skipFallback = null
        mix?.cancel()
        val t = tail ?: return
        val keep = keepPlace && heard(t, playingIndex)
        val incoming = expectedNext
        // The tail is this fade's now; the cancelled mix leaves it alone.
        tail = null
        // The next song hadn't come in yet: this song may blend again (a seek back).
        // A blend into the song itself may too: its next ending is a new transition.
        if (t.player.volume == 0f || expectedNext == (main.currentMediaItemIndex to (main.currentMediaItem?.mediaId ?: ""))) lastMixed = null
        phase = Phase.IDLE
        urgent = false
        mainBass(1f, 1f)
        val nextItem = incoming?.let { (i, id) -> incomingIndex(id, i)?.let { main.getMediaItemAt(it) } }
        if (!keep || incoming == null || nextItem == null) {
            if (keepPlace) Log.d(TAG, "Automix: $why; the mix is given up (next song ${if (nextItem == null) "not in the queue" else "not heard yet"}), main player on ${main.currentMediaItem?.mediaId} at ${MixLog.time(main.currentPosition)}")
            main.volume = 1f
        }
        mix = scope.launch {
            try {
                // Whoever put the song on another stream seeks it back to its place next: after that.
                if (keep && restreaming()) yield()
                if (keep && incoming != null && nextItem != null) takeBack(t, nextItem, incoming.first, playingIndex, why, known = true)
                main.volume = 1f
                val v = t.player.volume
                val from = SystemClock.elapsedRealtime()
                while (isActive) {
                    val q = ((SystemClock.elapsedRealtime() - from).toFloat() / BAIL_MS).coerceIn(0f, 1f)
                    t.player.volume = v * (1f - q)
                    if (q >= 1f) break
                    delay(FRAME_MS)
                }
            } finally {
                main.volume = 1f
                close(t)
            }
        }
    }

    private fun releaseTail() {
        val t = tail ?: return
        tail = null
        close(t)
    }

    private fun close(t: Tail) {
        runCatching { t.player.stop() }
        runCatching { t.release() }
    }

    private companion object {
        const val TAG = "Crossfade"
        const val POLL_MS = 500L
        const val SOON_MS = 50L
        const val FRAME_MS = 10L
        const val MIN_SONG_MS = 30_000L
        /** How long before the end the two songs are read. */
        const val ANALYZE_AHEAD_MS = 45_000L
        /** The longest blend a plan made without reading the songs uses. */
        const val MAX_QUICK_MS = 6_000L
        /** The tail starts this long before the mix point, to line up in time. */
        const val PREP_MS = 15_000L
        /** Silence this long near a song's end, as it's decoded, and the next song starts, when nothing says it's the end. */
        const val SILENCE_SKIP_MS = 1_500L
        /** Silence this long, once the song's reading (or a read of the rest of its file) says its sound is over. */
        const val SURE_SILENCE_MS = 150L
        /** Silence this long and whether it's the song's end is looked into. */
        const val SILENCE_NOTICED_MS = 60L
        /** A failed reading is tried again after this, while there's time. */
        const val READ_AGAIN_MS = 3_000L
        const val READ_TRIES = 5
        /** The playing song's end is read from the network only this near it (until then, from the cache). */
        const val ENDING_FROM_NETWORK_MS = 45_000L
        /** A late plan is taken over only with this much time still before its mix point. */
        const val LATE_PLAN_MARGIN_MS = 300L
        /** Where a second player is first thought to be heard after it's asked to play; learned from each mix. */
        const val START_LAG_MS = 60L
        const val MAX_START_LAG_MS = 400L
        /** How much of each mix's measured start lag goes into the next guess. */
        const val LAG_LEARNING = 0.5
        /**
         * The bass is set this far ahead of the blend's place: it's changed in the effects, as the
         * sound is processed, which is about this far ahead of when it's heard (the output's buffer),
         * while the volumes act as it's heard.
         */
        const val BASS_LEAD_MS = 250L

        /** Silence this long counts as the end when the rest of the song couldn't be checked. */
        const val UNSURE_SILENCE_MS = 4_000L
        /** A reading of where the sound stops is trusted to within this. */
        const val END_SLACK_MS = 250L
        const val RECHECK_MS = 3_000L
        /** Only this near the end does silence count as the song's ending. */
        const val SILENCE_WINDOW_MS = 40_000L
        /** A silent ending's blend: the next song comes in quickly, over nothing. */
        const val URGENT_BLEND_MS = 1_200L
        /** Buffered this far ahead, the next song can start without stopping to load. */
        const val READY_AHEAD_MS = 3_000L
        const val WIDE_CROSSOVER_MS = 300L
        const val DRIFT_READINGS = 5
        const val DRIFT_GAP_MS = 25L
        const val MIN_LEFT_MS = 400L
        /** The tail is started this far ahead to cover its start-up; corrected after. */
        const val TAIL_LEAD_MS = 150L
        /** The most a follower is started ahead by. */
        const val MAX_LEAD_MS = 1_500L
        /** A seek to within this of where the player already was moves nothing. */
        const val SAME_PLACE_MS = 50L
        const val START_TIMEOUT_MS = 1_500L
        const val SETTLE_MS = 250L
        const val ALIGN_TRIES = 5
        const val ALIGNED_MS = 20L
        const val MAX_DRIFT_MS = 35L
        const val CROSSOVER_MS = 80L
        const val STEP_TRIES = 2
        /** The next song eases back to its own tempo over four seconds, too slowly to hear as a change. */
        const val TEMPO_STEPS = 40
        const val TEMPO_STEP_MS = 100L
        const val SEEK_LEAD_MS = 80L
        const val IN_STEP_MS = 15L
        const val BAIL_MS = 150L
        /** The song coming in at this level or more has been heard: a mix given up after goes on with it. */
        const val HEARD_VOLUME = 0.25f
        /** A transition whose next song won't load is tried this many times in all. */
        const val MAX_TRIES = 2
        /** A blended skip waits this long for its song to load before skipping the plain way. */
        const val SKIP_READY_MS = 2_000L
        const val MIN_SKIP_BLEND_MS = 300L
        const val MAX_SKIP_BLEND_MS = 3_000L
    }
}

/**
 * Whether two songs are blending now, and how far through, for the player to
 * show "Mixing" where the quality badge sits while it happens.
 */
object MixState {
    data class Mix(val label: String, val progress: Float)

    /** One song of a transition as the transition view shows it. */
    data class Side(
        val title: String, val artist: String, val artworkUrl: String?, val durationMs: Long?,
        val bpm: Double?, val wave: com.opentune.playback.mix.Wave?,
        /** The song's key on the Camelot wheel ("10A"), when it's clear. */
        val key: String? = null,
    ) {
        companion object {
            fun of(item: MediaItem, durationMs: Long?, beat: com.opentune.playback.mix.Beat?, wave: com.opentune.playback.mix.Wave?, key: com.opentune.playback.mix.Key? = null): Side {
                val m = item.mediaMetadata
                return Side(
                    m.title?.toString().orEmpty(), m.artist?.toString().orEmpty(),
                    m.extras?.getString(EXTRA_THUMB) ?: m.artworkUri?.toString(),
                    durationMs ?: item.mediaMetadata.durationMs,
                    beat?.takeIf { it.sure }?.bpm, wave, key?.camelot,
                )
            }
        }
    }

    /** The next transition, as planned: the two songs, where and how they meet; [reading] while they're still being read. */
    data class Picture(val out: Side, val into: Side, val plan: MixPlan, val automix: Boolean, val reading: Boolean = false)

    /**
     * Where the playing song is, on its own clock, for the transition view's playhead; carried
     * on through the blend by the song coming in. Read on the main thread only.
     */
    @Volatile var clock: (() -> Long)? = null
        internal set

    private val _picture = kotlinx.coroutines.flow.MutableStateFlow<Picture?>(null)
    val upcoming: kotlinx.coroutines.flow.StateFlow<Picture?> = _picture

    fun picture(p: Picture?) { _picture.value = p }

    private val _now = kotlinx.coroutines.flow.MutableStateFlow<Mix?>(null)
    val now: kotlinx.coroutines.flow.StateFlow<Mix?> = _now

    internal fun start(label: String) { _now.value = Mix(label, 0f) }
    internal fun progress(p: Float) { _now.value?.let { _now.value = it.copy(progress = p.coerceIn(0f, 1f)) } }
    internal fun end() { _now.value = null; _showing.value = null }

    /**
     * The song a mix is bringing in, for the player to show from the moment the mix starts
     * rather than once the main player takes it over: which queue entry it is, and its
     * time, read from the second player. Only ever read on the main thread.
     */
    class Showing(val item: MediaItem, val index: Int, val durationMs: () -> Long, val positionMs: () -> Long)

    private val _showing = kotlinx.coroutines.flow.MutableStateFlow<Showing?>(null)
    val showing: kotlinx.coroutines.flow.StateFlow<Showing?> = _showing

    internal fun show(s: Showing?) { _showing.value = s }

    /**
     * Where the song [id] a mix is bringing in is now, in a queue of [count] entries whose ids
     * [idAt] reads: still at [hint], the place it had when the mix began, or else the next entry
     * of that song after [current] (the song going out), round from the start if need be, as the
     * mix itself follows it there. Null once it's gone from the queue.
     */
    fun placeOf(id: String, hint: Int, current: Int, count: Int, idAt: (Int) -> String): Int? {
        if (count <= 0) return null
        if (hint in 0 until count && idAt(hint) == id) return hint
        val from = current.coerceIn(0, count - 1)
        return (1..count).asSequence().map { (from + it) % count }.firstOrNull { idAt(it) == id }
    }
}
