package com.opentune.playback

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

    @Test fun aStreamThatTookLongToLoadIsLinedUpInOneSeek() = runBlocking {
        // Loaded for five seconds: that is where it stands, not how long a seek takes.
        val late = Follower(off = -5_000, startupMs = 200)
        assertEquals(UpgradeAlignment.SHORT_FADE, late.align())
        assertEquals(listOf(120L), late.seeks)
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
}
