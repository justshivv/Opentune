package com.opentune.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test

class LoudnessSourceTest {
    private val youtubeFile = DownloadedLoudness("/d/a.webm", db = 6.0, fromYouTube = true, renditionKey = null, provider = null, codec = null)
    private val flacFile = DownloadedLoudness("/d/a.flac", db = -2.5, fromYouTube = false, renditionKey = "key-1", provider = "Lossless", codec = "flac")

    @Test fun youtubeStreamUsesYouTubesFigure() {
        assertEquals(LoudnessPick(7.0, LoudnessOrigin.YOUTUBE), pickLoudness(PlayingRendition.YouTube, 7.0, flacFile))
    }

    @Test fun youtubeStreamOfflineFallsBackToTheYouTubeDownloadsFigure() {
        assertEquals(LoudnessPick(6.0, LoudnessOrigin.YOUTUBE), pickLoudness(PlayingRendition.YouTube, null, youtubeFile))
    }

    @Test fun youtubeStreamNeverBorrowsAnotherMastersMeasurement() {
        assertNull(pickLoudness(PlayingRendition.YouTube, null, flacFile))
    }

    @Test fun downloadedFlacUsesItsOwnMeasurementOverYouTubes() {
        assertEquals(LoudnessPick(-2.5, LoudnessOrigin.FILE), pickLoudness(PlayingRendition.Downloaded("/d/a.flac"), 7.0, flacFile))
    }

    @Test fun downloadedFlacWithoutAMeasurementGetsNone() {
        assertNull(pickLoudness(PlayingRendition.Downloaded("/d/a.flac"), 7.0, flacFile.copy(db = null)))
    }

    @Test fun downloadedYouTubeFileUsesYouTubesFigure() {
        val playing = PlayingRendition.Downloaded("/d/a.webm")
        assertEquals(LoudnessPick(6.0, LoudnessOrigin.YOUTUBE), pickLoudness(playing, 7.0, youtubeFile))
        assertEquals(LoudnessPick(7.0, LoudnessOrigin.YOUTUBE), pickLoudness(playing, 7.0, youtubeFile.copy(db = null)))
    }

    @Test fun aReplacedFileDoesNotKeepTheOldMeasurement() {
        assertNull(pickLoudness(PlayingRendition.Downloaded("/d/old.webm"), 7.0, flacFile))
    }

    @Test fun externalStreamUsesTheMeasurementOfTheSameRendition() {
        val playing = PlayingRendition.External("key-1", "Lossless", "flac")
        assertEquals(LoudnessPick(-2.5, LoudnessOrigin.DOWNLOAD), pickLoudness(playing, 7.0, flacFile))
        assertEquals(LoudnessPick(7.0, LoudnessOrigin.YOUTUBE), pickLoudness(playing.copy(key = "key-2"), 7.0, flacFile))
        assertNull(pickLoudness(playing.copy(key = "key-2"), null, flacFile))
    }

    @Test fun externalStreamMatchesAnOlderDownloadByProviderAndCodec() {
        val older = flacFile.copy(renditionKey = null)
        assertEquals(LoudnessPick(-2.5, LoudnessOrigin.DOWNLOAD), pickLoudness(PlayingRendition.External("k", "Lossless", "FLAC"), 7.0, older))
        assertNull(pickLoudness(PlayingRendition.External("k", "Other add-on", "flac"), null, older))
        assertNull(pickLoudness(PlayingRendition.External("k", "Lossless", "alac"), null, older))
        assertNull(pickLoudness(PlayingRendition.External("k", null, null), null, older))
    }

    /** With none, a loud song's cut came off when a better stream took over, and it got louder mid-song. */
    @Test fun anUnmeasuredExternalStreamKeepsTheLevelTheSongHadOnYouTube() {
        val playing = PlayingRendition.External("key-1", "JioSaavn", null)
        val onYouTube = pickLoudness(PlayingRendition.YouTube, 7.0, null)
        assertEquals(onYouTube, pickLoudness(playing, 7.0, youtubeFile))
        assertEquals(onYouTube, pickLoudness(playing, 7.0, null))
        assertNull(pickLoudness(playing, null, null))
    }

    @Test fun otherSourcesGetNone() {
        assertNull(pickLoudness(PlayingRendition.Other, 7.0, youtubeFile))
    }

    @Test fun aFilesWholeMeasurementComesFirstWithItsPeak() {
        val measured = youtubeFile.copy(measuredDb = 4.2, truePeakDb = -0.8)
        // Even a file from YouTube goes by what it measures, peaks and all.
        assertEquals(LoudnessPick(4.2, LoudnessOrigin.FILE, -0.8), pickLoudness(PlayingRendition.Downloaded("/d/a.webm"), 7.0, measured))
        // Its stream still goes by YouTube's figure.
        assertEquals(LoudnessPick(7.0, LoudnessOrigin.YOUTUBE), pickLoudness(PlayingRendition.YouTube, 7.0, measured))
    }

    @Test fun aStreamOfTheMeasuredFileTakesItsPeakToo() {
        val measured = flacFile.copy(measuredDb = -3.0, truePeakDb = -4.5)
        assertEquals(LoudnessPick(-3.0, LoudnessOrigin.DOWNLOAD, -4.5),
            pickLoudness(PlayingRendition.External("key-1", "Lossless", "flac"), 7.0, measured))
    }

    @Test fun theMusicOnThePhoneIsNotTheDownloadsBusiness() {
        assertNull(pickLoudness(PlayingRendition.Local("content://media/external/audio/media/1"), 7.0, youtubeFile))
    }

    @Test fun aStreamGoesByItsDownloadThenItsEarlierPlayThenYouTube() {
        val playing = PlayingRendition.External("key-1", "Lossless", "flac")
        val earlier = LoudnessPick(4.0, LoudnessOrigin.STREAM, -1.0)
        val download = DownloadedLoudness("/a.flac", -2.5, fromYouTube = false, renditionKey = "key-1", provider = "Lossless", codec = "flac")
        assertEquals(LoudnessPick(-2.5, LoudnessOrigin.DOWNLOAD), pickLoudness(playing, 7.0, download, earlier))
        // Both there: its own figure, not YouTube's.
        assertEquals(earlier, pickLoudness(playing, 7.0, null, earlier))
        assertEquals(earlier, pickLoudness(playing, null, null, earlier))
        assertEquals(LoudnessPick(7.0, LoudnessOrigin.YOUTUBE), pickLoudness(playing, 7.0, null, null))
        // And never for YouTube's own stream.
        assertEquals(LoudnessPick(7.0, LoudnessOrigin.YOUTUBE), pickLoudness(PlayingRendition.YouTube, 7.0, null, earlier))
    }

    @Test fun aStreamLevelledByYouTubesFigureIsStillMeasured() {
        fun measures(origin: LoudnessOrigin?, peak: Double? = null, better: Boolean = true) =
            measuresStream(origin?.let { LoudnessPick(3.0, it, peak) }) { better }
        assertTrue(measures(null))
        assertTrue(measures(LoudnessOrigin.YOUTUBE))
        assertFalse(measures(LoudnessOrigin.DOWNLOAD))
        assertFalse("measured whole", measures(LoudnessOrigin.STREAM, peak = -1.0))
        assertTrue("measured in part", measures(LoudnessOrigin.STREAM))
        assertFalse("as good as it gets", measures(LoudnessOrigin.STREAM, better = false))
    }
}
