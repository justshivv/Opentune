package com.opentune.ui.wrapped

import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.opentune.data.DebugLog as Log
import com.opentune.data.history.Wrapped
import com.opentune.data.innertube.StreamResolver
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.lyrics.LyricsRepository
import com.opentune.data.lyrics.SongParts
import com.opentune.data.lyrics.lyricsOffset
import com.opentune.data.model.Song
import com.opentune.data.model.durationMillis
import com.opentune.data.settings.AppSettings
import com.opentune.playback.SongSources
import com.opentune.playback.isUpgradedUri
import com.opentune.playback.toMediaItem
import com.opentune.playback.trackUri
import com.opentune.playback.videoIdOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The music behind the Wrapped story: the songs you played most, each page with its
 * own (see [WrappedTune.soundtrack]), one melting into the next as the pages turn.
 * They play on short-lived players of the story's own, not the app's, so the queue,
 * the history and the notification are left as they were; they read songs as the
 * main player does (see [SongDeck]), a download from its file.
 *
 * Calm music made on the phone ([CalmMusic]) fills in whenever no song sounds: before
 * the story knows its songs, when no song in the history will play, or when one
 * won't load in time. So something always plays, and a song that fails is never an
 * error on the page.
 *
 * It holds the audio like any music: another app starting, or a call, quiets it, and
 * it comes back when they're done. It fades in when wanted and out when not, then
 * pauses where it is.
 */
internal class WrappedMusic(context: Context) {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val songs = SongDeck(app, scope) { settle() }
    private val calm = CalmMusic()

    private var wanted = false
    private val focusState = FocusState()
    private var closed = false
    private var soundtrack: List<Song?> = emptyList()
    private var page = 0
    private var hiding = false
    /**
     * Songs a page plays a moment of each before its own (see [WrappedTune.teasers]): for
     * each moment, the songs that could fill it, best first. Which is up: [stage].
     */
    private var leads: Map<Int, List<List<Song>>> = emptyMap()
    private var stage = 0
    /** Whether the moments' songs have been looked up (see [settle]). */
    private var scouted = false
    /** Waiting for a song before calm music fills in. */
    private var fallback: Job? = null

    private val attributes = android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener({ change ->
            focusState.changed(change)
            _lost.value = focusState.lost
            settle()
        }, main)
        .build()

    /** The song for each page, in the pages' order; null for a page with none. */
    fun setSoundtrack(list: List<Song?>, leads: Map<Int, List<List<Song>>> = emptyMap()) {
        if (closed || (list == soundtrack && leads == this.leads)) return
        soundtrack = list
        this.leads = leads
        Log.d(SongDeck.TAG, "Soundtrack: ${list.mapIndexed { i, s -> "$i=${s?.videoId}" }}, leads: ${leads.mapValues { (_, l) -> l.map { c -> c.map { s -> "${s.videoId} (${s.title} - ${s.artist})" } } }}")
        scouted = false
        settle()
    }

    /** The moments of page [p]: for each, the first of its songs not known to fail; gaps carry on with a neighbour's. */
    private fun leadsOf(p: Int): List<Song?> {
        val out = leads[p].orEmpty().map { c -> c.firstOrNull { !songs.unfit(it) } }.toMutableList()
        for (i in out.indices) if (out[i] == null) out[i] = out.getOrNull(i - 1)
        for (i in out.indices.reversed()) if (out[i] == null) out[i] = out.getOrNull(i + 1)
        return out
    }

    private val _lost = mutableStateOf(false)
    /** Whether the audio was taken for good or refused, so the story offers its music again. */
    val lost: State<Boolean> get() = _lost

    private val _playing = mutableStateOf<Song?>(null)
    /** The song heard now; null in silence or under the calm music. */
    val playing: State<Song?> get() = _playing

