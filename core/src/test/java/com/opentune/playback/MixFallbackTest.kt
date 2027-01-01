package com.opentune.playback

import android.app.Application
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import com.opentune.data.settings.AppSettings
import com.opentune.playback.mix.MixAnalyzer
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * A mix that can't finish its own way once the next song is heard (the second player fails, the
 * next song stalls on it after the outgoing one ended, the queue moves under it): the main player
 * goes on with the next song from where it was heard, never from its start. Both players are
 * made up: their places run on the clock, and they tell their listeners what a player would.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MixFallbackTest {
    /** Just enough of a player for a mix: a queue whose songs play on the clock, one after another. */
    private class Fake(val name: String, initial: List<MediaItem>, private val lengths: Map<String, Long>) {
        val items = initial.toMutableList()
        var index = 0
        private var pos = 0L
        private var last = SystemClock.elapsedRealtime()
        var playWhenReady = true
        var state = Player.STATE_READY
        var error: ExoPlaybackException? = null
        var volume = 1f
        var params = PlaybackParameters.DEFAULT
        var ended = false
        val listeners = mutableListOf<Player.Listener>()
        /** Every seek: the entry and where in it. */
        val seeks = mutableListOf<Pair<Int, Long>>()

        val playing get() = playWhenReady && state == Player.STATE_READY && error == null && !ended

        fun lengthOf(i: Int) = items.getOrNull(i)?.let { lengths.getValue(it.mediaId) } ?: 0L

        private fun sync() {
            val now = SystemClock.elapsedRealtime()
            if (playing) pos = (pos + ((now - last) * params.speed).toLong()).coerceAtMost(lengthOf(index))
            last = now
        }

        fun position(): Long { sync(); return pos }

        /** Runs every few ms: a song that reaches its end moves on to the next one, as the main player does. */
        fun tick() {
            sync()
            if (!playing || items.isEmpty() || pos < lengthOf(index)) return
            if (index + 1 >= items.size) { ended = true; state = Player.STATE_ENDED; return }
            pos -= lengthOf(index)
            index++
            listeners.toList().forEach { it.onMediaItemTransition(items[index], Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) }
        }

        fun fail() {
            sync()
            error = ExoPlaybackException.createForUnexpected(IllegalArgumentException("handed a different buffer"))
            state = Player.STATE_IDLE
            listeners.toList().forEach { it.onIsPlayingChanged(false) }
        }

        fun stall(on: Boolean) { sync(); state = if (on) Player.STATE_BUFFERING else Player.STATE_READY }

        /**
         * The service puts the song playing on another stream, and back to [at]: the swap drops it
         * to its start, the seek follows, and the listeners are told of both.
         */
        fun restream(at: Long) {
            sync()
            val old = place()
            pos = 0L
            listeners.toList().forEach { it.onMediaItemTransition(items[index], Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) }
            val start = place()
            listeners.toList().forEach { it.onPositionDiscontinuity(old, start, Player.DISCONTINUITY_REASON_REMOVE) }
            pos = at
            listeners.toList().forEach { it.onPositionDiscontinuity(start, place(), Player.DISCONTINUITY_REASON_SEEK) }
        }

        private fun place() = Player.PositionInfo(null, index, items[index], null, index, pos, pos, -1, -1)

        /** The listener moves the song to [at]. */
        fun seekByHand(at: Long) {
            sync()
            val old = place()
            pos = at
            listeners.toList().forEach { it.onPositionDiscontinuity(old, place(), Player.DISCONTINUITY_REASON_SEEK) }
        }

        fun removeAt(i: Int) {
            sync()
            items.removeAt(i)
            if (i < index) index--
            listeners.toList().forEach { it.onTimelineChanged(androidx.media3.common.Timeline.EMPTY, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) }
        }

        private fun seek(i: Int, ms: Long) {
            sync()
            val from = index
            seeks += i to ms
            index = i
            pos = ms.coerceAtLeast(0)
            ended = false
            if (state == Player.STATE_ENDED) state = Player.STATE_READY
            listeners.toList().forEach {
                if (from != i) it.onMediaItemTransition(items[i], Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
            }
        }

        val player: ExoPlayer = java.lang.reflect.Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, m, args ->
            when (m.name) {
                "getPlayWhenReady" -> playWhenReady
                "isPlaying" -> playing
                "setPlayWhenReady" -> { sync(); playWhenReady = args!![0] as Boolean; Unit }
                "getVolume" -> volume
                "setVolume" -> { volume = args!![0] as Float; Unit }
                "getMediaItemCount" -> items.size
                "getCurrentMediaItemIndex" -> index
                "getCurrentMediaItem" -> items.getOrNull(index)
                "getMediaItemAt" -> items[args!![0] as Int]
                "hasNextMediaItem" -> index + 1 < items.size
                "getNextMediaItemIndex" -> if (index + 1 < items.size) index + 1 else -1
                "getCurrentPosition" -> position()
                "getBufferedPosition" -> position() + 60_000
                "isLoading" -> false
                "getDuration" -> lengthOf(index)
                "getPlaybackState" -> state
                "getPlayerError" -> error
                "getPlaybackParameters" -> params
                "setPlaybackParameters" -> { sync(); params = args!![0] as PlaybackParameters; Unit }
                "setMediaItem" -> {
                    items.clear(); items += args!![0] as MediaItem; index = 0
                    pos = (args.getOrNull(1) as? Long) ?: 0L; last = SystemClock.elapsedRealtime(); state = Player.STATE_BUFFERING; Unit
                }
                "prepare" -> { error = null; if (state == Player.STATE_IDLE || state == Player.STATE_BUFFERING) state = Player.STATE_READY; Unit }
                "replaceMediaItem" -> { items[args!![0] as Int] = args[1] as MediaItem; Unit }
                "seekTo" -> {
                    if (args!!.size == 2) seek(args[0] as Int, args[1] as Long) else seek(index, args[0] as Long)
                    Unit
                }
                "stop" -> { sync(); state = Player.STATE_IDLE; Unit }
                "release" -> Unit
                "addListener" -> { listeners += args!![0] as Player.Listener; Unit }
                "removeListener" -> { listeners -= args!![0] as Player.Listener; Unit }
                "hashCode" -> System.identityHashCode(this)
                "equals" -> false
                "toString" -> name
                else -> when (m.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
    }

    private val lengths = mapOf("tune-a" to 200_000L, "tune-b" to 210_000L, "tune-c" to 190_000L)
    private fun item(id: String) = MediaItem.Builder().setMediaId(id).build()
    private val main = Fake("main", listOf(item("tune-a"), item("tune-b"), item("tune-c")), lengths)
    private var tail: Fake? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var crossfade: Crossfade
    private var restreaming = false
    private val handler = Handler(Looper.getMainLooper())
    private val ticking = object : Runnable {
        override fun run() { main.tick(); tail?.tick(); handler.postDelayed(this, 5) }
    }

    @Before fun setUp() {
        AppSettings.updatePlayback { it.copy(automix = true, crossfadeSeconds = 0, automixSeconds = 0, gaplessAlbums = false) }
        crossfade = Crossfade(
            scope = scope, main = main.player,
            newTail = {
                val t = Fake("tail", emptyList(), lengths).also { tail = it }
                Crossfade.Tail(t.player, bass = { _, _ -> }, release = {})
            },
            sameStream = { null }, analysisUri = { null },
            analyzer = MixAnalyzer { _, _ -> emptyList() },
            mainBass = { _, _ -> }, busy = { false }, restreaming = { restreaming },
        )
        // The outgoing song well into its last minute.
        main.player.seekTo(0, 170_000)
        main.seeks.clear()
        crossfade.start()
        handler.post(ticking)
    }

    @After fun tearDown() {
        handler.removeCallbacks(ticking)
        crossfade.release()
        scope.cancel()
        AppSettings.updatePlayback { it.copy(automix = false) }
    }

    private fun after(ms: Long) = ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)

    private fun until(what: () -> Boolean) {
        var waited = 0L
        while (!what()) { after(5); waited += 5; check(waited < 60_000) { "waited a minute" } }
    }

    /** Plays on until the next song is heard at [level] or more on the second player. */
    private fun untilHeard(level: Float): Fake {
        var waited = 0L
        while ((tail?.volume ?: 0f) < level || tail?.playing != true) { after(10); waited += 10; check(waited < 60_000) { "never heard: ${tail?.volume}" } }
        return tail!!
    }

    @Test fun theSecondPlayerFailingMidBlendLeavesTheNextSongWhereItWas() {
        val t = untilHeard(0.6f)
        assertEquals("still on the outgoing song", 0, main.index)
        after(200)
        val heardAt = t.position()
        t.fail()
        after(500)
        // On the next song, from where it was heard, at full level; not back on the outgoing song,
        // which then ran into the next one from its start.
        assertEquals(1, main.index)
        assertTrue("main player at ${main.position()} ms, the next song was heard to $heardAt ms", main.position() >= heardAt)
        assertTrue(main.seeks.none { it.first == 1 && it.second < heardAt })
        assertEquals(1f, main.volume, 0f)
        after(15_000)
        assertEquals(1, main.index)
    }

    @Test fun theNextSongStallingAfterTheOutgoingOneEndedIsTakenUpWhereItStalled() {
        val t = untilHeard(0.3f)
        // Stalls just before the outgoing song's end, which then moves the main player on to it, from its start.
        until { main.position() >= 199_900 }
        t.stall(true)
        val stalledAt = t.position()
        after(400)
        assertEquals(1, main.index)
        assertTrue("main player at ${main.position()} ms, the next song stalled at $stalledAt ms", main.position() >= stalledAt - 50)
        assertEquals(1f, main.volume, 0f)
    }

    /** Plays on to where the main player takes the next song over, with nothing of it loaded there. */
    private fun untilTakenOverUnloaded(): Fake {
        val t = untilHeard(0.3f)
        until { main.seeks.any { it.first == 1 } }
        main.stall(true)
        return t
    }

    @Test fun aStreamThatStallsAtTheHandOverIsReplacedWhileTheSongPlaysOn() {
        val t = untilTakenOverUnloaded()
        val stalledAt = main.position()
        after(6_000)
        assertTrue("the second player carries the song", t.playing && t.volume == 1f)
        assertTrue(crossfade.carriedTo()!! >= t.position())
        // The service gives the stalled stream up for another, from where the main player stands.
        restreaming = true
        main.restream(stalledAt)
        restreaming = false
        after(400)
        // Not taken for the listener's seek: the song plays on where it's heard, 6 s further.
        assertTrue("still carried", t.playing && t.volume == 1f && main.volume == 0f)
        main.stall(false)
        var lowest = Long.MAX_VALUE
        repeat(400) { after(10); if (main.volume > 0.05f) lowest = minOf(lowest, main.position()) }
        assertTrue("heard from $lowest ms, stalled at $stalledAt ms", lowest >= stalledAt + 6_000)
        assertEquals(1, main.index)
        assertEquals(1f, main.volume, 0f)
        assertTrue(t.state == Player.STATE_IDLE)
    }

    @Test fun aBrokenLinkOpenedAgainAtTheHandOverLeavesTheSongWhereItIs() {
        val t = untilTakenOverUnloaded()
        after(3_000)
        main.seekByHand(main.position())
        after(300)
        assertTrue("still carried", t.playing && t.volume == 1f && main.volume == 0f)
    }

    @Test fun theListenersOwnSeekStillEndsTheMix() {
        val t = untilTakenOverUnloaded()
        after(1_000)
        main.stall(false)
        main.seekByHand(90_000)
        after(500)
        assertEquals(1f, main.volume, 0f)
        assertTrue(main.position() in 90_000L..91_000L)
        assertTrue(t.state == Player.STATE_IDLE)
    }

    @Test fun theOutgoingSongPutOnAnotherStreamDoesntBringItBack() {
        val t = untilHeard(0.6f)
        val at = main.position()
        val heardAt = t.position()
        restreaming = true
        main.restream(at)
        restreaming = false
        after(1_500)
        assertEquals(1, main.index)
        assertTrue("main player at ${main.position()} ms, the next song was heard to $heardAt ms", main.position() >= heardAt)
        assertEquals(1f, main.volume, 0f)
    }

    @Test fun aSongDroppedFromBeforeItDoesntUndoTheMix() {
        // The outgoing song runs out; the service drops it from the queue (played by hand, repeat
        // all), straight after the main player's move on to the next one.
        main.player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && main.index == 1) handler.post { main.removeAt(0) }
            }
        })
        val t = untilHeard(0.3f)
        // A moment's stall holds the blend's clock back, so the outgoing song ends under the blend.
        t.stall(true)
        after(400)
        t.stall(false)
        until { main.items.size < 3 }
        after(3_000)
        // Taken over on the same place it was heard, the main player now the song's one copy.
        assertEquals("tune-b", main.items[main.index].mediaId)
        assertTrue("main player at ${main.position()} ms", main.position() >= 5_000)
        assertEquals(1f, main.volume, 0f)
        assertTrue(t.volume < 0.01f || t.state == Player.STATE_IDLE)
    }
}
