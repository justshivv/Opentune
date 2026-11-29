package com.opentune.ui.player

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import com.opentune.data.lyrics.LyricLine
import com.opentune.data.lyrics.LyricWord
import com.opentune.data.lyrics.Lyrics
import com.opentune.data.lyrics.LrcParser
import com.opentune.data.settings.LyricsAnimation
import com.opentune.ui.LyricsState
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Frames of the synced lyrics with the clock driven by hand, for looking at: a word-timed
 * line part way through its sweep, a wrapped line, the list across a line change, a
 * line-timed line and an instrumental break. Written to build/screenshots/lyrics-smooth.
 * The lines are made up for the test.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class LyricsSmoothScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val dark = darkColorScheme(background = Color(0xFF101014), surface = Color(0xFF101014), onSurface = Color(0xFFF4F1EC))

    @Test fun wordSweepCloseUp() {
        val line = timed(1_000, "Paper ", "lanterns ", "drift ", "over ", "the ", "harbour")
        var now = 0L
        closeUp(line, 300.dp) { now }
        listOf(0, 25, 50, 75, 100).forEach { p ->
            now = line.startMs + (line.words.last().endMs - line.startMs) * p / 100
            settle()
            save("sweep-$p")
        }
    }

    @Test fun acrossAWordBoundary() {
        // "lanterns " ends and "drift " starts at 1955 ms: frames 40 ms apart either side.
        val line = timed(1_000, "Paper ", "lanterns ", "drift ", "over ", "the ", "harbour")
        var now = 0L
        closeUp(line, 300.dp) { now }
        val boundary = line.words[2].startMs
        (-3..3).forEach { k ->
            now = boundary + k * 40L
            settle()
            save("boundary-${k + 3}")
        }
    }

    @Test fun wrappedLineMidSweep() {
        val line = timed(1_000, "Every ", "window ", "on ", "the ", "street ", "is ", "humming ", "with ", "the ", "light")
        var now = 0L
        closeUp(line, 240.dp) { now }
        listOf(40, 55, 70).forEach { p ->
            now = line.startMs + (line.words.last().endMs - line.startMs) * p / 100
            settle()
            save("wrapped-$p")
        }
    }

    @Test fun lineTimedMidLine() {
        val text = "The kettle sings before the morning does"
        val line = LyricLine(1_000, 5_000, text, LrcParser.spreadWords(text, 1_000, 5_000), false)
        var now = 0L
        closeUp(line, 300.dp) { now }
        listOf(80, 250, 450, 1_500).forEach { t ->
            now = line.startMs - 150 + t
            settle()
            save("line-timed-$t")
        }
    }

    @Test fun listAcrossALineChange() {
        val lines = listOf(
            timed(1_000, "Paper ", "lanterns ", "drift ", "over ", "the ", "harbour"),
            timed(3_600, "Gulls ", "are ", "counting ", "every ", "boat"),
            timed(6_200, "Somebody ", "left ", "the ", "radio ", "on"),
            timed(8_800, "Humming ", "something ", "half ", "remembered"),
            timed(11_400, "And ", "the ", "tide ", "keeps ", "time"),
            timed(14_000, "Slow ", "and ", "silver ", "under ", "the ", "pier"),
            timed(16_600, "We ", "wait ", "for ", "the ", "ferry ", "lights"),
            timed(19_200, "Nobody ", "minds ", "the ", "weather"),
        )
        val now = list(lines)
        // Play into the third line, then across into the fourth.
        play(now, 7_400)
        save("list-0-before")
        val next = lines[3].startMs
        play(now, next - 300)
        save("list-1-leaving")
        play(now, next - 150)
        save("list-2-moving")
        play(now, next)
        save("list-3-arriving")
        play(now, next + 450)
        save("list-4-settled")
    }

    @Test fun instrumentalBreak() {
        val lines = listOf(
            timed(1_000, "Paper ", "lanterns ", "drift ", "over ", "the ", "harbour"),
            timed(14_000, "Gulls ", "are ", "counting ", "every ", "boat"),
            timed(16_600, "Somebody ", "left ", "the ", "radio ", "on"),
        )
        val now = list(lines)
        val gapStart = lines[0].words.last().endMs
        val gap = lines[1].startMs - gapStart
        listOf(15, 50, 85).forEach { p ->
            play(now, gapStart + gap * p / 100)
            save("gap-$p")
        }
    }

    /** One active line on its own, [width] wide, at the clock [now] gives. */
    private fun closeUp(line: LyricLine, width: androidx.compose.ui.unit.Dp, now: () -> Long) {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = dark) {
                Box(Modifier.fillMaxSize().background(dark.background).padding(24.dp)) {
                    Box(Modifier.width(width)) {
                        LyricLineView(line, 0, true, LyricsAnimation.FLUID, false, now, {})
                    }
                }
            }
        }
        settle()
    }

    /** The whole synced page, its playhead moved by [play]. */
    private fun list(lines: List<LyricLine>): LongArray {
        val now = longArrayOf(0L)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            MaterialTheme(colorScheme = dark) {
                Box(Modifier.fillMaxSize().background(dark.background).padding(horizontal = 24.dp)) {
                    LyricsView(
                        LyricsState.Found(Lyrics.Synced(lines, "Test")),
                        position = { now[0] },
                        onSeek = {},
                        playing = { true },
                    )
                }
            }
        }
        settle()
        return now
    }

    /** Plays from where [now] is to [to], a frame at a time, the playhead moving with the frames. */
    private fun play(now: LongArray, to: Long) {
        if (to - now[0] > 2_000) {
            // A long way: jump most of it, then play the last part so everything is in motion as it would be.
            now[0] = to - 1_500
            repeat(4) { compose.mainClock.advanceTimeBy(16) }
        }
        while (now[0] < to) {
            now[0] = minOf(to, now[0] + 16)
            compose.mainClock.advanceTimeBy(16)
        }
    }

    private fun settle() = repeat(3) { compose.mainClock.advanceTimeBy(16) }

    private fun timed(start: Long, vararg words: String): LyricLine {
        var t = start
        val timed = words.map { w ->
            val ms = 120L + w.trim().length * 55L
            LyricWord(w, t, t + ms).also { t += ms }
        }
        return LyricLine(start, t + 200, words.joinToString(""), timed, true)
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val dir = System.getProperty("lyrics.shots") ?: "build/screenshots/lyrics-smooth"
        val file = File("$dir/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
