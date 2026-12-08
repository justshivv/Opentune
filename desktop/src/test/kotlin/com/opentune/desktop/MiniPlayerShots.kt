package com.opentune.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import java.io.File
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Pictures of the mini player, both shapes, playing and paused, light and dark, a long title,
 * with the extras up and not, drawn offscreen over a stand-in desktop. Off unless asked for:
 * ./gradlew :desktop:test --tests '*MiniPlayerShots*' -Dopentune.shots=/some/folder
 */
class MiniPlayerShots {
    private val folder = System.getProperty("opentune.shots")?.takeIf { it.isNotBlank() }?.let(::File)

    private fun shoot(name: String, widthDp: Float, heightDp: Float, waitMs: Long = 3_500, content: @Composable () -> Unit) {
        val density = 2f
        val scene = ImageComposeScene((widthDp * density).toInt(), (heightDp * density).toInt(), Density(density)) { content() }
        val start = System.nanoTime()
        var at = 0L
        while (at < waitMs) {
            scene.render(System.nanoTime() - start)
            Thread.sleep(50)
            at = (System.nanoTime() - start) / 1_000_000
        }
        val image = scene.render(System.nanoTime() - start)
        folder!!.mkdirs()
        File(folder, "$name.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
    }

    /** The mini player's window as it would sit on a desktop: the window's own size, over a wallpaper. */
    private fun window(name: String, info: MiniInfo, mode: MiniMode, hover: Boolean, seeThrough: Boolean = true, pinned: Boolean = true) {
        val margin = if (seeThrough) 10f else 0f
        val (w, h) = MiniLayout.window(MiniState(mode = mode), margin)
        val pad = 28f
        shoot(name, w + 2 * pad, h + 2 * pad) {
            Box(Modifier.fillMaxSize().background(WALLPAPER)) {
                DesktopTheme(artworkSeed = rememberArtworkSeed(info.song?.thumbnailUrl)) {
                    Box(Modifier.align(Alignment.Center).size(w.dp, h.dp).padding(margin.dp)) {
                        MiniPlayer(info, mode, pinned, MiniActions(), seeThrough = seeThrough, hover = hover)
                    }
                }
            }
        }
    }

    @Test fun mini() {
        assumeTrue(folder != null)
        AppSettings.init(appContext)
        shotVault()
        val song = Song("JGwWNGJdvx8", "Shape of You", "Ed Sheeran", "https://i.ytimg.com/vi/JGwWNGJdvx8/mqdefault.jpg", "4:23")
        val long = Song(
            "kJQP7kiw5Fk", "Despacito (Remix) featuring a very long list of guest artists and a subtitle", "Luis Fonsi, Daddy Yankee, Justin Bieber",
            "https://i.ytimg.com/vi/kJQP7kiw5Fk/mqdefault.jpg", "4:41",
        )
        val playing = MiniInfo(song, playing = true, liked = true, volume = 0.8, positionMs = 82_000, durationMs = 200_000)
        val paused = playing.copy(playing = false, liked = false, positionMs = 141_000)
        val longPlaying = MiniInfo(long, playing = true, volume = 0.3, positionMs = 30_000, durationMs = 281_000)
        try {
            for (theme in listOf(ThemeMode.DARK, ThemeMode.LIGHT)) {
                AppSettings.updateTheme { it.copy(mode = theme) }
                val t = theme.name.lowercase()
                window("mini-compact-$t-playing", playing, MiniMode.COMPACT, hover = false)
                window("mini-compact-$t-playing-hover", playing, MiniMode.COMPACT, hover = true)
                window("mini-compact-$t-paused", paused, MiniMode.COMPACT, hover = false)
                window("mini-compact-$t-paused-hover-unpinned", paused, MiniMode.COMPACT, hover = true, pinned = false)
                window("mini-compact-$t-long", longPlaying, MiniMode.COMPACT, hover = false)
                window("mini-compact-$t-long-hover", longPlaying, MiniMode.COMPACT, hover = true)
                window("mini-artwork-$t-playing", playing, MiniMode.ARTWORK, hover = false)
                window("mini-artwork-$t-playing-hover", playing, MiniMode.ARTWORK, hover = true)
                window("mini-artwork-$t-paused-hover", paused, MiniMode.ARTWORK, hover = true)
                window("mini-artwork-$t-long-hover", longPlaying, MiniMode.ARTWORK, hover = true)
                // As on Windows without a see-through window: square, Windows 11 rounds its corners.
                window("mini-compact-$t-opaque-hover", playing, MiniMode.COMPACT, hover = true, seeThrough = false)
                window("mini-compact-$t-nothing", MiniInfo(null), MiniMode.COMPACT, hover = false)
            }
        } finally {
            AppSettings.updateTheme { it.copy(mode = ThemeMode.DARK) }
        }
    }

    private companion object {
        /** A stand-in desktop wallpaper: a soft diagonal of blue into orange. */
        val WALLPAPER = Brush.linearGradient(listOf(Color(0xFF3A5BA0), Color(0xFF8E6BB8), Color(0xFFE59A6B)))
    }
}
