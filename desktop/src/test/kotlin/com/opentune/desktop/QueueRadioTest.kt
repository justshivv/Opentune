package com.opentune.desktop

import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import java.nio.ShortBuffer
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.bytedeco.ffmpeg.global.avcodec
import org.bytedeco.javacv.FFmpegFrameRecorder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The queue matches the song playing: a song from a shelf of loosely related songs gets its own
 * radio, a radio or autoplay still loading is never added to a queue started after it, and a
 * song's fallback keeps its place in the queue, shuffled or not.
 */
class QueueRadioTest {
    private val files = mutableMapOf<String, String>()

    @Before fun setUp() {
        AppSettings.init(appContext)
        Library.useFile(Files.createTempDirectory("queue").resolve("desktop.json").toFile())
        Player.sourceFor = { id -> files[id] }
        AppSettings.setAutoplay(true)
        CaptureDevice.install(paced = true)
    }

    @After fun tearDown() {
        Player.pause()
        Player.sourceFor = null
        Player.upNextFor = null
        Player.searchFor = null
        AudioBus.reset()
        AudioBus.deviceFactory = null
    }

    /** A song of a few seconds of a tone, as FLAC. */
    private fun song(id: String, title: String = "Song $id", artist: String = "Test"): Song {
        val file = Files.createTempFile(id, ".flac").toFile().apply { deleteOnExit() }
        FFmpegFrameRecorder(file, 2).apply {
            format = "flac"
            audioCodec = avcodec.AV_CODEC_ID_FLAC
            sampleRate = 48_000
            start()
            val n = 48_000 * 6
            val samples = ShortArray(n * 2)
            for (i in 0 until n) {
                val v = (sin(2 * PI * 440.0 * i / 48_000) * 8_000).toInt().toShort()
                samples[i * 2] = v
                samples[i * 2 + 1] = v
            }
            recordSamples(48_000, 2, ShortBuffer.wrap(samples))
            stop()
            release()
        }
        files[id] = file.absolutePath
        return Song(id, title, artist, null)
    }

    /** A song whose file is gone, so it can't play. */
    private fun missing(id: String, title: String, artist: String = "Test"): Song {
        files[id] = Files.createTempDirectory("gone").resolve("missing.flac").toString()
        return Song(id, title, artist, null)
    }

    private fun ids() = Player.queue.value.map { it.videoId }

    private fun waitFor(ms: Long, what: String, check: () -> Boolean) {
        val until = System.currentTimeMillis() + ms
        while (!check()) {
            if (System.currentTimeMillis() > until) throw AssertionError("never: $what (queue ${ids()}, at ${Player.index.value})")
            Thread.sleep(20)
        }
    }

    /** An up-next that waits for [gate] before answering. */
    private suspend fun held(gate: CountDownLatch, answer: List<Song>): List<Song> {
        withContext(Dispatchers.IO) { gate.await(10, TimeUnit.SECONDS) }
        return answer
    }

    @Test fun aSongFromAShelfOfLooselyRelatedSongsStartsItsOwnRadio() {
        val shelf = listOf(song("qp-a"), song("qp-b"), song("qp-c"))
        val radio = listOf(song("qp-b"), song("qp-r1"), song("qp-r2"))
        Player.upNextFor = { id -> if (id == "qp-b") radio else emptyList() }
        playFromShelf(shelf, 1, radio = true)
        waitFor(5_000, "the radio") { ids() == listOf("qp-b", "qp-r1", "qp-r2") }
        assertEquals(0, Player.index.value)
        assertEquals("qp-b", Player.current?.videoId)
    }

    @Test fun anAlbumOrPlaylistPlaysOnInItsOwnOrder() {
        val album = listOf(song("al-a"), song("al-b"), song("al-c"))
        Player.upNextFor = { listOf(song("al-r1")) }
        playFromShelf(album, 1, radio = false)
        Thread.sleep(300)
        assertEquals(listOf("al-a", "al-b", "al-c"), ids())
        assertEquals(1, Player.index.value)
    }

    @Test fun aRadioStillLoadingIsNotAddedToTheSongPlayedAfterIt() {
        val first = song("rr-a")
        val second = song("rr-b")
        val gate = CountDownLatch(1)
        Player.upNextFor = { id ->
            when (id) {
                "rr-a" -> held(gate, listOf(song("rr-a1"), song("rr-a2")))
                "rr-b" -> listOf(song("rr-b1"), song("rr-b2"))
                else -> emptyList()
            }
        }
        Player.startRadio(first)
        Player.startRadio(second)
        // The second song gets its own radio, though the first one's hasn't answered yet.
        waitFor(5_000, "the second song's radio") { ids() == listOf("rr-b", "rr-b1", "rr-b2") }
        gate.countDown()
        Thread.sleep(400)
        assertEquals(listOf("rr-b", "rr-b1", "rr-b2"), ids())
        assertEquals("rr-b", Player.current?.videoId)
    }