    /**
     * The story is on page [index]: its song comes in. While the page still [hides] what it
     * reveals, the music fades to silence, and its own song waits, ready, for the reveal.
     */
    fun cue(index: Int, hides: Boolean = false, stage: Int = 0) {
        if (closed || (index == page && hides == hiding && stage == this.stage)) return
        page = index
        hiding = hides
        this.stage = stage
        settle()
    }

    /** Whether the music should be heard: it fades in, or fades out and pauses where it is. */
    fun setAudible(on: Boolean) {
        if (closed) return
        wanted = on
        // Asked again whenever it isn't held: after a loss for good, Android never gives it back by itself.
        if (focusState.shouldAsk(on)) {
            focusState.answered(audio?.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            _lost.value = focusState.lost
        }
        settle()
    }

    /** The listener asked for the music again: forget the loss, so another one is told anew. */
    fun askedFor() { _lost.value = false }

    /** Fades out and lets go of the players and the audio; [then] runs on the main thread once it's quiet. */
    fun close(then: () -> Unit) {
        if (closed) return
        closed = true
        wanted = false
        fallback?.cancel()
        var left = 2
        val done = {
            if (--left == 0) {
                if (focusState.asked) audio?.abandonAudioFocusRequest(focus)
                scope.cancel()
                then()
            }
        }
        songs.close { done() }
        calm.close { done() }
    }

    /** Puts what plays in line with what's wanted: the page's song, calm music, or neither. */
    private fun settle() {
        if (closed) return
        val on = wanted && !focusState.held
        // The songs' addresses are looked up once the music is wanted, not on opening the story.
        if (on && !scouted) {
            scouted = true
            // The moments get two seconds each: a song that won't play has to be known well before.
            songs.scout(leads.values.flatten().flatten())
        }
        val own = soundtrack.getOrNull(page)
        val lead = leadsOf(page)
        val teasing = !hiding && stage < lead.size
        // Hushed for the moment before a reveal, its song waiting ready behind.
        val song = when {
            hiding -> null
            // None of the name's songs ready: what plays carries on, rather than giving away the top artist's.
            teasing -> lead[stage] ?: songs.playing ?: own
            else -> own
        }
        // A page's first song is the first of its leads, where it has some.
        fun opening(p: Int) = leadsOf(p).firstOrNull() ?: soundtrack.getOrNull(p)
        // What comes after, made ready behind: the next page's song, or every song of a page
        // whose names go by quickly, so none of them has to load in the moment it gets.
        Log.d(SongDeck.TAG, "Page $page stage $stage${if (hiding) " hidden" else ""}: ${song?.videoId ?: "none"}")
        // A moment's song and the one standing in for it, should it not be ready in time.
        fun standby(p: Int, from: Int) = leads[p].orEmpty().drop(from).flatMap { c -> c.filter { !songs.unfit(it) }.take(2) }
        val ahead = when {
            hiding -> listOf(own)
            teasing -> standby(page, stage) + own
            else -> (page + 1 until soundtrack.size).firstOrNull { p -> opening(p).let { it != null && it.videoId != song?.videoId } }
                ?.let { p -> standby(p, 0).takeIf { it.isNotEmpty() } ?: listOf(soundtrack[p]) }.orEmpty()
        }
        // The names on the top artist's page go by quickly: their songs come in at once, unfaded,
        // and one not ready at once gives way to the next of that name's songs.
        songs.play(if (on) song else null, if (on) ahead.filterNotNull() else emptyList(), cut = lead.isNotEmpty(), patient = !teasing)
        _playing.value = if (on) songs.playing else null
        when {
            !on || hiding || songs.sounding -> {
                fallback?.cancel()
                fallback = null
                calm.setAudible(false)
            }
            // Nothing to wait for: no song for this page, or it wouldn't play.
            song == null || songs.failed(song) -> calm.setAudible(true)
            fallback == null -> fallback = scope.launch {
                delay(FALLBACK_MS)
                fallback = null
                if (wanted && !focusState.held && !songs.sounding) calm.setAudible(true)
            }
        }
    }

    private companion object {
        /** How long a page's song may take to sound before calm music fills in. */
        const val FALLBACK_MS = 4_000L
    }
}

/**
 * Players taking turns: the one sounding, and the others getting the next songs ready,
 * so a page's song comes in over the last as the page turns instead of after a silence
 * while it loads. Each song starts a little before its first chorus when the lyrics mark
 * one and come quickly, else about a third of the way in (see [WrappedTune.startMs]).
 *
 * The players read songs through the same [SongSources] the main player does: a download
 * from its file, anything else from the song cache or a freshly resolved stream. Each keeps
 * only a few seconds ahead, since a page plays a song for a few seconds. A song that won't
 * load is skipped from then on (the one before plays on if there is one) and [onChange] is
 * told, so calm music can fill in when nothing sounds.
 */
@OptIn(UnstableApi::class)
private class SongDeck(private val context: Context, private val scope: CoroutineScope, private val onChange: () -> Unit) {
    private class Side(val player: ExoPlayer) {
        var song: Song? = null
        /** How far faded in, 0 to 1; the volume is [WrappedTune.level] of it. */
        var x = 0f
        /** Its length wasn't known when it was loaded: about a third in once it is. */
        var seekWhenReady = false
    }

