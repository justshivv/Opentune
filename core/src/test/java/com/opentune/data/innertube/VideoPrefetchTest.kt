package com.opentune.data.innertube

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoPrefetchTest {
    private val url = "https://rr1---sn-test.googlevideo.com/videoplayback?id=test"

    @Test fun aHeldVideoIsReusedOnlyAtTheSizeAndCeilingItWasResolvedFor() {
        val videoId = "held-video-quality-test"
        StreamResolver.holdVideo(videoId, url, kbps = 3_199, cap = 720)

        assertTrue(StreamResolver.hasHeldVideo(videoId))
        assertTrue(StreamResolver.heldVideoFits(videoId, 720, ceiling = 3_199))
        assertTrue(StreamResolver.heldVideoFits(videoId, 720, ceiling = 10_000))
        // Another chosen size must resolve again rather than play this picture.
        assertFalse(StreamResolver.heldVideoFits(videoId, 480, ceiling = Int.MAX_VALUE))
        assertFalse(StreamResolver.heldVideoFits(videoId, VideoQuality.AUTO, ceiling = Int.MAX_VALUE))
        // A picture heavier than the connection asking now must resolve again.
        assertFalse(StreamResolver.heldVideoFits(videoId, 720, ceiling = 3_198))
        assertFalse(StreamResolver.heldVideoFits("no-held-video-test", 720, ceiling = Int.MAX_VALUE))
    }

    @Test fun aHeldVideoResolvedAtAutoDoesNotMatchAChosenSize() {
        val videoId = "held-video-auto-test"
        StreamResolver.holdVideo(videoId, url, kbps = 2_500, cap = VideoQuality.AUTO)

        assertTrue(StreamResolver.heldVideoFits(videoId, VideoQuality.AUTO, ceiling = 2_500))
        assertFalse(StreamResolver.heldVideoFits(videoId, 720, ceiling = Int.MAX_VALUE))
    }

    @Test fun prefetchingAVideoAlreadyHeldKeepsItReadyForTheTap() = runBlocking {
        val videoId = "held-video-prefetch-test"
        StreamResolver.holdVideo(videoId, url, kbps = 1_500, cap = VideoQuality.START)

        StreamResolver.prefetchVideo(videoId)

        assertTrue(StreamResolver.hasHeldVideo(videoId))
        assertTrue(StreamResolver.heldVideoFits(videoId, VideoQuality.START, ceiling = Int.MAX_VALUE))
    }
}
