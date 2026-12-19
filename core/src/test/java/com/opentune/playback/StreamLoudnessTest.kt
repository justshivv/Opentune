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
import org.junit.Test

class StreamLoudnessTest {
    private fun result(seconds: Double, lufs: Double = -9.0, peak: Double = -0.5) = LoudnessMeter.Result(lufs, peak, seconds)

    @Test fun aSongHeardNearlyWholeKeepsLoudnessAndPeak() {
        val kept = StreamLoudness.keep(result(197.0), 200_000, null)
        assertEquals(-9.0, kept!!.lufs, 0.0)
        assertEquals(-0.5, kept.truePeakDb!!, 0.0)
    }

    @Test fun halfASongKeepsLoudnessOnly() {
        val kept = StreamLoudness.keep(result(120.0), 200_000, null)
        assertNotNull(kept)
        assertNull(kept!!.truePeakDb)
        // 90% heard (a crossfade's tail, a skipped chorus) isn't the whole song's peak either.
        assertNull(StreamLoudness.keep(result(180.0), 200_000, null)!!.truePeakDb)
    }

    @Test fun aStretchSkippedOverKeepsNoPeak() {
        assertNull(StreamLoudness.keep(result(199.0), 200_000, null, gapped = true)!!.truePeakDb)
    }

    @Test fun onlyASongLongEnoughCanLeaveAFigure() {
        assertTrue(StreamLoudness.canKeep(30_000))
        assertFalse(StreamLoudness.canKeep(25_000))
        assertFalse(StreamLoudness.canKeep(0))
    }

    @Test fun tooLittleOrAnUnknownLengthKeepsNothing() {
        assertNull(StreamLoudness.keep(result(90.0), 200_000, null))
        assertNull(StreamLoudness.keep(result(20.0), 21_000, null))
        assertNull(StreamLoudness.keep(result(190.0), 0, null))
    }

    @Test fun aThinnerHearingNeverReplacesAFullerOne() {
        val whole = StreamLoudness.Measured(-9.0, -0.5, 197.0, StreamLoudness.METHOD)
        assertNull(StreamLoudness.keep(result(150.0, lufs = -12.0), 200_000, whole))
        val part = StreamLoudness.Measured(-9.0, null, 120.0, StreamLoudness.METHOD)
        assertNull(StreamLoudness.keep(result(110.0, lufs = -12.0), 200_000, part))
        assertEquals(150.0, StreamLoudness.keep(result(150.0, lufs = -12.0), 200_000, part)!!.seconds, 0.0)
        assertNotNull(StreamLoudness.keep(result(198.0, lufs = -12.0), 200_000, whole))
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
    private fun tone(db: Double, seconds: Int, encoding: Int, rate: Int = 44_100): ByteBuffer {
        val amp = Math.pow(10.0, db / 20)
        val frames = rate * seconds
        val width = when (encoding) { C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; else -> 4 }
        val buf = ByteBuffer.allocate(frames * 2 * width).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until frames) {
            val v = amp * sin(2 * PI * 997 * i / rate)
            repeat(2) {
                when (encoding) {
                    C.ENCODING_PCM_16BIT -> buf.putShort((v * 32767).toInt().toShort())
                    C.ENCODING_PCM_24BIT -> { val x = (v * 8388607).toInt(); buf.put(x.toByte()); buf.put((x shr 8).toByte()); buf.put((x shr 16).toByte()) }
                    else -> buf.putFloat(v.toFloat())
                }
            }
        }
        buf.flip()
        return buf
    }

