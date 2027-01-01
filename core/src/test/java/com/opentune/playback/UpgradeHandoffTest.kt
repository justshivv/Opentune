package com.opentune.playback

import androidx.media3.common.Player
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class UpgradeHandoffTest {
    /** A silent player [behind] the song by that much, whose seeks take [startupMs] to sound. */
    private class Follower(var off: Long, private val startupMs: Long) {
        val seeks = mutableListOf<Long>()
        fun seek(lead: Long) { seeks += lead; off = lead - startupMs }
    }

    private suspend fun Follower.align(tries: Int = 4, sought: Boolean = false) =
        alignFollower(tries, firstLeadMs = 120, sought = sought, drift = { off }, seek = ::seek)

    @Test fun aStreamThatTookLongToLoadIsLinedUp() = runBlocking {
        // Loaded for five seconds: that is where it stands, not how long a seek takes.
        val late = Follower(off = -5_000, startupMs = 200)
        assertEquals(UpgradeAlignment.BLEND, late.align())
        assertEquals(listOf(120L, 200L), late.seeks)
        // One already ahead of the song comes back to it the same way.
        val early = Follower(off = 1_300, startupMs = 100)
        assertEquals(UpgradeAlignment.BLEND, early.align())
        assertEquals(listOf(120L), early.seeks)
    }

    @Test fun aSlowPhonesSeeksAreMeasuredAndAllowedFor() = runBlocking {
        val slow = Follower(off = -3_000, startupMs = 900)
        assertEquals(UpgradeAlignment.BLEND, slow.align())
        assertEquals(listOf(120L, 900L), slow.seeks)
        // Sought already (the main player, on the way back): what's measured is the seek's time from the start.
        val back = Follower(off = 120 - 900, startupMs = 900)
        assertEquals(UpgradeAlignment.BLEND, back.align(sought = true))
        assertEquals(listOf(900L), back.seeks)
    }

    @Test fun aLittleOutOfStepIsPutRightBeforeTheSoundComesBack() = runBlocking {
        // The main player, whose first seek took 200 ms where 120 were allowed for.
        val back = Follower(off = 120 - 200, startupMs = 200)
        assertEquals(UpgradeAlignment.BLEND, back.align(sought = true))
        assertEquals(listOf(200L), back.seeks)
        // Seeks that never take the same time twice: what's left is stepped over, after the tries there are.
        var seeks = 0
        assertEquals(UpgradeAlignment.SHORT_FADE, alignFollower(4, 120, true, drift = { if (seeks % 2 == 0) 90 else -90 }, seek = { seeks++ }))
        assertEquals(4, seeks)
    }

    @Test fun onePausedMeanwhileIsLeft() = runBlocking {
        assertEquals(UpgradeAlignment.SEEK, alignFollower(4, 120, false, drift = { null }, seek = { fail("Nothing to seek") }))
    }

    @Test fun slowAlignmentUsesBufferedReplacementWithinOneOverallBudget() = runBlocking {
        val alignment = boundedUpgradeAlignment(timeoutMs = 20) {
            kotlinx.coroutines.delay(10_000)
            error("Must not wait for repeated slow alignment attempts")
        }
        assertEquals(UpgradeAlignment.SEEK, alignment)
        assertTrue(performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.READY_FOR_REPLACEMENT }, stillCurrent = { true },
            prebuffer = { error("Already buffered") }, replace = { true },
        ))
    }

    @Test fun promptAlignmentAndParentCancellationArePreserved() = runBlocking {
        assertEquals(UpgradeAlignment.SHORT_FADE, boundedUpgradeAlignment { UpgradeAlignment.SHORT_FADE })
        try {
            boundedUpgradeAlignment { throw CancellationException("Track skipped") }
            fail("Cancellation must not trigger replacement")
        } catch (_: CancellationException) { /* Expected: caller owns cancellation. */ }
    }

    @Test fun flacArrivingDuringSaavnPreparationRetiresTheIntermediateLoad() = runBlocking {
        var flacReady = false
        var polls = 0
        val result = awaitUpgradeBuffer(
            superseded = { flacReady }, invalid = { false }, ready = { false },
            poll = { polls++; flacReady = true },
        )
        assertEquals(UpgradeBufferResult.SUPERSEDED, result)
        assertEquals(1, polls)
        // Retiring a silent intermediate load leaves the upgrade coroutine alive for FLAC.
        assertEquals(UpgradeBufferResult.READY, awaitUpgradeBuffer(
            superseded = { false }, invalid = { false }, ready = { flacReady },
            poll = { error("The preferred stream is already ready") },
        ))
    }

    @Test fun simultaneousReadyCandidatesPreferFlacBeforeSaavnBecomesAudible() = runBlocking {
        assertEquals(UpgradeBufferResult.SUPERSEDED, awaitUpgradeBuffer(
            superseded = { true }, invalid = { false }, ready = { true },
            poll = { error("No extra wait") },
        ))
    }

    @Test fun changedSongOrFailedStreamNeverBecomesReady() = runBlocking {
        assertEquals(UpgradeBufferResult.FAILED, awaitUpgradeBuffer(
            superseded = { false }, invalid = { true }, ready = { true },
            poll = { error("No extra wait") },
        ))
    }


    @Test fun smallTimingOffsetsUpgradeWithoutRepeatedSeekingOrOverlappingVocals() {
        for (drift in listOf(-20L, 0L, 20L)) assertEquals(UpgradeAlignment.BLEND, upgradeAlignment(drift))
        for (drift in listOf(-250L, -21L, 21L, 250L)) assertEquals(UpgradeAlignment.SHORT_FADE, upgradeAlignment(drift))
        for (drift in listOf(-251L, 251L, Long.MIN_VALUE, Long.MAX_VALUE)) assertEquals(UpgradeAlignment.SEEK, upgradeAlignment(drift))
    }

    @Test fun verifiedFlacDoesNotCountAsPlayingWhileDecoderStillHasYouTubeAudio() {
        assertFalse(upgradeFormatReady(true, "audio/mp4a-latm"))
        assertFalse(upgradeFormatReady(true, "audio/opus"))
        assertFalse(upgradeFormatReady(true, null))
        assertFalse(upgradeFormatReady(false, null))
        assertTrue(upgradeFormatReady(true, "audio/flac"))
        assertTrue(upgradeFormatReady(true, "audio/alac"))
        assertTrue(upgradeFormatReady(true, "audio/raw"))
        assertTrue(upgradeFormatReady(false, "audio/mp4a-latm"))
    }

    @Test fun loadedFlacStillReplacesYouTubeWhenSeamlessAlignmentFails() = runBlocking {
        var active = "YouTube"
        val switched = performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.READY_FOR_REPLACEMENT },
            stillCurrent = { true },
            prebuffer = { error("Already buffered: do not start a second load") },
            replace = { active = "FLAC"; true },
        )
        assertTrue(switched)
        assertEquals("FLAC", active)
    }

    @Test fun completedBridgeDoesNotReplaceOrPrebufferAgain() = runBlocking {
        assertTrue(performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.COMPLETED },
            stillCurrent = { error("Bridge already completed") },
            prebuffer = { error("Must not load again") },
            replace = { error("Must not replace again") },
        ))
    }

    @Test fun failedDecoderKeepsTheOriginalStream() = runBlocking {
        assertFalse(performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.ABORTED }, stillCurrent = { true },
            prebuffer = { error("Must not retry a failed decoder") },
            replace = { error("Must not select the failed candidate") },
        ))
    }

    @Test fun skipDuringBridgePreparationCannotReplaceTheNextSong() = runBlocking {
        assertFalse(performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.READY_FOR_REPLACEMENT }, stillCurrent = { false },
            prebuffer = { error("Already prepared") },
            replace = { error("User changed songs") },
        ))
    }

    @Test fun pausedPlaybackPrebuffersBeforeReplacement() = runBlocking {
        val calls = mutableListOf<String>()
        assertTrue(performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.UNAVAILABLE }, stillCurrent = { true },
            prebuffer = { calls += "buffer"; true },
            replace = { calls += "replace"; true },
        ))
        assertEquals(listOf("buffer", "replace"), calls)
    }

    @Test fun skipDuringPrebufferCannotReplaceTheNextSong() = runBlocking {
        var current = true
        assertFalse(performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.UNAVAILABLE }, stillCurrent = { current },
            prebuffer = { current = false; true },
            replace = { error("User changed songs") },
        ))
    }

    @Test fun failureToLoadOrActivateIsNotReportedAsSuccess() = runBlocking {
        assertFalse(performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.UNAVAILABLE }, stillCurrent = { true },
            prebuffer = { false }, replace = { error("Nothing buffered") },
        ))
        assertFalse(performUpgradeHandoff(
            bridge = { UpgradeBridgeResult.READY_FOR_REPLACEMENT }, stillCurrent = { true },
            prebuffer = { error("Already prepared") }, replace = { false },
        ))
    }

    @Test fun cancellingHandoffNeverStartsTheFallbackSwap() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                performUpgradeHandoff(
                    bridge = { throw CancellationException("Song skipped") }, stillCurrent = { true },
                    prebuffer = { error("Cancelled") }, replace = { error("Cancelled") },
                )
            }
        }
    }

    /** The better stream of a song as the player tells of it, on a clock of its own. */
    private class Playing {
        var now = 100_000L
        val stalls = ShortStalls(most = 3, withinMs = 300_000, settleMs = 2_000) { now }
        fun state(state: Int, stream: String? = "flac") = stalls.state(state, playing = true, stream)
        fun plays(ms: Long = 10_000) { state(Player.STATE_READY); now += ms }
        /** Runs dry for a second, then plays on. */
        fun stops(stream: String? = "flac") = state(Player.STATE_BUFFERING, stream).also { now += 1_000; plays() }
        fun start() = apply { state(Player.STATE_BUFFERING); plays() }
    }

    @Test fun aStreamThatKeepsRunningDryIsLeftAtItsThirdStop() {
        val song = Playing().start()
        assertEquals(listOf(false, false, true), List(3) { song.stops() })
        // The stream it falls back to starts from nothing, and so does another play.
        assertFalse(song.stops("saavn"))
        song.stops("saavn"); song.stalls.clear()
        assertFalse(song.stops("saavn"))
        assertFalse(song.stops(null))
    }

    @Test fun stopsFarApartAreNoTrouble() {
        val mix = Playing().start()
        repeat(6) { assertFalse(mix.stops()); mix.now += 200_000 }
    }

    @Test fun bufferingAfterASeekOrAReconnectIsNotAStop() {
        val song = Playing().start()
        repeat(5) {
            // A seek that takes three seconds to load, and a stop just after it plays on.
            song.stalls.moved()
            assertFalse(song.state(Player.STATE_BUFFERING)); song.now += 3_000
            song.plays(500)
            assertFalse(song.stops())
            // Prepared again after an error.
            song.state(Player.STATE_IDLE)
            assertFalse(song.state(Player.STATE_BUFFERING)); song.now += 1_000
            song.plays()
        }
        // A seek made while it's stopped: the stop just after it plays on is the seek's too.
        assertFalse(song.state(Player.STATE_BUFFERING))
        song.stalls.moved(); song.now += 3_000
        song.plays(500)
        assertFalse(song.stops())
        song.stalls.clear()
        // A seek within what's loaded doesn't hide a real stop later.
        song.stalls.moved(); song.now += 5_000
        assertEquals(listOf(false, false, true), List(3) { song.stops() })
    }

    /** When a switch would go ahead on a stream that starts after [lateMs] and then comes in at [speed] times playing speed; null if not in time. */
    private fun switchesAt(speed: Double, lateMs: Long = 0, limitMs: Long = 12_000): Long? =
        (0..limitMs step 100).firstOrNull { at ->
            val got = ((at - lateMs).coerceAtLeast(0) * speed).toLong()
            // Loaded from 1.5 s ahead of the song, which plays on meanwhile; six seconds are wanted past it.
            1_500 + got >= at + 6_000 && keepsPace(got, at)
        }

    @Test fun aFlacThatBarelyKeepsUpIsNotSwitchedTo() {
        // From a shared log: about one and a half times playing speed, and dry seven seconds after the switch.
        assertNull(switchesAt(1.5))
        assertNull(switchesAt(1.9))
        assertNull(switchesAt(0.1))
    }

    @Test fun aFastConnectionSwitchesAsSoonAsBefore() {
        assertTrue(switchesAt(5.0)!! <= 1_200)
        assertTrue(switchesAt(20.0)!! <= 300)
        // Its server takes three seconds to answer: made up for at once.
        assertTrue(switchesAt(10.0, lateMs = 3_000)!! <= 3_900)
    }

    @Test fun aSongWhoseFlacCameInSlowlyTwiceIsLeft() {
        val loads = SlowLoads(2)
        assertFalse(loads.slow("a"))
        assertTrue(loads.slow("a"))
        // Played again later, or asked for from the menu, it's judged afresh.
        assertFalse(loads.slow("a"))
        loads.clear()
        assertFalse(loads.slow("a"))
        // Another song's isn't this one's.
        assertFalse(loads.slow("b"))
        assertFalse(loads.slow("a"))
    }
}