    private val sides = ArrayList<Side>(2)
    private var active: Side? = null
    private var target: String? = null
    private var upNext: List<String> = emptyList()
    private var asked = false
    private var job: Job? = null
    /** Songs that didn't play, or weren't ready for their moment, this time. */
    private val broken = HashSet<String>()
    private var closed = false

    /** Whether a song is playing now. */
    var sounding = false
        private set
    /** The song playing now, when one is. */
    var playing: Song? = null
        private set

    fun failed(song: Song): Boolean = song.videoId in broken

    /** Whether [song] would be streamed rather than played from the phone. */
    private fun streamed(song: Song): Boolean = trackUri(song.videoId).let { videoIdOf(it) != null && !isUpgradedUri(it) }

    /** Songs not ready in time for a moment of a few seconds (see [play]). */
    private val late = HashSet<String>()

    /** Whether [song] can't fill a moment: it fails, or was too slow for one. */
    fun unfit(song: Song): Boolean = failed(song) || song.videoId in late

    /**
     * Finds out early which of [songs] won't play: each streamed one's address is resolved
     * now, and one that can't be is taken for broken (and [onChange] told), so a moment of
     * a few seconds never goes by waiting on it.
     */
    fun scout(songs: List<Song>) {
        for (song in songs.distinctBy { it.videoId }) {
            if (!streamed(song)) continue
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching { StreamResolver.resolve(song.videoId) }.onFailure { e ->
                        if (e is CancellationException) throw e
                        Log.w(TAG, "${song.videoId} (${song.title}) won't play: ${e.message}")
                    }.isSuccess
                }
                if (!ok && broken.add(song.videoId)) onChange()
            }
        }
    }

    /**
     * [song] should be heard (null: none, so what plays fades out and pauses), with the
     * songs [ahead] made ready behind it (as many as there are spare players). [cut]: it
     * comes in at once, at full volume, instead of fading in. Not [patient]: a song not
     * ready almost at once is given up on (and [onChange] told), for another to take its
     * place. Asking for the same again changes nothing; anything else replaces whatever
     * was under way.
     */
    fun play(song: Song?, ahead: List<Song>, cut: Boolean = false, patient: Boolean = true) {
        val ids = ahead.map { it.videoId }
        if (closed || (asked && song?.videoId == target && ids == upNext)) return
        asked = true
        target = song?.videoId
        upNext = ids
        job?.cancel()
        job = scope.launch { go(song, ahead, cut, patient) }
    }

    fun close(then: () -> Unit) {
        if (closed) return
        closed = true
        job?.cancel()
        scope.launch {
            try {
                fade(null, WrappedTune.LEAVE_MS)
            } finally {
                sides.forEach { it.player.release() }
                sides.clear()
                active = null
                then()
            }
        }
    }

    private suspend fun go(song: Song?, ahead: List<Song>, cut: Boolean, patient: Boolean) {
        if (song == null) {
            fade(null, WrappedTune.OUT_MS)
            sides.forEach { it.player.pause() }
            report()
            // What comes after the hush (the song under a face-down card) gets ready meanwhile.
            for (n in ahead.distinctBy { it.videoId }) {
                if (failed(n) || sides.any { it.song?.videoId == n.videoId }) continue
                load(spare(ahead) ?: break, n)
            }
            return
        }
        // A song that wouldn't play: the one before plays on, if there is one.
        val side = if (failed(song)) active?.takeIf { it.song != null } else
            sides.firstOrNull { it.song?.videoId == song.videoId } ?: spare(ahead)?.also { load(it, song) }
        if (side == null) {
            report()
            return
        }
        if (side !== active || !side.player.isPlaying) {
            // The song before carries on while this one gets ready.
            if (!ready(side, if (patient) WrappedTune.READY_WAIT_MS else MOMENT_WAIT_MS)) {
                Log.w(TAG, "${song.videoId} (${song.title}) didn't get ready in time")
                // Too slow for a moment isn't broken: it may yet play on a page of its own.
                if (patient) broken += song.videoId else late += song.videoId
                if (side !== active) {
                    side.song = null
                    side.player.stop()
                }
                report()
                onChange()
                return
            }
            side.player.play()
            withTimeoutOrNull(WrappedTune.READY_WAIT_MS) { while (!side.player.isPlaying) delay(POLL_MS) }
            active = side
            Log.d(TAG, "${song.videoId} (${song.title} - ${song.artist}) plays from ${side.player.currentPosition / 1000} s")
            report()
        }
        // The first song rises slowly out of silence; after that each melts into the next.
        val first = sides.none { it !== side && it.x > 0f } && side.x == 0f
        fade(side, if (cut) 0L else if (first) WrappedTune.IN_MS else WrappedTune.CROSS_MS)
        sides.filter { it !== side }.forEach { it.player.pause() }
        for (n in ahead.distinctBy { it.videoId }) {
            if (failed(n) || sides.any { it.song?.videoId == n.videoId }) continue
            load(spare(ahead) ?: break, n)
        }
    }

    /**
     * A player not sounding and not holding one of the songs [ahead], made while there are
     * fewer than [MAX_SIDES]; null when every one is taken.
     */
    private fun spare(ahead: List<Song>): Side? {
        val keep = ahead.mapTo(HashSet()) { it.videoId }
        sides.firstOrNull { it !== active && it.song?.videoId !in keep }?.let { return it }
        if (sides.size < MAX_SIDES) return Side(build()).also { sides += it }
        return null
    }

    /** Loads [song] into [side], silent and paused at where it starts. */
    private suspend fun load(side: Side, song: Song) {
        side.song = song
        side.x = 0f
        side.player.volume = 0f
        side.player.playWhenReady = false
        side.player.stop()
        // Cut off while looking for where to begin: the player holds nothing, rather than
        // half a song (taken for broken) or the one before (played under this one's name).
        val from = try {
            startFor(song)
        } catch (e: CancellationException) {
            side.song = null
            throw e
        }
        side.seekWhenReady = from == null
        side.player.setMediaItem(song.toMediaItem(), from ?: 0L)
        side.player.prepare()
    }

    /** Waits until [side]'s song can play; false when it fails or takes too long. */
    private suspend fun ready(side: Side, waitMs: Long): Boolean = withTimeoutOrNull(waitMs) {
        while (side.player.playbackState != Player.STATE_READY) {
            if (side.player.playbackState == Player.STATE_IDLE || side.song == null) return@withTimeoutOrNull false
            delay(POLL_MS)
        }
        if (side.seekWhenReady) {
            side.seekWhenReady = false
            side.player.duration.takeIf { it != C.TIME_UNSET }?.let { WrappedTune.startMs(it, emptyList()) }?.let(side.player::seekTo)
        }
        true
    } ?: false

    /** Where in [song] to begin; null when its length isn't known yet. */
    private suspend fun startFor(song: Song): Long? {
        val durationMs = song.durationMillis()
        warm(song.videoId)
        // Lyrics a download keeps, or ones already looked up, come at once; anything slower
        // isn't waited for. Without the length a lookup can match another cut of the song,
        // timed differently, so none is made.
        val lyrics = if (durationMs <= 0) null else try {
            withTimeoutOrNull(LYRICS_WAIT_MS) { LyricsRepository.lyricsFor(song.videoId, song.title, song.artist, durationMs) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "No lyrics for ${song.videoId}: ${e.message}")
            null
        }
        // Lyrics are timed against the song shifted by its offset; the player wants the song's own time.
        val offset = lyricsOffset(AppSettings.lyrics.value.offsets[song.videoId], lyrics)
        val choruses = (lyrics as? Lyrics.Synced)?.let { SongParts.choruses(it).map { ms -> ms - offset } }.orEmpty()
        return WrappedTune.startMs(durationMs, choruses)
    }

    /** Resolves a streamed song's address while the lyrics are looked for, so the player finds it waiting. */
    private fun warm(videoId: String) {
        val uri = trackUri(videoId)
        if (videoIdOf(uri) == null || isUpgradedUri(uri)) return
        scope.launch(Dispatchers.IO) {
            runCatching { StreamResolver.resolve(videoId) }.onFailure { e ->
                if (e is CancellationException) throw e
                Log.w(TAG, "Warm-up for $videoId failed: ${e.message}")
            }
        }
    }

    /** Fades [up] in and every other player out, over [fullMs] from silence to full (0: at once). */
    private suspend fun fade(up: Side?, fullMs: Long) {
        if (fullMs <= 0) {
            for (s in sides) {
                s.x = if (s === up) 1f else 0f
                s.player.volume = WrappedTune.level(s.x)
            }
            return
        }
        var last = SystemClock.elapsedRealtime()
        while (sides.any { it.x != if (it === up) 1f else 0f }) {
            delay(FRAME_MS)
            val now = SystemClock.elapsedRealtime()
            for (s in sides) {
                s.x = WrappedTune.step(s.x, if (s === up) 1f else 0f, now - last, fullMs)
                s.player.volume = WrappedTune.level(s.x)
            }
            last = now
        }
    }

    private fun report() {
        val now = active?.let { it.player.isPlaying && it.song != null } == true
        val song = active?.song?.takeIf { now }
        if (now != sounding || song?.videoId != playing?.videoId) {
            sounding = now
            playing = song
            onChange()
        }
    }

    private fun build(): ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(SongSources(context).routing))
        // A page plays a song for a few seconds: a little ahead is plenty, and no more is downloaded.
        .setLoadControl(DefaultLoadControl.Builder().setBufferDurationsMs(5_000, 15_000, 500, 1_000).build())
        // The story holds the audio itself (see WrappedMusic), for its songs and its calm music alike.
        .setAudioAttributes(
            androidx.media3.common.AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(),
            /* handleAudioFocus= */ false,
        )
        .build()
        .also { player ->
            // The last page stays as long as it's looked at: its song plays on from the top.
            player.repeatMode = Player.REPEAT_MODE_ONE
            player.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) = report()

                override fun onPlayerError(error: PlaybackException) {
                    val side = sides.firstOrNull { it.player === player } ?: return
                    Log.w(TAG, "Couldn't play ${side.song?.videoId}", error)
                    side.song?.let { broken += it.videoId }
                    side.song = null
                    report()
                    onChange()
                }
            })
        }

    companion object {
        const val TAG = "WrappedMusic"
        const val FRAME_MS = 16L
        const val POLL_MS = 50L
        /**
         * The one sounding and four getting ready: enough for the top artist's page, whose
         * three songs come seconds apart, each of the first two with one to stand in for it.
         */
        const val MAX_SIDES = 5
        /** How long a moment's song may take to start before the next of its artist's songs takes its place. */
        const val MOMENT_WAIT_MS = 300L
        const val LYRICS_WAIT_MS = 1_200L
    }
}

