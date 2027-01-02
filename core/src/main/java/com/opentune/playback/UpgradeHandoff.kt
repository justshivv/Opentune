package com.opentune.playback

import androidx.media3.common.Player

/** A loaded stream may be playable even when a seamless two-player handoff is not. */
internal enum class UpgradeBridgeResult { COMPLETED, READY_FOR_REPLACEMENT, UNAVAILABLE, ABORTED }

/** Only overlap audio when very close. A small offset still upgrades, with separate fades. */
internal enum class UpgradeAlignment { BLEND, SHORT_FADE, SEEK }

/**
 * Bound the entire alignment attempt, not each seek. Nothing is heard of it (the one being lined up is
 * silent), so it has time for a few seeks on a slow phone or Bluetooth.
 */
internal suspend fun boundedUpgradeAlignment(
    timeoutMs: Long = 5_000L,
    align: suspend () -> UpgradeAlignment,
): UpgradeAlignment = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { align() } ?: UpgradeAlignment.SEEK

internal fun upgradeAlignment(driftMs: Long): UpgradeAlignment = when (driftMs) {
    in -20L..20L -> UpgradeAlignment.BLEND
    in -250L..250L -> UpgradeAlignment.SHORT_FADE
    else -> UpgradeAlignment.SEEK
}

/**
 * Moves the silent follower into step with the leader, in at most [tries] seeks. [drift] waits for the
 * follower to be sounding and says how far ahead it is, null when it isn't playing; [seek] moves it to
 * the leader's place plus a lead. The lead covers the time a seek takes to sound, so what's measured
 * after a seek corrects it. What's measured before the first one ([sought] false) is only how far the
 * song went on while the follower loaded: taken for the seek's time, it put the follower seconds ahead.
 *
 * A little out of step is put right too while there are tries left, since nothing is heard of it: taken
 * as good enough at once, nearly every switch dipped the sound for a moment instead of blending.
 */
internal suspend fun alignFollower(
    tries: Int,
    firstLeadMs: Long,
    sought: Boolean,
    drift: suspend () -> Long?,
    seek: (leadMs: Long) -> Unit,
): UpgradeAlignment {
    var lead = firstLeadMs
    var landed = sought
    repeat(tries) {
        val off = drift() ?: return UpgradeAlignment.SEEK
        val alignment = upgradeAlignment(off)
        if (alignment == UpgradeAlignment.BLEND) return alignment
        if (landed) lead = (lead - off).coerceIn(0L, 2_000L)
        seek(lead)
        landed = true
    }
    return drift()?.let(::upgradeAlignment) ?: UpgradeAlignment.SEEK
}

/**
 * Counts how often a better stream ran dry for a moment while it played, told of each of the player's
 * states ([state]). Buffering the app or the listener caused doesn't count: a start, a seek ([moved]),
 * the player prepared again, or a stop within [settleMs] of playing on from one of those.
 */
internal class ShortStalls(private val most: Int, private val withinMs: Long, private val settleMs: Long, private val clock: () -> Long) {
    private var stream: String? = null
    private var stops = emptyList<Long>()
    private var movedAt = 0L
    private var last = Player.STATE_IDLE
    private var dry = false

    fun moved() { movedAt = clock(); dry = false }

    fun clear() { stops = emptyList() }

    /** [stream] is the better stream playing, null for none to count. True once it has run dry too often to stay on. */
    fun state(now: Int, playing: Boolean, stream: String?): Boolean {
        if (now == Player.STATE_READY && !dry) moved()
        dry = now == Player.STATE_BUFFERING && last == Player.STATE_READY && playing && clock() - movedAt > settleMs
        last = now
        if (!dry || stream == null) return false
        val at = clock()
        stops = (if (stream == this.stream) stops.filter { at - it < withinMs } else emptyList()) + at
        this.stream = stream
        return stops.size >= most
    }
}

internal suspend fun performUpgradeHandoff(
    bridge: suspend () -> UpgradeBridgeResult,
    stillCurrent: () -> Boolean,
    prebuffer: suspend () -> Boolean,
    replace: suspend () -> Boolean,
): Boolean {
    when (bridge()) {
        UpgradeBridgeResult.COMPLETED -> return true
        UpgradeBridgeResult.ABORTED -> return false
        UpgradeBridgeResult.READY_FOR_REPLACEMENT -> Unit
        UpgradeBridgeResult.UNAVAILABLE -> {
            if (!stillCurrent() || !prebuffer()) return false
        }
    }
    // A skip, a new rendition or a crossfade may have happened while loading.
    return stillCurrent() && replace()
}

/** A verified catalog candidate is not proof that the player's current format is lossless. */
internal fun upgradeFormatReady(lossless: Boolean, codec: String?): Boolean =
    codec != null && (!lossless || codec in setOf("audio/flac", "audio/alac", "audio/raw"))

/** How many times faster than it plays a lossless stream has to come in before a song is moved onto it. */
internal const val LOSSLESS_PACE = 2L

/**
 * Whether [gotMs] of audio in [tookMs] is fast enough to play on without running dry. A few seconds
 * ready said nothing of it: on a weak signal a FLAC coming in barely faster than it plays got there
 * too, and the song was back on its old stream seconds after the switch. The wait for the first of
 * it counts: a fast connection makes up for that within a second or two.
 */
internal fun keepsPace(gotMs: Long, tookMs: Long): Boolean = gotMs >= tookMs * LOSSLESS_PACE

/** Counts how often a song's lossless files came in too slowly to switch to. Main thread only. */
internal class SlowLoads(private val most: Int) {
    private var song: String? = null
    private var times = 0

    fun clear() { times = 0 }

    /** They did again for [song]. True once that's often enough to leave it; it's counted afresh after that. */
    fun slow(song: String): Boolean {
        if (song != this.song) times = 0
        this.song = song
        if (++times < most) return false
        times = 0
        return true
    }
}

internal enum class UpgradeBufferResult { READY, SUPERSEDED, FAILED }

/** A higher-quality answer can retire a silent intermediate load, never the audible stream. */
internal suspend fun awaitUpgradeBuffer(
    superseded: () -> Boolean,
    invalid: () -> Boolean,
    ready: () -> Boolean,
    poll: suspend () -> Unit = { kotlinx.coroutines.delay(100) },
): UpgradeBufferResult {
    while (true) {
        if (superseded()) return UpgradeBufferResult.SUPERSEDED
        if (invalid()) return UpgradeBufferResult.FAILED
        if (ready()) return UpgradeBufferResult.READY
        poll()
    }
}
