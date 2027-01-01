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
        // No play known until the sink is configured for one.
        StreamLoudness.resetSink()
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
        // Kept before the share heard was noted: a play as long takes its place.
        val old = StreamLoudness.Measured(-12.0, null, 160.0, StreamLoudness.METHOD)
        assertEquals(0.75, StreamLoudness.keep(result(150.0), 150_000, false, 200_000, old)!!.heard, 0.001)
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

    private var lastPeriod: String? = null
    private var lastOffset = Long.MIN_VALUE

    /**
     * [audio] of the play [period] whose song starts at [offset] on the player's clock, in
     * decoder-sized pieces of whole frames as the sink sees them, the first [fromUs] into its
     * song. A new period or offset is told to the sink first, as Media3 does at a new stream.
     */
    private fun play(period: String, offset: Long, audio: ByteBuffer, fromUs: Long = 0L, encoding: Int = C.ENCODING_PCM_16BIT, rate: Int = 44_100) {
        if (offset != lastOffset || period != lastPeriod) {
            StreamLoudness.streamOffset(offset)
            StreamLoudness.streamPeriod(period)
            lastOffset = offset; lastPeriod = period
        }
        val frameBytes = 2 * when (encoding) { C.ENCODING_PCM_8BIT -> 1; C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; else -> 4 }
        var frames = 0L
        while (audio.hasRemaining()) {
            val piece = audio.slice().apply { limit(minOf(remaining(), frameBytes * 4096)) }
            StreamLoudness.feed(piece, encoding, 2, rate, offset + fromUs + frames * 1_000_000L / rate)
            frames += piece.limit() / frameBytes
            audio.position(audio.position() + piece.limit())
        }
    }

    private fun flushed() {
        StreamLoudness.flushed()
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
            StreamLoudness.play(key, "whole-$n", 40_000)
            play("whole-$n", first + n, tone(-20.0, 40, encoding), encoding = encoding)
            StreamLoudness.play(null, "whole-$n", 0)
            val (db, peak) = figure(key)!!
            assertEquals("encoding $encoding", -20.0 + 14.0, db, 0.15)
            assertEquals(-20.0, peak!!, within)
        }
    }

    @Test fun aPlayNotHeardEnoughLeavesNoFigure() {
        StreamLoudness.play("addon:short", "p", 200_000)
        play("p", first, tone(-20.0, 35))
        StreamLoudness.play(null, "p", 0)
        assertNull(figure("addon:short"))
    }

    @Test fun aPartHeardAgainAfterASeekBackIsCountedOnce() {
        // 25 s, then back to the start and the same 25 s again: 25 s heard, too little to keep.
        StreamLoudness.play("addon:seek", "p", 40_000)
        play("p", first, tone(-20.0, 25))
        flushed()
        play("p", first, tone(-20.0, 25))
        StreamLoudness.play(null, "p", 0)
        assertNull(figure("addon:seek"))
        // Back to 10 s and on to the end: all 40 s heard once, kept with its peak.
        StreamLoudness.play("addon:seek2", "q", 40_000)
        play("q", first + 1, tone(-20.0, 25))
        flushed()
        play("q", first + 1, tone(-20.0, 30), fromUs = 10_000_000L)
        StreamLoudness.play(null, "q", 0)
        assertNotNull(figure("addon:seek2")!!.second)
    }

    @Test fun aSeekForwardKeepsLoudnessButNoPeak() {
        StreamLoudness.play("addon:seek-forward", "p", 40_000)
        play("p", first, tone(-20.0, 20))
        flushed()
        // 1.5 s skipped over: nearly all of it heard, but not every peak.
        play("p", first, tone(-20.0, 20), fromUs = 21_500_000L)
        StreamLoudness.play(null, "p", 0)
        assertNull(figure("addon:seek-forward")!!.second)
    }

    // A play joined partway (levelling turned on) used to keep a peak.
    @Test fun aPlayJoinedPartwayKeepsNoPeak() {
        StreamLoudness.play(null, "p", 0, levelling = true)
        play("p", first, tone(-20.0, 30))
        StreamLoudness.play("addon:joined", "p", 70_000)
        play("p", first, tone(-20.0, 40), fromUs = 30_000_000L)
        StreamLoudness.play(null, "p", 0)
        val (db, peak) = figure("addon:joined")!!
        assertEquals(-6.0, db, 0.15)
        assertNull(peak)
    }

    // Its rendition chosen a moment after it started: the start copied meanwhile is kept.
    @Test fun aPlayNamedWithItsStreamAMomentInKeepsItsStart() {
        StreamLoudness.play(null, "p", 0, levelling = true)
        play("p", first, tone(-20.0, 1))
        StreamLoudness.play("addon:chosen-late", "p", 40_000)
        play("p", first, tone(-20.0, 39), fromUs = 1_000_000L)
        StreamLoudness.play(null, "p", 0)
        assertEquals(-20.0, figure("addon:chosen-late")!!.second!!, 0.2)
    }

    // In a gapless run the next song reaches the sink before it's heard and named: it used to
    // be counted as the end of the song before.
    @Test fun theNextSongTakenAheadIsCountedAsItsOwn() {
        StreamLoudness.play("addon:before", "a", 40_000)
        play("a", first, tone(-20.0, 40))
        // The next song, far louder, its first second taken ahead.
        val next = first + 40_000_000L
        play("b", next, tone(-6.0, 1))
        StreamLoudness.play("addon:after", "b", 40_000)
        play("b", next, tone(-6.0, 39), fromUs = 1_000_000L)
        StreamLoudness.play(null, "b", 0)
        val (db, peak) = figure("addon:before")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
        // And the next keeps its start: all of it heard, its peak too.
        val (db2, peak2) = figure("addon:after")!!
        assertEquals(8.0, db2, 0.15)
        assertEquals(-6.0, peak2!!, 0.2)
    }

    @Test fun aStreamAfterAnUnmeasuredSongKeepsItsStart() {
        StreamLoudness.play(null, "a", 0, levelling = true)
        play("a", first, tone(-6.0, 10))
        val next = first + 10_000_000L
        play("b", next, tone(-20.0, 1))
        StreamLoudness.play("addon:after-youtube", "b", 40_000)
        play("b", next, tone(-20.0, 39), fromUs = 1_000_000L)
        StreamLoudness.play(null, "b", 0)
        val (db, peak) = figure("addon:after-youtube")!!
        assertEquals(-6.0, db, 0.15)
        assertNotNull(peak)
    }

    // A play named again without moving (a figure landed, levelling switched) stays on its own
    // audio: it used to take the next song's start, already in, and drop that song's audio.
    @Test fun aPlayNamedAgainKeepsToItsOwnAudio() {
        StreamLoudness.play(null, "a", 0, levelling = true)
        play("a", first, tone(-20.0, 39))
        val next = first + 40_000_000L
        play("b", next, tone(-6.0, 1))
        // The song playing named as a stream to measure, its last moment still to be heard.
        StreamLoudness.play("addon:own", "a", 40_000)
        StreamLoudness.play("addon:next", "b", 40_000)
        play("b", next, tone(-6.0, 39), fromUs = 1_000_000L)
        StreamLoudness.play(null, "b", 0)
        val (db, peak) = figure("addon:next")!!
        assertEquals(8.0, db, 0.15)
        assertEquals(-6.0, peak!!, 0.2)
    }

    // Levelling turned on partway through a song, with nothing copied while it was off: the song
    // playing is measured, not a stream from songs before.
    @Test fun levellingTurnedOnMeasuresTheSongPlaying() {
        StreamLoudness.play(null, "a", 0, levelling = true)
        play("a", first, tone(-6.0, 1))
        StreamLoudness.play(null, "b", 0, levelling = false)
        val second = first + 100_000_000L
        play("b", second, tone(-6.0, 1))
        StreamLoudness.play("addon:turned-on", "b", 60_000, levelling = true)
        play("b", second, tone(-20.0, 40), fromUs = 10_000_000L)
        StreamLoudness.play(null, "b", 0)
        val (db, peak) = figure("addon:turned-on")!!
        assertEquals(-6.0, db, 0.15)
        assertNull(peak)
    }

    // The next song announced just before a skip elsewhere: every song after it used to be taken
    // for the one before, and none was measured again.
    @Test fun aSkipJustAfterTheNextSongIsAnnouncedLosesNoSong() {
        StreamLoudness.play("addon:left", "a", 40_000)
        play("a", first, tone(-6.0, 5))
        StreamLoudness.streamPeriod("b")
        flushed()
        for ((n, period) in listOf("c", "d").withIndex()) {
            StreamLoudness.play("addon:skipped-to-$period", period, 40_000)
            play(period, first + (n + 1) * 100_000_000L, tone(-20.0, 40))
            StreamLoudness.play(null, period, 0)
            assertEquals(period, -6.0, figure("addon:skipped-to-$period")!!.first, 0.15)
        }
    }

    // Started right at its end, a song's last moments come labelled with the next one.
    @Test fun theLastMomentsOfASongLabelledWithTheNextAreNotPartOfIt() {
        StreamLoudness.play(null, "a", 0, levelling = true)
        play("b", first, tone(-3.0, 1), fromUs = 239_000_000L)
        StreamLoudness.play("addon:next-song", "b", 40_000)
        play("b", first + 240_000_000L, tone(-20.0, 40))
        StreamLoudness.play(null, "b", 0)
        val (db, peak) = figure("addon:next-song")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    // Two stretches either side of a seek, joined: the jump between them isn't a peak of the song.
    @Test fun aSeamBetweenStretchesIsNotAPeak() {
        fun level(v: Float, frames: Int) = FloatArray(frames * 2) { v }
        val joined = LoudnessMeter(2, 44_100)
        joined.feed(level(0.9f, 44_100)); joined.feed(level(-0.9f, 44_100))
        val broken = LoudnessMeter(2, 44_100)
        broken.feed(level(0.9f, 44_100)); broken.breakHere(); broken.feed(level(-0.9f, 44_100))
        val start = LoudnessMeter(2, 44_100).apply { feed(level(0.9f, 44_100)) }
        assertTrue(joined.result()!!.truePeakDb > start.result()!!.truePeakDb + 0.5)
        assertEquals(start.result()!!.truePeakDb, broken.result()!!.truePeakDb, 0.01)
    }

    /** [audio] in buffers of 1024 frames, the [n]th stamped [offUs] from where it is. */
    private fun feedStamped(audio: java.nio.ByteBuffer, offUs: (n: Int) -> Long) {
        var frame = 0L
        var n = 0
        while (audio.hasRemaining()) {
            val piece = audio.slice().order(audio.order()).apply { limit(minOf(remaining(), 4 * 1024)) }
            val frames = piece.limit() / 4
            StreamLoudness.feed(piece, C.ENCODING_PCM_16BIT, 2, 44_100, first + frame * 1_000_000L / 44_100 + offUs(n++))
            frame += frames
            audio.position(audio.position() + frames * 4)
        }
    }

    // A decoder whose stamps wander a couple of milliseconds either way: still one song, heard whole.
    @Test fun wanderingStampsStillLeaveAFigure() {
        StreamLoudness.play("addon:wander", "p", 40_000)
        StreamLoudness.streamOffset(first); StreamLoudness.streamPeriod("p")
        feedStamped(tone(-20.0, 40)) { if (it % 2 == 0) 2_000L else -2_000L }
        // Some of it heard again: nothing new.
        feedStamped(tone(-20.0, 10)) { if (it % 2 == 0) -2_000L else 2_000L }
        StreamLoudness.play(null, "p", 0)
        lastPeriod = null
        val (lufs, peak) = figure("addon:wander")!!
        assertEquals(-6.0, lufs, 0.3)
        assertEquals("no jump was taken for a peak", -20.0, peak!!, 0.2)
    }

    // Durations rounded to the millisecond, always the same way: the stamps are the song's clock.
    @Test fun stampsOffTheSameWayEachTimeStillLeaveAFigure() {
        for ((name, stepUs) in listOf("stamped-short" to -220L, "stamped-long" to 2_000L)) {
            val buffers = 40 * 44_100 / 1024
            StreamLoudness.play("addon:$name", name, 40_000 + buffers * stepUs / 1000)
            StreamLoudness.streamOffset(first); StreamLoudness.streamPeriod(name)
            feedStamped(tone(-20.0, 40)) { it * stepUs }
            StreamLoudness.play(null, name, 0)
            lastPeriod = null
            val (lufs, peak) = figure("addon:$name")!!
            assertEquals(name, -6.0, lufs, 0.3)
            assertEquals(name, -20.0, peak!!, 0.2)
        }
    }

    // Back a little and on past where it had got to: the join is no peak.
    @Test fun playingOnPastAPartHeardAgainIsNoPeak() {
        fun part(from: Int, to: Int): java.nio.ByteBuffer {
            val all = tone(-20.0, 40)
            return all.apply { position(from * 4); limit(to * 4) }.slice().order(all.order())
        }
        // The second time each buffer starts elsewhere in the song, and is stamped a little early.
        val back = 20 * 44_100 + 333
        for (earlyUs in 3_000L..3_900L step 100) {
            StreamLoudness.play("addon:back-$earlyUs", "back-$earlyUs", 40_000)
            StreamLoudness.streamOffset(first); StreamLoudness.streamPeriod("back-$earlyUs")
            feedStamped(part(0, 30 * 44_100)) { 0L }
            feedStamped(part(back, 40 * 44_100)) { back * 1_000_000L / 44_100 - earlyUs }
            StreamLoudness.play(null, "back-$earlyUs", 0)
            lastPeriod = null
            assertEquals("$earlyUs us early", -20.0, figure("addon:back-$earlyUs")!!.second!!, 0.02)
        }
    }

    @Test fun aPlayWellUnderWayCanStillLeaveAFigure() {
        StreamLoudness.play("addon:under-way", "p", 60_000)
        play("p", first, tone(-20.0, 40))
        StreamLoudness.awaitIdle()
        // Two thirds in: too late to start measuring, not to finish.
        assertFalse(StreamLoudness.canKeep(60_000, fromMs = 40_000))
        assertTrue(StreamLoudness.mayKeep(60_000, 40_000))
        StreamLoudness.play("addon:joined-late", "q", 60_000)
        StreamLoudness.awaitIdle()
        assertFalse(StreamLoudness.mayKeep(60_000, 40_000))
    }

    @Test fun aFigureFromHalfASongIsThinUntilABlendedPlayHasGivenAllItCan() {
        fun heard(period: String, seconds: Int) {
            StreamLoudness.play("addon:blended", period, 60_000)
            play(period, first, tone(-20.0, seconds), fromUs = 6_000_000L)
            StreamLoudness.play(null, period, 0)
            StreamLoudness.awaitIdle()
        }
        assertTrue(StreamLoudness.thin("addon:blended", 60_000, 6_000))
        heard("one", 32)
        assertTrue(StreamLoudness.thin("addon:blended", 60_000, 6_000))
        // However long the blend: half a short song is never most of it.
        assertTrue(StreamLoudness.thin("addon:blended", 60_000, 20_000))
        assertFalse(StreamLoudness.fromMost("addon:blended"))
        heard("two", 47)
        assertFalse(StreamLoudness.thin("addon:blended", 60_000, 6_000))
        assertTrue(StreamLoudness.fromMost("addon:blended"))
    }

    // The service closes and the process may go with it: the figure is on disk by then.
    @Test fun closingWritesTheFigureOfTheSongPlaying() {
        val dir = java.nio.file.Files.createTempDirectory("loudness").toFile()
        val file = StreamLoudness::class.java.getDeclaredField("file").apply { isAccessible = true }
        val before = file.get(StreamLoudness)
        val saved = java.io.File(dir, "stream_loudness.json")
        file.set(StreamLoudness, saved)
        try {
            StreamLoudness.play("addon:closing", "p", 40_000)
            play("p", first, tone(-20.0, 40))
            StreamLoudness.awaitIdle()
            StreamLoudness.stop()
            assertTrue(saved.readText().contains("addon:closing"))
        } finally {
            file.set(StreamLoudness, before)
            dir.deleteRecursively()
        }
    }

    @Test fun withLevellingOffNothingIsCopiedAhead() {
        StreamLoudness.play(null, "a", 0, levelling = false)
        play("a", first, tone(-6.0, 1))
        val next = first + 10_000_000L
        play("b", next, tone(-20.0, 2))
        // Levelling turned on as the stream starts: its first 2 s weren't taken, so no peak.
        StreamLoudness.play("addon:levelling-off", "b", 40_000)
        play("b", next, tone(-20.0, 38), fromUs = 2_000_000L)
        StreamLoudness.play(null, "b", 0)
        assertNull(figure("addon:levelling-off")!!.second)
    }

    // Skipped to: the song skipped from goes on reaching the sink until it's flushed, and Media3
    // starts the song sought to at the same offset again.
    @Test fun whatCameBeforeTheSkipsFlushIsNotTheNewSong() {
        StreamLoudness.play("addon:from", "a", 200_000)
        play("a", first, tone(-20.0, 10))
        StreamLoudness.play("addon:skipped-to", "c", 40_000)
        play("a", first, tone(-1.0, 1), fromUs = 10_000_000L)
        flushed()
        play("c", first, tone(-20.0, 40))
        StreamLoudness.play(null, "c", 0)
        val (db, peak) = figure("addon:skipped-to")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    // The same skip, with the flush and the new song's audio heard of before the song is named:
    // it used to be counted as the song skipped from, at the same offset.
    @Test fun aSkipsNewAudioHeardOfFirstIsStillTheNewSongs() {
        StreamLoudness.play("addon:left", "a", 200_000)
        play("a", first, tone(-1.0, 10))
        flushed()
        play("c", first, tone(-20.0, 2))
        StreamLoudness.play("addon:arrived", "c", 40_000)
        play("c", first, tone(-20.0, 38), fromUs = 2_000_000L)
        StreamLoudness.play(null, "c", 0)
        val (db, peak) = figure("addon:arrived")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
        assertNull(figure("addon:left"))
    }

    @Test fun aSkipPastTheSongTakenAheadMeasuresTheSongSkippedTo() {
        StreamLoudness.play("addon:playing", "a", 200_000)
        play("a", first, tone(-20.0, 10))
        // The next song's start, taken ahead, then a skip to another one.
        play("b", first + 200_000_000L, tone(-1.0, 1))
        StreamLoudness.play("addon:chosen", "c", 40_000)
        flushed()
        play("c", first, tone(-20.0, 40))
        StreamLoudness.play(null, "c", 0)
        val (db, peak) = figure("addon:chosen")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    // Repeat one: the same song again, as a new play. The first play's figure is ready for the
    // second, which used to be read before it was kept.
    @Test fun repeatingASongKeepsTheFirstPlayAndSaysSo() {
        val before = StreamLoudness.revision.value
        StreamLoudness.play("addon:repeat", "once", 40_000)
        play("once", first, tone(-20.0, 40))
        play("again", first + 40_000_000L, tone(-20.0, 1))
        StreamLoudness.play("addon:repeat", "again", 40_000)
        assertNotNull(figure("addon:repeat")!!.second)
        assertTrue(StreamLoudness.revision.value > before)
    }

    // Prepared again after an error: the same play goes on at another offset.
    @Test fun aPlayPreparedAgainGoesOnWhereItWas() {
        StreamLoudness.play("addon:recovered", "p", 40_000)
        play("p", first + 300_000_000L, tone(-20.0, 20))
        flushed()
        play("p", first, tone(-20.0, 20), fromUs = 20_000_000L)
        StreamLoudness.play(null, "p", 0)
        assertEquals(-20.0, figure("addon:recovered")!!.second!!, 0.2)
    }

    // FFmpeg's renderer doesn't configure the sink again at a gapless change: the next song's
    // audio, its period unknown, isn't counted as the song before, nor kept for the next.
    @Test fun aNewStreamWhosePlayIsntSaidIsntMeasured() {
        StreamLoudness.play("addon:ffmpeg-a", "a", 40_000)
        play("a", first, tone(-20.0, 40))
        StreamLoudness.streamOffset(first + 40_000_000L)
        StreamLoudness.feed(tone(-1.0, 35), C.ENCODING_PCM_16BIT, 2, 44_100, first + 40_000_000L)
        StreamLoudness.play("addon:ffmpeg-b", "b", 40_000)
        StreamLoudness.play(null, "b", 0)
        assertEquals(-20.0, figure("addon:ffmpeg-a")!!.second!!, 0.2)
        assertNull(figure("addon:ffmpeg-b"))
    }

    // Media3 labels a configuration with the stream it's reading: one partway through a song,
    // after the next is read, would name the rest of the song as the next one.
    @Test fun aConfigurationPartwayThroughAStreamDoesntNameTheRestOfIt() {
        StreamLoudness.play("addon:configured", "a", 40_500)
        play("a", first, tone(-20.0, 40))
        assertTrue(StreamLoudness.hearing("a"))
        // Its output format changes in its last second, with the next song already read.
        StreamLoudness.streamPeriod("b")
        assertFalse(StreamLoudness.hearing("b"))
        StreamLoudness.feed(tone(-1.0, 1), C.ENCODING_PCM_16BIT, 2, 44_100, first + 40_000_000L)
        StreamLoudness.play("addon:configured-next", "b", 40_000)
        // The song kept what it had (its last second missed, within the gap allowed); the next
        // song got none of it.
        assertEquals(-20.0, figure("addon:configured")!!.second!!, 0.2)
        assertNull(figure("addon:configured-next"))
    }

    // Media3 may configure for the next stream just before saying it has begun: none of the next
    // song's audio before then counts as the song before, and the next song is still named.
    @Test fun aConfigurationJustBeforeItsStreamNamesTheNextPlay() {
        StreamLoudness.play("addon:early-a", "a", 40_000)
        play("a", first, tone(-20.0, 40))
        StreamLoudness.streamPeriod("b")
        // The next song's first buffer, still under the song before's offset.
        StreamLoudness.feed(tone(-1.0, 1), C.ENCODING_PCM_16BIT, 2, 44_100, first + 40_000_000L)
        StreamLoudness.streamOffset(first + 40_000_000L)
        assertTrue(StreamLoudness.hearing("b"))
        StreamLoudness.play("addon:early-b", "b", 40_000)
        StreamLoudness.feed(tone(-20.0, 40), C.ENCODING_PCM_16BIT, 2, 44_100, first + 40_000_000L)
        StreamLoudness.play(null, "b", 0)
        assertEquals(-20.0, figure("addon:early-a")!!.second!!, 0.2)
        assertEquals(-20.0, figure("addon:early-b")!!.second!!, 0.2)
    }

    @Test fun passedThroughPartwayIsNoOnesAndNotHeard() {
        StreamLoudness.play("addon:passthrough", "a", 40_000)
        play("a", first, tone(-20.0, 5))
        assertTrue(StreamLoudness.hearing("a"))
        StreamLoudness.streamPeriod(null)
        assertFalse(StreamLoudness.hearing("a"))
    }

    // Media3 hadn't yet said which play is under way: the one being measured goes on.
    @Test fun aMomentWithThePlayUnknownEndsNothing() {
        StreamLoudness.play("addon:unknown-moment", "p", 40_000)
        play("p", first, tone(-20.0, 20))
        StreamLoudness.play("addon:unknown-moment", null, 40_000)
        play("p", first, tone(-20.0, 20), fromUs = 20_000_000L)
        StreamLoudness.play("addon:unknown-moment", "p", 40_000)
        StreamLoudness.play(null, "p", 0)
        assertEquals(-20.0, figure("addon:unknown-moment")!!.second!!, 0.2)
    }

    @Test fun theNextSongInAnotherFormatEndsNothingEarly() {
        StreamLoudness.play("addon:gapless", "a", 40_000)
        play("a", first, tone(-20.0, 40))
        // The next song, at 48 kHz and far louder, taken ahead before the song changes.
        play("b", first + 40_000_000L, tone(-1.0, 1, rate = 48_000), rate = 48_000)
        StreamLoudness.play(null, "b", 0)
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