/**
 * Soft music made on the phone by [CalmSynth], for when no song plays: no song, no
 * stream, so it never fails to load. It plays on a thread of its own into a plain
 * audio output, fades in when wanted and out when not, then pauses where it is, so it
 * picks up the same chord when it comes back. [WrappedMusic] holds the audio for it.
 */
private class CalmMusic {
    private val main = Handler(Looper.getMainLooper())
    private val lock = Object()
    @Volatile private var wanted = false
    @Volatile private var closing = false
    private var thread: Thread? = null
    private val leaving = LastWord()

    private val attributes = android.media.AudioAttributes.Builder()
        .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
        .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    fun setAudible(on: Boolean) {
        if (closing || on == wanted) return
        wanted = on
        if (on && thread == null) {
            leaving.started()
            thread = Thread(::run, "WrappedCalmMusic").apply { start() }
        }
        wake()
    }

    /** Fades out and lets go of the output; [then] runs on the main thread once it's quiet. */
    fun close(then: () -> Unit) {
        if (closing) return
        closing = true
        wanted = false
        // No thread, or one that has already seen it's closing and gone: said here instead.
        if (!leaving.leave(then)) main.post(then) else wake()
    }

    private fun wake() = synchronized(lock) { lock.notifyAll() }

    private fun run() {
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT), RATE / 5 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.w("WrappedMusic", "No audio output for Wrapped's calm music", e)
            finish(null)
            return
        }
        val synth = CalmSynth(RATE)
        val samples = FloatArray(FRAMES * 2)
        val pcm = ShortArray(FRAMES * 2)
        var x = 0f
        var playing = false
        val blockMs = FRAMES * 1000L / RATE
        while (true) {
            val target = if (wanted && !closing) 1f else 0f
            if (target == 0f && x == 0f) {
                if (playing) { track.pause(); playing = false }
                if (closing) break
                synchronized(lock) {
                    if (!wanted && !closing) lock.wait()
                }
                continue
            }
            if (!playing) { track.play(); playing = true }
            val from = x
            x = WrappedTune.step(x, target, blockMs, if (target > x) WrappedTune.IN_MS else if (closing) WrappedTune.LEAVE_MS else WrappedTune.OUT_MS)
            synth.render(samples, FRAMES)
            // The volume moves smoothly across the block, so a fade never steps.
            for (i in 0 until FRAMES) {
                val g = WrappedTune.level(from + (x - from) * i / FRAMES)
                pcm[2 * i] = (samples[2 * i] * g * Short.MAX_VALUE).toInt().toShort()
                pcm[2 * i + 1] = (samples[2 * i + 1] * g * Short.MAX_VALUE).toInt().toShort()
            }
            if (track.write(pcm, 0, pcm.size) < 0) break
        }
        finish(track)
    }

    private fun finish(track: AudioTrack?) {
        runCatching { track?.stop() }
        track?.release()
        thread = null
        leaving.finished()?.let { main.post(it) }
    }

    private companion object {
        const val RATE = 44_100
        const val FRAMES = 1024
    }
}

