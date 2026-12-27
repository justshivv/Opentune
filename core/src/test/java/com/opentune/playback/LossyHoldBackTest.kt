package com.opentune.playback

import androidx.media3.common.Timeline
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.common.C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class LossyHoldBackTest {
    private val wantsMore = object : LoadControl {
        override fun getAllocator(playerId: PlayerId): Allocator = throw UnsupportedOperationException()
        override fun shouldContinueLoading(parameters: LoadControl.Parameters) = true
        override fun shouldContinuePreloading(playerId: PlayerId, timeline: Timeline, mediaPeriodId: androidx.media3.exoplayer.source.MediaSource.MediaPeriodId, bufferedDurationUs: Long) = true
    }
    private fun ahead(seconds: Long) = LoadControl.Parameters(PlayerId.UNSET, Timeline.EMPTY, LoadControl.EMPTY_MEDIA_PERIOD_ID,
        0L, seconds * 1_000_000L, 1f, true, false, 0L, 0L)

    @Test fun whileAFlacMayReplaceItTheStreamIsFetchedOnlyAMinuteAhead() {
        var searching = true
        val control = LossyHoldBack(wantsMore, 60_000_000L) { searching }
        assertTrue(control.shouldContinueLoading(ahead(30)))
        assertFalse(control.shouldContinueLoading(ahead(60)))
        searching = false
        assertTrue(control.shouldContinueLoading(ahead(600)))
    }

    /** With the real load control behind it, as the player has: the player is made known to it first. */
    @Test fun theRealLoadControlBehindItIsToldAboutThePlayer() {
        val real = androidx.media3.exoplayer.DefaultLoadControl()
        val control = LossyHoldBack(real, 60_000_000L) { false }
        control.onPrepared(PlayerId.UNSET)
        // A one-song timeline, as the player passes.
        val timeline = androidx.media3.exoplayer.source.SinglePeriodTimeline(240_000_000L, true, false, false, null,
            androidx.media3.common.MediaItem.fromUri("https://cdn.example/song.flac"))
        val period = androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(timeline.getUidOfPeriod(0))
        val params = LoadControl.Parameters(PlayerId.UNSET, timeline, period, 0L, 5_000_000L, 1f, true, false, C.TIME_UNSET, C.TIME_UNSET)
        // Threw before: onPrepared went to Java's default, which throws, and the app crashed on opening.
        assertTrue(control.shouldContinueLoading(params))
        assertEquals(real.getBackBufferDurationUs(PlayerId.UNSET), control.getBackBufferDurationUs(PlayerId.UNSET))
        control.onStopped(PlayerId.UNSET)
        control.onReleased(PlayerId.UNSET)
    }

    /** The real player, built and prepared with it, as the playback service does when the app opens. */
    @Test fun thePlayerBuildsAndPreparesWithIt() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val player = androidx.media3.exoplayer.ExoPlayer.Builder(context)
            .setLoadControl(LossyHoldBack(androidx.media3.exoplayer.DefaultLoadControl(), 60_000_000L) { false })
            .build()
        player.setMediaItem(androidx.media3.common.MediaItem.fromUri("asset:///missing.flac"))
        player.prepare()
        org.robolectric.shadows.ShadowLooper.idleMainLooper(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        player.stop()
        player.release()
    }

    /** Two songs in a row, each 200 s: [a] playing, [b] ahead; streamed unless [local]. */
    private fun queue(local: Boolean = false) = object : Timeline() {
        val items = listOf("a", "b").map {
            androidx.media3.common.MediaItem.Builder().setMediaId(it).setUri(if (local) "file:///music/$it.flac" else "https://cdn.example/$it").build()
        }
        override fun getWindowCount() = 2
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
            window.set(windowIndex, items[windowIndex], null, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, true, false, null, 0L, 200_000_000L, windowIndex, windowIndex, 0L)
        override fun getPeriodCount() = 2
        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            period.set(periodIndex, periodIndex, periodIndex, 200_000_000L, 0L)
        override fun getIndexOfPeriod(uid: Any) = uid as? Int ?: C.INDEX_UNSET
        override fun getUidOfPeriod(periodIndex: Int): Any = periodIndex
    }
    private val streamed = queue()

    /**
     * [bufferedS] fetched past the player's place, the loader on song [loading], as the player
     * asks: [positionS] into a while a is loading, and for b, minus what's left of a (as Media3
     * gives a song's place before it starts).
     */
    private fun at(positionS: Long, bufferedS: Long, loading: Int, playing: Boolean = true, timeline: Timeline = streamed) =
        LoadControl.Parameters(PlayerId.UNSET, timeline, androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(loading),
            positionS * 1_000_000L, bufferedS * 1_000_000L, 1f, playing, false, C.TIME_UNSET, C.TIME_UNSET)

    @Test fun aFlacSongAheadIsFetchedOnlyItsFirstSecondsUnlessTheWholeIsAskedFor() {
        var whole = false
        val control = LossyHoldBack(wantsMore, 60_000_000L, 60_000_000L, flac = { it.mediaId == "b" },
            flacStartUs = 10_000_000L, playing = { "a" }, whole = { whole }) { false }
        // 190 s into a: 10 s of it left, so 15 s buffered is 5 s of b.
        assertTrue(control.shouldContinueLoading(at(-10, 15, loading = 1)))
        assertFalse(control.shouldContinueLoading(at(-10, 20, loading = 1)))
        // Nearer the end the same 10 s of b is all it gets.
        assertFalse(control.shouldContinueLoading(at(-1, 11, loading = 1)))
        // ExoPlayer's own preload of the next song stops there too.
        assertFalse(control.shouldContinuePreloading(PlayerId.UNSET, streamed, androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(1), 10_000_000L))
        whole = true
        assertTrue(control.shouldContinueLoading(at(-10, 120, loading = 1)))
        assertTrue(control.shouldContinuePreloading(PlayerId.UNSET, streamed, androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(1), 30_000_000L))
    }

    /** What the player really passes: b's place is negative, and its own buffer only what's past the end of a. */
    @Test fun aSongAheadIsMeasuredByItsOwnBufferNotTheWholeOfOne() {
        val control = LossyHoldBack(wantsMore, 60_000_000L, 60_000_000L, flac = { it.mediaId == "b" },
            flacStartUs = 10_000_000L) { false }
        // 150 s of a left and 155 s buffered: 5 s of b, under its 10 s.
        assertTrue(control.shouldContinueLoading(at(-150, 155, loading = 1)))
        assertFalse(control.shouldContinueLoading(at(-150, 161, loading = 1)))
    }

    @Test fun theFlacPlayingKeepsItsMinuteAheadAndAYouTubeSongAheadIsNotHeld() {
        val control = LossyHoldBack(wantsMore, 60_000_000L, 60_000_000L, flac = { it.mediaId == "a" },
            flacStartUs = 10_000_000L, playing = { "a" }) { false }
        assertTrue(control.shouldContinueLoading(at(0, 50, loading = 0)))
        assertFalse(control.shouldContinueLoading(at(0, 60, loading = 0)))
        assertTrue("b is YouTube's: fetched as before", control.shouldContinueLoading(at(-10, 120, loading = 1)))
    }

    // ---- Data saver ----------------------------------------------------------------

    private fun saver(saving: () -> Boolean, flac: String? = null, whole: () -> Boolean = { false }, holds: () -> Unit = {}) =
        LossyHoldBack(wantsMore, 60_000_000L, 60_000_000L, flac = { it.mediaId == flac }, flacStartUs = 10_000_000L,
            playing = { "a" }, whole = whole, saving = saving, onHold = holds) { false }

    @Test fun savingTheSongPlayingIsFetchedTwoMinutesAhead() {
        val control = saver({ true })
        assertTrue(control.shouldContinueLoading(at(30, 119, loading = 0)))
        assertFalse(control.shouldContinueLoading(at(30, 120, loading = 0)))
    }

    @Test fun notSavingTheSongIsFetchedAsFarAsThePlayerLikes() {
        val control = saver({ false })
        assertTrue(control.shouldContinueLoading(at(30, 600, loading = 0)))
        assertTrue("paused too", control.shouldContinueLoading(at(30, 600, loading = 0, playing = false)))
        assertTrue("and the next song", control.shouldContinueLoading(at(-10, 100, loading = 1)))
    }

    @Test fun pausedWhileSavingFetchingStopsHalfAMinutePastThePlaceAndGoesOnWithPlay() {
        val control = saver({ true })
        assertTrue(control.shouldContinueLoading(at(30, 29, loading = 0, playing = false)))
        assertFalse(control.shouldContinueLoading(at(30, 30, loading = 0, playing = false)))
        // A song ahead isn't fetched either while paused.
        assertFalse(control.shouldContinueLoading(at(-20, 30, loading = 1, playing = false)))
        // Played again: up to the two minutes.
        assertTrue(control.shouldContinueLoading(at(30, 30, loading = 0)))
    }

    @Test fun savingAFlacIsFetchedTwoMinutesAheadTooAndAQuarterOfAMinuteWhilePaused() {
        val control = LossyHoldBack(wantsMore, 60_000_000L, 120_000_000L, flac = { it.mediaId == "a" }, playing = { "a" }, saving = { true }) { false }
        assertTrue(control.shouldContinueLoading(at(30, 119, loading = 0)))
        assertFalse(control.shouldContinueLoading(at(30, 120, loading = 0)))
        assertFalse("a minute while it may be skipped", control.shouldContinueLoading(at(5, 60, loading = 0)))
        assertTrue("on again with a minute and a half left", control.shouldContinueLoading(at(61, 89, loading = 0)))
        assertFalse(control.shouldContinueLoading(at(30, 15, loading = 0, playing = false)))
    }

    /** The next song's opening is still fetched in time to start it, or blend into it. */
    @Test fun savingTheNextSongGetsItsFirstSecondsUntilTheTwoMinutesReachIntoIt() {
        val control = saver({ true })
        // 150 s of a left, 155 s buffered: 5 s of b.
        assertTrue(control.shouldContinueLoading(at(-150, 155, loading = 1)))
        assertFalse(control.shouldContinueLoading(at(-150, 160, loading = 1)))
        // 20 s of a left: b too, up to two minutes in all.
        assertTrue("on from its first seconds", control.shouldContinueLoading(at(-20, 30, loading = 1)))
        assertTrue(control.shouldContinueLoading(at(-20, 79, loading = 1)))
        assertFalse("a minute of it at most: it may be skipped", control.shouldContinueLoading(at(-20, 80, loading = 1)))
        assertFalse(control.shouldContinueLoading(at(-70, 120, loading = 1)))
        assertTrue(control.shouldContinuePreloading(PlayerId.UNSET, streamed, androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(1), 5_000_000L))
        assertFalse(control.shouldContinuePreloading(PlayerId.UNSET, streamed, androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(1), 10_000_000L))
    }

    /** "Preload whole lossless songs: Always" is a choice made for any network: saving doesn't undo it. */
    @Test fun savingAFlacAheadIsStillFetchedWholeWhenThatWasChosen() {
        val control = saver({ true }, flac = "b", whole = { true })
        assertTrue(control.shouldContinueLoading(at(-20, 100, loading = 1)))
        assertTrue(control.shouldContinuePreloading(PlayerId.UNSET, streamed, androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(1), 60_000_000L))
        // A YouTube song ahead still gets only its first seconds.
        assertFalse(saver({ true }, whole = { true }).shouldContinueLoading(at(-150, 160, loading = 1)))
    }

    @Test fun songsOnThePhoneAreNeverHeldForData() {
        val control = saver({ true })
        val local = queue(local = true)
        assertTrue(control.shouldContinueLoading(at(30, 600, loading = 0, timeline = local)))
        assertTrue(control.shouldContinueLoading(at(30, 600, loading = 0, playing = false, timeline = local)))
    }

    /** A network change reaches the next question: nothing is set up again. */
    @Test fun savingIsAskedEachTimeSoANetworkChangeTakesHoldAtOnce() {
        var saving = false
        val control = saver({ saving })
        assertTrue(control.shouldContinueLoading(at(30, 300, loading = 0)))
        saving = true
        assertFalse(control.shouldContinueLoading(at(30, 300, loading = 0)))
        saving = false
        assertTrue(control.shouldContinueLoading(at(30, 300, loading = 0)))
    }

    /** Once stopped, fetching goes on only some way under the limit: each stop ends a request, each start opens one. */
    @Test fun aLimitLetsFetchingGoOnOnlyOnceTheBufferHasFallenSomeWay() {
        val control = saver({ true })
        assertFalse(control.shouldContinueLoading(at(30, 120, loading = 0)))
        assertFalse(control.shouldContinueLoading(at(40, 110, loading = 0)))
        assertTrue(control.shouldContinueLoading(at(60, 89, loading = 0)))
        assertTrue(control.shouldContinueLoading(at(61, 110, loading = 0)))
    }

    @Test fun eachHoldIsPassedOnSoTheRequestUnderItEnds() {
        var holds = 0
        val control = saver({ true }, holds = { holds++ })
        control.shouldContinueLoading(at(30, 60, loading = 0))
        assertEquals(0, holds)
        control.shouldContinueLoading(at(30, 120, loading = 0))
        assertEquals(1, holds)
        control.shouldContinuePreloading(PlayerId.UNSET, streamed, androidx.media3.exoplayer.source.MediaSource.MediaPeriodId(1), 10_000_000L)
        assertEquals(2, holds)
    }

    // ---- Music video buffering -------------------------------------------------------

    /** A one-song timeline whose item is [uri], as the player passes for a video item or its picture side. */
    private fun videoTimeline(uri: android.net.Uri) = object : Timeline() {
        val item = androidx.media3.common.MediaItem.Builder().setMediaId("a").setUri(uri).build()
        override fun getWindowCount() = 1
        override fun getWindow(windowIndex: Int, window: Window, defaultPositionProjectionUs: Long): Window =
            window.set(windowIndex, item, null, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, true, false, null, 0L, 200_000_000L, windowIndex, windowIndex, 0L)
        override fun getPeriodCount() = 1
        override fun getPeriod(periodIndex: Int, period: Period, setIds: Boolean): Period =
            period.set(periodIndex, periodIndex, periodIndex, 200_000_000L, 0L)
        override fun getIndexOfPeriod(uid: Any) = uid as? Int ?: C.INDEX_UNSET
        override fun getUidOfPeriod(periodIndex: Int): Any = periodIndex
    }

    /** The main player's base load control, with its 15 minute time window and 48 MB byte target. */
    private fun baseLoadControl() = androidx.media3.exoplayer.DefaultLoadControl.Builder()
        .setBufferDurationsMsForStreaming(30_000, 15 * 60 * 1000, 500, 2_000)
        .setTargetBufferBytes(48 * 1024 * 1024)
        .setPrioritizeTimeOverSizeThresholds(true)
        .build()

    @Test fun aMusicVideoIsFetchedOnlyHalfAMinuteAhead() {
        for (uri in listOf(videoOnlyUri("a"), videoStreamUri("a"))) {
            val control = LossyHoldBack(baseLoadControl(), 60_000_000L) { false }
            control.onPrepared(PlayerId.UNSET)
            val video = videoTimeline(uri)
            // Under the cap, the base load control still decides.
            assertTrue(control.shouldContinueLoading(at(30, 29, loading = 0, timeline = video)))
            // At the cap it stops, regardless of what the base control would allow.
            assertFalse(control.shouldContinueLoading(at(30, 30, loading = 0, timeline = video)))
            assertFalse(control.shouldContinueLoading(at(30, 120, loading = 0, timeline = video)))
            // Once the buffer falls under the resume gap, fetching carries on.
            assertTrue(control.shouldContinueLoading(at(30, 14, loading = 0, timeline = video)))
            control.onStopped(PlayerId.UNSET)
            control.onReleased(PlayerId.UNSET)
        }
    }

    @Test fun audioSongsAreNotHeldToTheVideoCap() {
        val control = LossyHoldBack(wantsMore, 60_000_000L) { false }
        // At two minutes buffered, past the video cap, audio still follows the base control's answer.
        assertTrue(control.shouldContinueLoading(at(30, 120, loading = 0, timeline = streamed)))
    }

    @Test fun savingDataASongThatJustStartedIsFetchedOnlyAMinuteAhead() {
        val control = LossyHoldBack(wantsMore, 60_000_000L, saving = { true }) { false }
        assertTrue(control.shouldContinueLoading(at(5, 59, loading = 0)))
        assertFalse(control.shouldContinueLoading(at(5, 60, loading = 0)))
        // Half a minute in it's likely to be heard through: two minutes ahead, as before.
        assertTrue(control.shouldContinueLoading(at(31, 34, loading = 0)))
        assertTrue(control.shouldContinueLoading(at(31, 119, loading = 0)))
        assertFalse(control.shouldContinueLoading(at(31, 120, loading = 0)))
    }
}