    @Test fun aWholePlayIsMeasuredAndFoundAgainInEveryEncoding() {
        for ((n, encoding) in listOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_FLOAT).withIndex()) {
            val key = "addon:test-$n"
            StreamLoudness.play(key, 40_000)
            val audio = tone(-20.0, 40, encoding)
            feedInPieces(audio, encoding, 2, 44_100, 0L)
            StreamLoudness.play(null, 0)
        StreamLoudness.awaitIdle()
            val (db, peak) = StreamLoudness.figureFor(key)!!
            assertEquals("encoding $encoding", -20.0 + 14.0, db, 0.15)
            assertEquals(-20.0, peak!!, 0.2)
        }
    }

    @Test fun aPlayNotHeardEnoughLeavesNoFigure() {
        StreamLoudness.play("addon:short", 200_000)
        StreamLoudness.feed(tone(-20.0, 35, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 0L)
        StreamLoudness.play(null, 0)
        StreamLoudness.awaitIdle()
        assertNull(StreamLoudness.figureFor("addon:short"))
    }

    /** [audio] in decoder-sized pieces of whole frames, as the sink sees them, the first heard at [startUs]. */
    private fun feedInPieces(audio: ByteBuffer, encoding: Int, channels: Int, rate: Int, startUs: Long) {
        val frameBytes = channels * when (encoding) { C.ENCODING_PCM_16BIT -> 2; C.ENCODING_PCM_24BIT -> 3; else -> 4 }
        var frames = 0L
        while (audio.hasRemaining()) {
            val piece = audio.slice().apply { limit(minOf(remaining(), frameBytes * 4096)) }
            StreamLoudness.feed(piece, encoding, channels, rate, startUs + frames * 1_000_000L / rate)
            frames += piece.limit() / frameBytes
            audio.position(audio.position() + piece.limit())
        }
    }

    @Test fun aPartHeardAgainAfterASeekBackIsCountedOnce() {
        // 25 s, then back to the start and the same 25 s again: 25 s heard, too little to keep.
        StreamLoudness.play("addon:seek", 40_000)
        feedInPieces(tone(-20.0, 25, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 0L)
        feedInPieces(tone(-20.0, 25, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 0L)
        StreamLoudness.play(null, 0)
        StreamLoudness.awaitIdle()
        assertNull(StreamLoudness.figureFor("addon:seek"))
        // Back to 10 s and on to the end: all 40 s heard once, kept with its peak.
        StreamLoudness.play("addon:seek2", 40_000)
        feedInPieces(tone(-20.0, 25, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 0L)
        feedInPieces(tone(-20.0, 30, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 10_000_000L)
        StreamLoudness.play(null, 0)
        StreamLoudness.awaitIdle()
        assertNotNull(StreamLoudness.figureFor("addon:seek2")!!.second)
    }

    @Test fun theNextSongInAnotherFormatEndsTheFigureWithoutLosingIt() {
        StreamLoudness.play("addon:gapless", 40_000)
        feedInPieces(tone(-20.0, 40, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 0L)
        // The next song, at 48 kHz and far louder, taken ahead before the song changes.
        feedInPieces(tone(-1.0, 1, C.ENCODING_PCM_16BIT, rate = 48_000), C.ENCODING_PCM_16BIT, 2, 48_000, 40_000_000L)
        StreamLoudness.play(null, 0)
        StreamLoudness.awaitIdle()
        val (db, peak) = StreamLoudness.figureFor("addon:gapless")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    // Skipped into: the last of the song before reached the new play before the sink was flushed.
    @Test fun whatCameBeforeAFlushAtTheStartIsDropped() {
        StreamLoudness.play("addon:skipped-into", 40_000)
        // The previous song's last buffer, far louder, stamped late in its own timeline.
        feedInPieces(tone(-1.0, 1, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 200_000_000L)
        StreamLoudness.flushed()
        feedInPieces(tone(-20.0, 40, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 0L)
        StreamLoudness.play(null, 0)
        StreamLoudness.awaitIdle()
        val (db, peak) = StreamLoudness.figureFor("addon:skipped-into")!!
        assertEquals(-6.0, db, 0.15)
        assertEquals(-20.0, peak!!, 0.2)
    }

    @Test fun aSeekForwardKeepsLoudnessButNoPeak() {
        StreamLoudness.play("addon:seek-forward", 40_000)
        feedInPieces(tone(-20.0, 20, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 0L)
        // 1.5 s skipped over: 40 s heard all the same, but not every peak.
        feedInPieces(tone(-20.0, 20, C.ENCODING_PCM_16BIT), C.ENCODING_PCM_16BIT, 2, 44_100, 21_500_000L)
        StreamLoudness.play(null, 0)
        StreamLoudness.awaitIdle()
        assertNull(StreamLoudness.figureFor("addon:seek-forward")!!.second)
    }

    @Test fun aFigureSavedWithoutAMethodIsNotTakenForTheCurrentOne() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val text = json.encodeToString(StreamLoudness.Measured.serializer(), StreamLoudness.Measured(-9.0, -0.5, 190.0, StreamLoudness.METHOD))
        assertEquals(StreamLoudness.METHOD, json.decodeFromString(StreamLoudness.Measured.serializer(), text).method)
        val old = json.decodeFromString(StreamLoudness.Measured.serializer(), """{"lufs":-9.0,"seconds":190.0}""")
        assertNull(StreamLoudness.keep(result(150.0, lufs = -12.0), 200_000, StreamLoudness.Measured(-9.0, -0.5, 190.0, StreamLoudness.METHOD)))
        assertNotNull(StreamLoudness.keep(result(150.0, lufs = -12.0), 200_000, old))
    }
}