/**
 * What to run once a worker thread has stopped, handed over so it can't fall between the two:
 * the caller learns whether the worker is still there to run it.
 */
internal class LastWord {
    private var working = false
    private var then: (() -> Unit)? = null

    @Synchronized fun started() { working = true }

    /** True when [then] is kept for the worker; false when there's none, and the caller runs it. */
    @Synchronized fun leave(then: () -> Unit): Boolean {
        if (working) this.then = then
        return working
    }

    /** The worker is stopping: what it was left to run. */
    @Synchronized fun finished(): (() -> Unit)? {
        working = false
        return then.also { then = null }
    }
}

/** The choices behind Wrapped's music, kept apart from the players so they can be tested. */
internal object WrappedTune {
    /** From silence to full when the music first comes in. */
    const val IN_MS = 2_500L
    /** One song melting into the next as a page turns. */
    const val CROSS_MS = 1_800L
    /** Full to silence when muted or the app goes to the back. */
    const val OUT_MS = 700L
    /** Full to silence on leaving Wrapped. */
    const val LEAVE_MS = 900L
    /** How long a song may take to load before it's given up on. */
    const val READY_WAIT_MS = 8_000L

    /** How far into a song to begin when its chorus isn't known. */
    const val PART_WAY = 0.3
    /** Begin this long before the chorus, so the fade-in arrives with it. */
    const val CHORUS_LEAD_MS = 2_000L
    /** A chorus closer than this to the end leaves too little to hear. */
    const val MIN_LEFT_MS = 30_000L

