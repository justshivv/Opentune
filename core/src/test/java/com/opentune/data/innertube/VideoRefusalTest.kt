package com.opentune.data.innertube

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRefusalTest {
    private val refusedUrl =
        "https://rr1---sn-test.googlevideo.com/videoplayback?c=ANDROID_VR&cver=1.65.10&id=test"

    @Test fun aRefusedVideoUrlStopsThePlayersRetriesAndStandsTheClientDownForThatVideo() = runBlocking {
        val videoId = "refused-video-playback-test"
        StreamResolver.clearVideoRefusal(videoId)
        StreamResolver.holdVideo(videoId, refusedUrl, kbps = 3_199, cap = VideoQuality.AUTO)

        StreamResolver.onPlaybackRefused(refusedUrl, 403)

        assertFalse(StreamResolver.holdsResolvedVideo(videoId))
        assertTrue(StreamResolver.isVideoPlaybackRefused(videoId))
        assertTrue(StreamResolver.isClientStoodDown(videoId, PlayerClient.ANDROID_VR))
        // The player's own retry resolves again; it must fail fast instead of walking every client.
        assertNull(StreamResolver.resolveVideo(videoId))
    }

    @Test fun anExplicitVideoTapClearsTheRefusalForANewAttempt() {
        val videoId = "cleared-video-refusal-test"
        StreamResolver.clearVideoRefusal(videoId)
        StreamResolver.holdVideo(videoId, refusedUrl, kbps = 3_199, cap = VideoQuality.AUTO)
        StreamResolver.onPlaybackRefused(refusedUrl, 403)
        assertTrue(StreamResolver.isVideoPlaybackRefused(videoId))

        StreamResolver.clearVideoRefusal(videoId)

        assertFalse(StreamResolver.isVideoPlaybackRefused(videoId))
    }

    @Test fun aNonRefusalStatusLeavesTheVideoAlone() {
        val videoId = "not-refused-video-test"
        StreamResolver.clearVideoRefusal(videoId)
        StreamResolver.holdVideo(videoId, refusedUrl, kbps = 3_199, cap = VideoQuality.AUTO)

        StreamResolver.onPlaybackRefused(refusedUrl, 500)

        assertTrue(StreamResolver.holdsResolvedVideo(videoId))
        assertFalse(StreamResolver.isVideoPlaybackRefused(videoId))
    }

    @Test fun aRefusedAudioUrlIsNotMarkedAsARefusedVideo() {
        val audioUrl =
            "https://rr1---sn-test.googlevideo.com/videoplayback?c=IOS&cver=21.26.4&id=audio-test"
        StreamResolver.onPlaybackRefused(audioUrl, 403)
        assertFalse(StreamResolver.isVideoPlaybackRefused("audio-test"))
    }
}
