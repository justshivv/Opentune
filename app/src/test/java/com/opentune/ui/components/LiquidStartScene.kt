package com.opentune.ui.components

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.model.Song
import kotlinx.coroutines.Dispatchers

/** Invented songs, each with a cover of its own, for Liquid song start's tests. */
internal object LiquidScene {
    val songs = listOf(
        Song("lantern", "Paper Lantern", "Mira Okafor", "https://covers.invalid/lantern.jpg", "3:12"),
        Song("harbour", "Tin Harbour", "The Quiet Engines", "https://covers.invalid/harbour.jpg", "4:05"),
        Song("orchard", "Orchard Lights", "Selva North", "https://covers.invalid/orchard.jpg", "2:58"),
        Song("glass", "Glasshouse Rain", "Juniper Vale", "https://covers.invalid/glass.jpg", "3:41"),
        Song("comet", "Slow Comet", "Ada Brightwater", "https://covers.invalid/comet.jpg", "5:02"),
    )

    private val palettes = mapOf(
        "lantern" to (0xFFE0457B.toInt() to 0xFFFFC857.toInt()),
        "harbour" to (0xFFD7261E.toInt() to 0xFF2B1B17.toInt()),
        "orchard" to (0xFF2BB673.toInt() to 0xFFF2F0C9.toInt()),
        "glass" to (0xFF3A7BD5.toInt() to 0xFFB8E1FF.toInt()),
        "comet" to (0xFF5B3FD6.toInt() to 0xFFFF8A5B.toInt()),
    )

    /** A cover with something in it a lens can visibly bend: a gradient, a ring, stripes and a dot. */
    private fun cover(colors: Pair<Int, Int>): Bitmap {
        val n = 320
        val b = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.shader = LinearGradient(0f, 0f, n.toFloat(), n.toFloat(), colors.first, colors.second, Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, n.toFloat(), n.toFloat(), p)
        p.shader = null
        p.color = 0x55FFFFFF
        for (i in 0 until 6) c.drawRect(0f, 30f + i * 48f, n.toFloat(), 42f + i * 48f, p)
        p.color = 0xFF111111.toInt()
        p.style = Paint.Style.STROKE
        p.strokeWidth = 18f
        c.drawCircle(n * 0.62f, n * 0.58f, n * 0.24f, p)
        p.style = Paint.Style.FILL
        p.color = 0xFFFFFFFF.toInt()
        c.drawCircle(n * 0.3f, n * 0.3f, n * 0.09f, p)
        return b
    }

    fun loadCovers(context: android.content.Context) {
        val builder = FakeImageLoaderEngine.Builder()
        palettes.forEach { (key, colors) ->
            val image = android.graphics.drawable.BitmapDrawable(context.resources, cover(colors)).asImage()
            builder.intercept({ it is String && it.contains(key) }, image)
        }
        builder.default(android.graphics.drawable.ColorDrawable(0xFF444444.toInt()).asImage())
        SingletonImageLoader.setUnsafe(
            ImageLoader.Builder(context).components { add(builder.build()) }.coroutineContext(Dispatchers.Unconfined).build(),
        )
    }

    /**
     * A page of songs (a shelf of two song cards over a list of rows), the mini player at the
     * foot and the player card over it all when [open], its cover in the square [ArtworkPane].
     */
    @Composable
    fun Screen(current: MutableState<Song>, open: MutableState<Boolean>) {
        MaterialTheme(darkColorScheme()) {
            Box(Modifier.fillMaxSize().background(Color(0xFF101218))) {
                Column(Modifier.fillMaxSize().padding(top = 36.dp)) {
                    Text("Recently added", color = Color.White, fontSize = 26.sp, modifier = Modifier.padding(start = 20.dp, bottom = 8.dp))
                    Row(Modifier.padding(horizontal = 10.dp)) {
                        songs.take(2).forEach { s ->
                            ItemCard(s.title, s.artist, s.thumbnailUrl, null, onClick = { current.value = s }, modifier = Modifier.testTag("card-${s.videoId}"), menu = CardMenu.ForSong(s))
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    songs.drop(1).forEach { s ->
                        SongListItem(s, onClick = { current.value = s }, modifier = Modifier.testTag(s.videoId), swipeToQueue = false)
                    }
                }
                com.opentune.ui.player.MiniPlayer(
                    current.value, isPlaying = true, isBuffering = false, hasNext = true, progress = { 0.35f },
                    onTogglePlay = {}, onNext = {}, onPrevious = {}, onClick = { open.value = true },
                    modifier = Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp, bottom = 28.dp).fillMaxWidth().height(64.dp),
                )
                PlayerSheet(
                    open = open.value,
                    onSettled = {},
                    face = {
                        com.opentune.ui.player.MiniPlayer(
                            current.value, isPlaying = true, isBuffering = false, hasNext = true, progress = { 0.35f },
                            onTogglePlay = {}, onNext = {}, onPrevious = {}, onClick = {}, modifier = Modifier.fillMaxSize(), replica = true,
                        )
                    },
                ) {
                    Box(Modifier.fillMaxSize().background(Color(0xFF8E1A16))) {
                        Column(Modifier.fillMaxSize().padding(top = 96.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            com.opentune.ui.player.ArtworkPane(
                                current.value, isPlaying = true, onSwipeNext = {}, onSwipePrevious = {},
                                modifier = Modifier.padding(horizontal = 28.dp),
                            )
                            Text(current.value.title, color = Color.White, fontSize = 24.sp, modifier = Modifier.padding(top = 28.dp))
                            Text(current.value.artist, color = Color.White.copy(alpha = 0.7f), fontSize = 16.sp)
                        }
                    }
                }
            }
        }
    }
}