    /**
     * The song behind each of [slides], from what [s] says was played most; null for a
     * page with none (no song in the history that [playable] lets through: stations and
     * episodes aren't).
     *
     * A page about an artist plays their song played most, the top song's page and the
     * last page the top song, the top five the runner-up. The other pages play songs from
     * further down the list, climbing toward the top as the story goes on, so the reveals
     * come with songs not yet heard. Two pages in a row with one song play it on, unbroken.
     */
    fun soundtrack(slides: List<Slide>, s: Wrapped.Summary, playable: (String) -> Boolean): List<Song?> {
        fun ok(song: Song?) = song?.takeIf { playable(it.videoId) }
        val top = s.topSongs.mapNotNull { ok(it.song) }
        val first = top.firstOrNull() ?: s.playedMost.firstNotNullOfOrNull(::ok)
        // Their song played most, which is the top song only when nothing else of theirs was
        // played (see Wrapped.summarize): better it, before its own page, than another's song.
        val artist = s.topArtists.firstOrNull()?.let { e ->
            val theirs = (listOfNotNull(e.song) + s.playedMost.filter { Wrapped.mainArtist(it.artist) == e.title }).mapNotNull(::ok)
            theirs.firstOrNull { it.videoId != first?.videoId } ?: theirs.firstOrNull()
        }
        // The top five's page: the runner-up, unless the artist's pages have just played it.
        val runnerUp = top.drop(1).firstOrNull { it.videoId != artist?.videoId } ?: top.getOrNull(1)
        val out = MutableList<Song?>(slides.size) { null }
        slides.forEachIndexed { i, slide ->
            out[i] = when (slide) {
                Slide.TOP_ARTIST, Slide.ARTISTS -> artist
                Slide.TOP_SONG, Slide.SUMMARY -> first
                Slide.SONGS -> runnerUp ?: first
                else -> null
            }
        }
        // Kept for their own pages, and for the moments of #3 and #2 on the top artist's.
        val saved = out.mapNotNull { it?.videoId }.toSet() + teasers(slides, s, playable).values.flatten().flatten().map { it.videoId }
        val spare = (s.playedMost.mapNotNull(::ok) + top).distinctBy { it.videoId }.filter { it.videoId !in saved }
        val open = out.indices.filter { out[it] == null }
        // From further down to nearer the top as the pages go on.
        val picks = spare.take(open.size).reversed()
        open.forEachIndexed { k, i -> out[i] = picks.getOrNull(k) }
        // Pages left without one carry on with the song before, or the one after at the start.
        for (i in out.indices) if (out[i] == null) out[i] = out.getOrNull(i - 1)
        for (i in out.indices.reversed()) if (out[i] == null) out[i] = out.getOrNull(i + 1)
        return out
    }

