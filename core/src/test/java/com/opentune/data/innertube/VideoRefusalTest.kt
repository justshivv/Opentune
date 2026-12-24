package com.opentune.data.innertube

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRefusalTest {
    private fun url(id: String, client: String = "ANDROID_VR", version: String = "1.65.10") =
        "https://rr1---sn-test.googlevideo.com/videoplayback?c=$client&cver=$version&id=$id"

    @Test fun aRefusedVideoUrlStandsTheClientDownAndAllowsOneFreshResolve() = runBlocking {
        val videoId = "refused-video-playback-test"
        val firstUrl = url("first")
        StreamResolver.clearVideoRefusal(videoId)
        StreamResolver.holdVideo(videoId, firstUrl, kbps = 3_199, cap = 360)

        StreamResolver.onPlaybackRefused(firstUrl, 403)

        assertFalse(StreamResolver.holdsResolvedVideo(videoId))
        assertEquals(1, StreamResolver.videoRefusalCount(videoId, 360))
        assertFalse(StreamResolver.isVideoPlaybackBlocked(videoId, 360))
        assertTrue(StreamResolver.isClientStoodDown(videoId, PlayerClient.ANDROID_VR))

        // One fresh resolve is allowed after the first refusal. If that URL is refused too,
        // the player's remaining retries fail fast instead of walking every client again.
        val secondUrl = url("second")
        StreamResolver.holdVideo(videoId, secondUrl, kbps = 2_000, cap = 360)
        StreamResolver.onPlaybackRefused(secondUrl, 403)

        assertEquals(2, StreamResolver.videoRefusalCount(videoId, 360))
        assertTrue(StreamResolver.isVideoPlaybackBlocked(videoId, 360))
        assertNull(StreamResolver.resolveVideo(videoId, 360))
    }

    @Test fun aPlayedVideoUrlClearsTheRefusalCountForALaterFailure() = runBlocking {
        val videoId = "played-video-clears-refusal-test"
        val firstUrl = url("played-first")
        StreamResolver.clearVideoRefusal(videoId)
        StreamResolver.holdVideo(videoId, firstUrl, kbps = 3_199, cap = 360)

        StreamResolver.onPlaybackRefused(firstUrl, 403)
        assertEquals(1, StreamResolver.videoRefusalCount(videoId, 360))

        // The fresh resolve's URL opens successfully, ending the refusal episode.
        val secondUrl = url("played-second")
        StreamResolver.holdVideo(videoId, secondUrl, kbps = 2_000, cap = 360)
        StreamResolver.onPlaybackOpened(secondUrl)
        assertEquals(0, StreamResolver.videoRefusalCount(videoId, 360))

        // A 403 later in the same play is a fresh first refusal, not a fail-fast second one.
        StreamResolver.onPlaybackRefused(secondUrl, 403)
        assertEquals(1, StreamResolver.videoRefusalCount(videoId, 360))
        assertFalse(StreamResolver.isVideoPlaybackBlocked(videoId, 360))
    }

    @Test fun openingAnotherStreamDoesNotClearAVideoRefusal() {
        val videoId = "other-stream-clears-refusal-test"
        val refusedUrl = url("video-url")
        StreamResolver.clearVideoRefusal(videoId)
        StreamResolver.holdVideo(videoId, refusedUrl, kbps = 3_199, cap = 360)
        StreamResolver.onPlaybackRefused(refusedUrl, 403)

        StreamResolver.onPlaybackOpened(url("some-audio", client = "IOS", version = "21.26.4"))

        assertEquals(1, StreamResolver.videoRefusalCount(videoId, 360))
    }

    @Test fun aChosenSizeRefusalDoesNotBlockTheAutoRetry() = runBlocking {
        val videoId = "auto-retry-after-chosen-refusal-test"
        val chosenUrl = url("chosen")
        StreamResolver.clearVideoRefusal(videoId)
        StreamResolver.holdVideo(videoId, chosenUrl, kbps = 3_199, cap = 360)

        StreamResolver.onPlaybackRefused(chosenUrl, 403)

        assertEquals(1, StreamResolver.videoRefusalCount(videoId, 360))
        assertEquals(0, StreamResolver.videoRefusalCount(videoId, VideoQuality.AUTO))
        assertFalse(StreamResolver.isVideoPlaybackBlocked(videoId, VideoQuality.AUTO))
        // The error handler's Auto retry resolves and holds its own address instead of being blocked.
        val autoUrl = url("auto", client = "IOS", version = "21.26.4")
        StreamResolver.holdVideo(videoId, autoUrl, kbps = 1_200, cap = VideoQuality.AUTO)
        assertEquals(autoUrl, StreamResolver.resolveVideo(videoId, VideoQuality.AUTO))
    }

    @Test fun anExplicitVideoTapClearsTheRefusalForANewAttempt() {
        val videoId = "cleared-video-refusal-test"
        StreamResolver.clearVideoRefusal(videoId)
        val firstUrl = url("clear-first")
        StreamResolver.holdVideo(videoId, firstUrl, kbps = 3_199, cap = 360)
        StreamResolver.onPlaybackRefused(firstUrl, 403)
        val secondUrl = url("clear-second")
        StreamResolver.holdVideo(videoId, secondUrl, kbps = 2_000, cap = 360)
        StreamResolver.onPlaybackRefused(secondUrl, 403)
        assertTrue(StreamResolver.isVideoPlaybackBlocked(videoId, 360))

        StreamResolver.clearVideoRefusal(videoId)

        assertEquals(0, StreamResolver.videoRefusalCount(videoId, 360))
        assertFalse(StreamResolver.isVideoPlaybackBlocked(videoId, 360))
    }

    @Test fun aNonRefusalStatusLeavesTheVideoAlone() {
        val videoId = "not-refused-video-test"
        StreamResolver.clearVideoRefusal(videoId)
        val refusedUrl = url("not-refused")
        StreamResolver.holdVideo(videoId, refusedUrl, kbps = 3_199, cap = VideoQuality.AUTO)

        StreamResolver.onPlaybackRefused(refusedUrl, 500)

        assertTrue(StreamResolver.holdsResolvedVideo(videoId))
        assertEquals(0, StreamResolver.videoRefusalCount(videoId, VideoQuality.AUTO))
        assertFalse(StreamResolver.isVideoPlaybackBlocked(videoId, VideoQuality.AUTO))
    }

    @Test fun aRefusedAudioUrlIsNotMarkedAsARefusedVideo() {
        StreamResolver.clearVideoRefusal("audio-test")
        StreamResolver.onPlaybackRefused(url("audio-test", client = "IOS", version = "21.26.4"), 403)
        assertEquals(0, StreamResolver.videoRefusalCount("audio-test", VideoQuality.AUTO))
        assertFalse(StreamResolver.isVideoPlaybackBlocked("audio-test", VideoQuality.AUTO))
    }
}