    @Test fun aRadioStillLoadingIsNotAddedToAnAlbumPlayedAfterIt() {
        val gate = CountDownLatch(1)
        Player.upNextFor = { held(gate, listOf(song("ra-r1"))) }
        val seed = song("ra-a")
        Player.startRadio(seed)
        // The same song, now in an album: still not the radio's queue.
        val album = listOf(song("ra-x"), seed, song("ra-y"))
        Player.playAll(album, 1)
        gate.countDown()
        Thread.sleep(400)
        assertEquals(listOf("ra-x", "ra-a", "ra-y"), ids())
        assertEquals(1, Player.index.value)
    }

    @Test fun autoplayStillLoadingDoesNotSkipTheSongPlayedAfterIt() {
        val gate = CountDownLatch(1)
        Player.upNextFor = { held(gate, listOf(song("ap-r1"), song("ap-r2"))) }
        Player.playAll(listOf(song("ap-a")), 0)
        // The queue runs out: autoplay asks for more.
        Player.skipNext()
        Player.playAll(listOf(song("ap-x"), song("ap-y")), 0)
        gate.countDown()
        Thread.sleep(400)
        // Before, the old song's up-next was added, and the second song of the new queue played.
        assertEquals(listOf("ap-x", "ap-y"), ids())
        assertEquals(0, Player.index.value)
    }

    @Test fun autoplayPlaysOnIntoItsUpNext() {
        Player.upNextFor = { listOf(song("an-r1"), song("an-r2")) }
        Player.playAll(listOf(song("an-a")), 0)
        Player.skipNext()
        waitFor(5_000, "the up-next playing") { Player.index.value == 1 }
        assertEquals(listOf("an-a", "an-r1", "an-r2"), ids())
        assertEquals("an-r1", Player.current?.videoId)
    }

    @Test fun aRadiosSongsAreAutoPlaysAndAListCarriesItsName() {
        Player.upNextFor = { listOf(song("rt-a"), song("rt-r1"), song("rt-r2")) }
        Player.startRadio(song("rt-a"))
        waitFor(5_000, "the radio") { ids().size == 3 }
        // The radio's songs are AutoPlay's: they teach the taste model most, and a skip can re-order them.
        assertEquals(listOf(QueueTier.CONTEXT, QueueTier.AUTOPLAY, QueueTier.AUTOPLAY), Player.queue.value.map { it.queueTier })
        Player.playAll(listOf(song("pl-a"), song("pl-b")), 0, source = "Road trip")
        assertEquals(listOf("Road trip", "Road trip"), Player.queue.value.map { it.queueSource })
    }

    @Test fun aRadioAddedWhileShuffledIsKeptWhenShuffleGoesOff() {
        val gate = CountDownLatch(1)
        Player.upNextFor = { held(gate, listOf(song("sh-r1"), song("sh-r2"))) }
        Player.startRadio(song("sh-a"))
        Player.toggleShuffle()
        gate.countDown()
        waitFor(5_000, "the radio") { Player.queue.value.size == 3 }
        Player.toggleShuffle()
        assertEquals(listOf("sh-a", "sh-r1", "sh-r2"), ids())
        assertEquals(0, Player.index.value)
    }

    @Test fun aFallbackWhileShuffledKeepsItsPlaceWhenShuffleGoesOff() {
        val alt = song("fb-alt", title = "Lost Song", artist = "Someone")
        val asked = CountDownLatch(1)
        val gate = CountDownLatch(1)
        Player.searchFor = {
            asked.countDown()
            withContext(Dispatchers.IO) { gate.await(10, TimeUnit.SECONDS) }
            listOf(alt)
        }
        Player.upNextFor = { emptyList() }
        val queue = listOf(song("fb-x"), missing("fb-gone", "Lost Song", "Someone"), song("fb-y"), song("fb-z"))
        Player.playAll(queue, 1)
        assertEquals(true, asked.await(10, TimeUnit.SECONDS))
        Player.toggleShuffle()
        gate.countDown()
        waitFor(5_000, "the fallback in the queue") { Player.current?.videoId == "fb-alt" }
        Player.toggleShuffle()
        // Before, the order before shuffling still had the old song, so the queue showed its first song as playing.
        assertEquals(listOf("fb-x", "fb-alt", "fb-y", "fb-z"), ids())
        assertEquals(1, Player.index.value)
        assertEquals("fb-alt", Player.current?.videoId)
    }
}