    /**
     * For the top artist's page: a moment of the songs of the names that go by before theirs
     * (#3, then #2). For each, the songs of theirs that could fill it, best first: their
     * song played most, their others, and the top song last, kept for its own page unless
     * it's all there is (better it, a little early, than their name going by in silence).
     * The first that plays is heard (see WrappedMusic). A name without one carries on with
     * the songs of the name beside it.
     */
    fun teasers(slides: List<Slide>, s: Wrapped.Summary, playable: (String) -> Boolean): Map<Int, List<List<Song>>> {
        val page = slides.indexOf(Slide.TOP_ARTIST).takeIf { it >= 0 } ?: return emptyMap()
        val topSong = s.topSongs.firstOrNull()?.song?.videoId
        val known = (s.playedMost + s.topSongs.mapNotNull { it.song }).distinctBy { it.videoId }
        val out = s.topArtists.drop(1).take(2).reversed().map { e ->
            // Their song played most, then their others, the top song last: whichever plays.
            val theirs = (listOfNotNull(e.song) + known.filter { Wrapped.mainArtist(it.artist) == e.title })
                .distinctBy { it.videoId }.filter { playable(it.videoId) }
            theirs.filter { it.videoId != topSong } + theirs.filter { it.videoId == topSong }
        }.toMutableList()
        if (out.all { it.isEmpty() }) return emptyMap()
        // A name with nothing to play keeps the one before it going.
        for (i in out.indices) if (out[i].isEmpty()) out[i] = out.getOrNull(i - 1).orEmpty()
        for (i in out.indices.reversed()) if (out[i].isEmpty()) out[i] = out.getOrNull(i + 1).orEmpty()
        return mapOf(page to out)
    }

