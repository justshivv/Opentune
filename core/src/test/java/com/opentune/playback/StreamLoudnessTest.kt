package com.opentune.playback

import androidx.media3.common.C
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StreamLoudnessTest {
    private fun result(seconds: Double, lufs: Double = -9.0, peak: Double = -0.5) = LoudnessMeter.Result(lufs, peak, seconds)

    /** Media3's offset for the first stream a player plays; each next one in a run is further on. */
    private val first = 1_000_000_000_000L

    @Before fun fresh() {
        StreamLoudness.stop()
        StreamLoudness.awaitIdle()
    }

    @Test fun aSongHeardWholeKeepsLoudnessAndPeak() {
        val kept = StreamLoudness.keep(result(197.0), 197_000, whole = true, durationMs = 200_000, before = null)
        assertEquals(-9.0, kept!!.lufs, 0.0)
        assertEquals(-0.5, kept.truePeakDb!!, 0.0)
    }

    @Test fun halfASongKeepsLoudnessOnly() {
        val kept = StreamLoudness.keep(result(120.0), 120_000, whole = false, durationMs = 200_000, before = null)
        assertNotNull(kept)
        assertNull(kept!!.truePeakDb)
        // 90% heard (a crossfade's tail, a skipped chorus) isn't the whole song's peak either.
        assertNull(StreamLoudness.keep(result(180.0), 180_000, whole = true, durationMs = 200_000, before = null)!!.truePeakDb)
        // Nor is nearly all of it, with a stretch missed.
        assertNull(StreamLoudness.keep(result(199.0), 199_000, whole = false, durationMs = 200_000, before = null)!!.truePeakDb)
    }

    @Test fun aFigureThatIsntANumberIsntKept() {
        val silentPeak = LoudnessMeter.Result(-9.0, Double.NEGATIVE_INFINITY, 199.0)
        assertNull(StreamLoudness.keep(silentPeak, 199_000, whole = true, durationMs = 200_000, before = null)!!.truePeakDb)
        assertNull(StreamLoudness.keep(LoudnessMeter.Result(Double.NaN, -1.0, 199.0), 199_000, whole = true, durationMs = 200_000, before = null))
    }

    @Test fun onlyAPlayLongEnoughCanLeaveAFigure() {
        assertTrue(StreamLoudness.canKeep(30_000))
        assertFalse(StreamLoudness.canKeep(25_000))
        assertFalse(StreamLoudness.canKeep(0))
        // Started (or resumed) too far in to hear half of it.
        assertTrue(StreamLoudness.canKeep(200_000, fromMs = 90_000))
        assertFalse(StreamLoudness.canKeep(200_000, fromMs = 120_000))
    }

    @Test fun tooLittleOrAnUnknownLengthKeepsNothing() {
        assertNull(StreamLoudness.keep(result(90.0), 90_000, whole = false, durationMs = 200_000, before = null))
        assertNull(StreamLoudness.keep(result(20.0), 20_000, whole = true, durationMs = 21_000, before = null))
        assertNull(StreamLoudness.keep(result(190.0), 190_000, whole = true, durationMs = 0, before = null))
    }

    @Test fun aThinnerHearingNeverReplacesAFullerOne() {
        val whole = StreamLoudness.Measured(-9.0, -0.5, 197.0, StreamLoudness.METHOD)
        assertNull(StreamLoudness.keep(result(150.0, lufs = -12.0), 150_000, false, 200_000, whole))
        val part = StreamLoudness.Measured(-9.0, null, 120.0, StreamLoudness.METHOD)
        assertNull(StreamLoudness.keep(result(110.0, lufs = -12.0), 110_000, false, 200_000, part))
        assertEquals(150.0, StreamLoudness.keep(result(150.0, lufs = -12.0), 150_000, false, 200_000, part)!!.seconds, 0.0)
        assertNotNull(StreamLoudness.keep(result(198.0, lufs = -12.0), 198_000, true, 200_000, whole))
    }

    @Test fun coverageCountsEachMomentOnceAndFindsTheLongestGap() {
        val c = StreamLoudness.Coverage()
        assertEquals(1, c.add(0, 10_000_000).size)
        // A seek back: only what's past the part heard is new.
        val again = c.add(5_000_000, 12_000_000)
        assertEquals(1, again.size)
        assertEquals(10_000_000L, again[0][0])
        // A buffer a microsecond on from the last is no gap.
        c.add(12_000_001, 20_000_000)
        assertEquals(20_000_000L, c.heardUs(20_000_000))
        assertEquals(0L, c.longestGapUs(20_000_000))
        // Heard from 25 s to the end of a 30 s song: 5 s missed between.
        c.add(25_000_000, 30_000_000)
        assertEquals(5_000_000L, c.longestGapUs(30_000_000))
        // The end not reached counts as missed too.
        assertEquals(10_000_000L, c.longestGapUs(40_000_000))
    }

    @Test fun onlyStreamsWithALastingIdentityAreKept() {
        val saavn = com.opentune.data.lossless.JioSaavnStreamSource.provider
        assertEquals("addon:abc", StreamLoudness.identity("v1", "Lossless", "addon-1", "t-9", "abc", "https://a.example/x?token=1"))
        // JioSaavn's matched track, by its address's path: a new token is the same track, another match isn't.
        val one = StreamLoudness.identity("v1", saavn, null, null, "random", "https://aac.example.com/123/abc_320.mp4?token=1")!!
        assertTrue(one.startsWith("saavn:v1:"))
        assertFalse("no address in the key", one.contains("example") || one.contains("abc_320"))
        assertEquals(one, StreamLoudness.identity("v1", saavn, null, null, "other", "https://aac.example.com/123/abc_320.mp4?token=2"))
        assertFalse(one == StreamLoudness.identity("v1", saavn, null, null, "random", "https://aac.example.com/456/def_320.mp4?token=1"))
        assertNull(StreamLoudness.identity("v1", "Lossless", "addon-1", null, "random", "https://a.example/x"))
        assertNull(StreamLoudness.identity("v1", "Somewhere", null, null, "random", "https://a.example/x"))
    }

    /** [seconds] of a stereo 997 Hz tone at [db] dBFS, as the decoder hands it over in [encoding]. */
    private fun tone(db: Double, seconds: Int, encoding: Int = C.ENCODING_PCM_16BIT, rate: Int = 44_100): ByteBuffer {
        val amp = Math.pow(10.0, db / 20)
        val frames = rate * seconds
        val width = when (encoding) { C.ENCODING_PCM_8BIT -> 1; C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; else -> 4 }
        val buf = ByteBuffer.allocate(frames * 2 * width).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = amp * sin(2 * PI * 997 * i / rate)
            repeat(2) {
                when (encoding) {
                    C.ENCODING_PCM_8BIT -> buf.put((Math.round(v * 127).toInt() + 128).toByte())
                    C.ENCODING_PCM_16BIT -> buf.putShort((v * 32767).toInt().toShort())
                    C.ENCODING_PCM_24BIT -> { val x = (v * 8388607).toInt(); buf.put(x.toByte()); buf.put((x shr 8).toByte()); buf.put((x shr 16).toByte()) }
                    else -> buf.putFloat(v.toFloat())
                }
            }
        }
        buf.flip()
        return buf
    }

    /**
     * [audio] of the stream at [offset], in decoder-sized pieces of whole frames as the sink sees
     * them, the first [fromUs] into its song.
     */
    private fun play(offset: Long, audio: ByteBuffer, fromUs: Long = 0L, encoding: Int = C.ENCODING_PCM_16BIT, rate: Int = 44_100) {
        StreamLoudness.streamOffset(offset)
        val frameBytes = 2 * when (encoding) { C.ENCODING_PCM_8BIT -> 1; C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; else -> 4 }
        var frames = 0L
        while (audio.hasRemaining()) {
            val piece = audio.slice().apply { limit(minOf(remaining(), frameBytes * 4096)) }
            StreamLoudness.feed(piece, encoding, 2, rate, offset + fromUs + frames * 1_000_000L / rate)
            frames += piece.limit() / frameBytes
            audio.position(audio.position() + piece.limit())
        }
    }

    private fun figure(key: String): Pair<Double, Double?>? {
        StreamLoudness.awaitIdle()
        return StreamLoudness.figureFor(key)
    }

    @Test fun aWholePlayIsMeasuredAndFoundAgainInEveryEncoding() {
        for ((n, encoding) in listOf(C.ENCODING_PCM_8BIT, C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_FLOAT).withIndex()) {
            // 8 bits round a -20 dBFS tone's crest by a few tenths of a dB.
            val within = if (encoding == C.ENCODING_PCM_8BIT) 0.5 else 0.2
            val key = "addon:test-$n"
            StreamLoudness.play(key, 10L + n, 40_000)
            play(first + n, tone(-20.0, 40, encoding), encoding = encoding)
            StreamLoudness.play(null, 10L + n, 0)
            val (db, peak) = figure(key)!!
            assertEquals("encoding $encoding", -20.0 + 14.0, db, 0.15)
            assertEquals(-20.0, peak!!, within)
        }
    }

    @Test fun aPlayNotHeardEnoughLeavesNoFigure() {
        StreamLoudness.play("addon:short", 1, 200_000)
        play(first, tone(-20.0, 35))
        StreamLoudness.play(null, 1, 0, levelling = true)
        assertNull(figure("addon:short"))
    }

    @Test fun aPartHeardAgainAfterASeekBackIsCountedOnce() {
        // 25 s, then back to the start and the same 25 s again: 25 s heard, too little to keep.
        StreamLoudness.play("addon:seek", 1, 40_000)
        play(first, tone(-20.0, 25))
        StreamLoudness.flushed()
        play(first, tone(-20.0, 25))
        StreamLoudness.play(null, 1, 0, levelling = true)
        assertNull(figure("addon:seek"))
        // Back to 10 s and on to the end: all 40 s heard once, kept with its peak.
        StreamLoudness.play("addon:seek2", 2, 40_000)
        play(first + 1, tone(-20.0, 25))
        StreamLoudness.flushed()
        play(first + 1, tone(-20.0, 30), fromUs = 10_000_000L)
        StreamLoudness.play(null, 2, 0)
        assertNotNull(figure("addon:seek2")!!.second)
    }

    @Test fun aSeekForwardKeepsLoudnessButNoPeak() {
        StreamLoudness.play("addon:seek-forward", 1, 40_000)
        play(first, tone(-20.0, 20))
        StreamLoudness.flushed()
        // 1.5 s skipped over: nearly all of it heard, but not every peak.
        play(first, tone(-20.0, 20), fromUs = 21_500_000L)
        StreamLoudness.play(null, 1, 0, levelling = true)
        assertNull(figure("addon:seek-forward")!!.second)
    }

    // A play joined partway (levelling turned on, a stream named late) used to keep a peak.
    @Test fun aPlayJoinedPartwayKeepsNoPeak() {
        StreamLoudness.play(null, 1, 0, levelling = true)
        play(first, tone(-20.0, 30))
        StreamLoudness.play("addon:joined", 1, 70_000)
        play(first, tone(-20.0, 40), fromUs = 30_000_000L)
        StreamLoudness.play(null, 1, 0, levelling = true)
        val (db, peak) = figure("addon:joined")!!
        assertEquals(-6.0, db, 0.15)
        assertNull(peak)
    }

    // In a gapless run the next song reaches the sink before it's heard and named: it used to
    // be counted as the end of the song before.
    @Test fun theNextSongTakenAheadIsCountedAsItsOwn() {
        StreamLoudness.play("addon:before", 1, 40_000)
        play(first, tone(-20.0, 40))
        // The next song, far louder, its first second taken ahead.
        val next = first + 40_000_000L
        play(next, tone(-6.0, 1))
        StreamLoudness.play("addon:after", 2, 40_000)
        play(next, tone(-6.0, 39), fromUs = 1_000_000L)
        StreamLoudness.play(null, 2, 0)
        val (db, peak) = figure("addon:before")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
        // And the next keeps its start: all of it heard, its peak too.
        val (db2, peak2) = figure("addon:after")!!
        assertEquals(8.0, db2, 0.15)
        assertEquals(-6.0, peak2!!, 0.2)
    }

    @Test fun aStreamAfterAnUnmeasuredSongKeepsItsStart() {
        StreamLoudness.play(null, 1, 0, levelling = true)
        play(first, tone(-6.0, 10))
        val next = first + 10_000_000L
        play(next, tone(-20.0, 1))
        StreamLoudness.play("addon:after-youtube", 2, 40_000)
        play(next, tone(-20.0, 39), fromUs = 1_000_000L)
        StreamLoudness.play(null, 2, 0)
        val (db, peak) = figure("addon:after-youtube")!!
        assertEquals(-6.0, db, 0.15)
        assertNotNull(peak)
    }

    // A play named again without moving (a figure landed, levelling switched) stays on its own
    // stream: it used to take the next song's start, already in, and drop that song's audio.
    @Test fun aPlayNamedAgainKeepsToItsOwnStream() {
        StreamLoudness.play(null, 1, 0, levelling = true)
        play(first, tone(-20.0, 39))
        val next = first + 40_000_000L
        play(next, tone(-6.0, 1))
        // The song playing named as a stream to measure, its last moment still to be heard.
        StreamLoudness.play("addon:own", 1, 40_000)
        StreamLoudness.play("addon:next", 2, 40_000)
        play(next, tone(-6.0, 39), fromUs = 1_000_000L)
        StreamLoudness.play(null, 2, 0)
        val (db, peak) = figure("addon:next")!!
        assertEquals(8.0, db, 0.15)
        assertEquals(-6.0, peak!!, 0.2)
    }

    // Levelling turned on partway through a song, with nothing copied while it was off: the song
    // playing is measured, not a stream from songs before.
    @Test fun levellingTurnedOnMeasuresTheSongPlaying() {
        // On for the song before, which had its start copied; off for this one.
        StreamLoudness.play(null, 1, 0, levelling = true)
        play(first, tone(-6.0, 1))
        StreamLoudness.play(null, 2, 0, levelling = false)
        val second = first + 100_000_000L
        play(second, tone(-6.0, 1))
        StreamLoudness.play("addon:turned-on", 2, 60_000, levelling = true)
        play(second, tone(-20.0, 40), fromUs = 10_000_000L)
        StreamLoudness.play(null, 2, 0)
        val (db, peak) = figure("addon:turned-on")!!
        assertEquals(-6.0, db, 0.15)
        assertNull(peak)
    }

    @Test fun withLevellingOffNothingIsCopiedAhead() {
        StreamLoudness.play(null, 1, 0, levelling = false)
        play(first, tone(-6.0, 1))
        val next = first + 10_000_000L
        play(next, tone(-20.0, 2))
        // Levelling turned on as the stream starts: its first 2 s weren't taken, so no peak.
        StreamLoudness.play("addon:levelling-off", 2, 40_000)
        play(next, tone(-20.0, 38), fromUs = 2_000_000L)
        StreamLoudness.play(null, 2, 0)
        assertNull(figure("addon:levelling-off")!!.second)
    }

    // A song taken ahead, then not the one moved to, with no flush between: the stream that
    // comes next is the song's own.
    @Test fun aSongNamedBeforeItsAudioCameIsMeasuredFromItsOwn() {
        StreamLoudness.play(null, 1, 0, levelling = true)
        play(first, tone(-20.0, 1))
        play(first + 100_000_000L, tone(-1.0, 2))
        StreamLoudness.play("addon:late", 2, 40_000)
        play(first + 200_000_000L, tone(-20.0, 40))
        StreamLoudness.play(null, 2, 0)
        val (db, peak) = figure("addon:late")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    // Skipped to: the song skipped from goes on reaching the sink until it's flushed.
    @Test fun whatCameBeforeTheSkipsFlushIsNotTheNewSong() {
        StreamLoudness.play("addon:from", 1, 200_000)
        play(first, tone(-20.0, 10))
        StreamLoudness.play("addon:skipped-to", 2, 40_000)
        // The song skipped from, far louder, still coming.
        play(first, tone(-1.0, 1), fromUs = 10_000_000L)
        StreamLoudness.flushed()
        // Media3 starts the song sought to at the same offset again.
        play(first, tone(-20.0, 40))
        StreamLoudness.play(null, 2, 0)
        val (db, peak) = figure("addon:skipped-to")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    @Test fun aSkipPastTheSongTakenAheadMeasuresTheSongSkippedTo() {
        StreamLoudness.play("addon:playing", 1, 200_000)
        play(first, tone(-20.0, 10))
        // The next song's start, taken ahead, then a skip to another one.
        play(first + 200_000_000L, tone(-1.0, 1))
        StreamLoudness.play("addon:chosen", 2, 40_000)
        StreamLoudness.flushed()
        play(first, tone(-20.0, 40))
        StreamLoudness.play(null, 2, 0)
        val (db, peak) = figure("addon:chosen")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    // Repeat one: the same song again, as a new play. The first play's figure is ready for the
    // second, which used to be read before it was kept.
    @Test fun repeatingASongKeepsTheFirstPlayAndSaysSo() {
        val before = StreamLoudness.revision.value
        StreamLoudness.play("addon:repeat", 1, 40_000)
        play(first, tone(-20.0, 40))
        play(first + 40_000_000L, tone(-20.0, 1))
        StreamLoudness.play("addon:repeat", 2, 40_000)
        assertNotNull(figure("addon:repeat")!!.second)
        assertTrue(StreamLoudness.revision.value > before)
    }

    @Test fun theNextSongInAnotherFormatEndsNothingEarly() {
        StreamLoudness.play("addon:gapless", 1, 40_000)
        play(first, tone(-20.0, 40))
        // The next song, at 48 kHz and far louder, taken ahead before the song changes.
        play(first + 40_000_000L, tone(-1.0, 1, rate = 48_000), rate = 48_000)
        StreamLoudness.play(null, 2, 0)
        val (db, peak) = figure("addon:gapless")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    @Test fun aFigureSavedWithoutAMethodIsNotTakenForTheCurrentOne() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val text = json.encodeToString(StreamLoudness.Measured.serializer(), StreamLoudness.Measured(-9.0, -0.5, 190.0, StreamLoudness.METHOD))
        assertEquals(StreamLoudness.METHOD, json.decodeFromString(StreamLoudness.Measured.serializer(), text).method)
        val old = json.decodeFromString(StreamLoudness.Measured.serializer(), """{"lufs":-9.0,"seconds":190.0}""")
        assertNull(StreamLoudness.keep(result(150.0, lufs = -12.0), 150_000, false, 200_000, StreamLoudness.Measured(-9.0, -0.5, 190.0, StreamLoudness.METHOD)))
        assertNotNull(StreamLoudness.keep(result(150.0, lufs = -12.0), 150_000, false, 200_000, old))
    }
}