    /**
     * Where to begin a song [durationMs] long (0 when unknown): a little before the first
     * of its [choruses] that leaves enough to hear, else about a third in. Null when
     * neither is known.
     */
    fun startMs(durationMs: Long, choruses: List<Long>): Long? {
        val known = durationMs > 0
        val chorus = choruses.sorted().firstOrNull { it >= 0 && (!known || it <= durationMs - MIN_LEFT_MS) }
        if (chorus != null) return (chorus - CHORUS_LEAD_MS).coerceAtLeast(0)
        return if (known) (durationMs * PART_WAY).toLong() else null
    }

    /** The volume [x] of the way through a fade: squared, so it rises evenly to the ear instead of jumping at the start. */
    fun level(x: Float): Float = x.coerceIn(0f, 1f).let { it * it }

    /** [x] moved toward [target] by [elapsedMs] of a fade that takes [fullMs] from silence to full. */
    fun step(x: Float, target: Float, elapsedMs: Long, fullMs: Long): Float {
        if (fullMs <= 0) return target
        val by = elapsedMs.coerceAtLeast(0).toFloat() / fullMs
        return if (x < target) minOf(target, x + by) else maxOf(target, x - by)
    }
}

/**
 * Who holds the audio for [WrappedMusic]. [held]: someone else has it, so the music stays quiet.
 * After a loss for good Android never hands it back, so it's asked for again the next time the
 * music is wanted.
 */
internal class FocusState {
    /** Whether it has been asked for and not lost for good since. */
    var asked = false
        private set
    /** Whether something else has it now: the music stays quiet. */
    var held = false
        private set

    /** Taken for good, or refused: nothing brings the music back unless it's asked for again. */
    val lost: Boolean get() = held && !asked

    /** Whether to ask for it now that the music is [on] or not. */
    fun shouldAsk(on: Boolean): Boolean = on && !asked

    /** What Android answered when it was asked for. */
    fun answered(granted: Boolean) {
        asked = granted
        held = !granted
    }

    /** One of AudioManager's focus changes. */
    fun changed(change: Int) {
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> held = false
            AudioManager.AUDIOFOCUS_LOSS -> { held = true; asked = false }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> held = true
        }
    }
}
