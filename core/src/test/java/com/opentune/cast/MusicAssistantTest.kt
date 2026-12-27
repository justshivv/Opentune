package com.opentune.cast

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.settings.AppSettings
import com.opentune.playback.MusicAssistantPlayer
import com.opentune.playback.PlaybackService
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class MusicAssistantTest {
    /** A pretend server: records each command and answers the reads from fixed JSON. */
    private class FakeMa(
        @Volatile var queues: String = QUEUES,
        private val players: String = PLAYERS,
        @Volatile var items: String = "[]",
    ) : MaApi {
        val calls: MutableList<String> = CopyOnWriteArrayList()
        val flow = MutableSharedFlow<MaEvent>(extraBufferCapacity = 64)
        var released = 0
        var fail: MaException? = null
        /** Turns down the commands it returns an error for. */
        var refuse: ((String) -> MaException?)? = null
        /** How long the commands it gives a time for take to answer. */
        var slow: ((String) -> Long)? = null
        override val events: SharedFlow<MaEvent> = flow
        private val linkFlow = MutableStateFlow(MaLink(MaLink.State.OPEN, 1))
        override val link: StateFlow<MaLink> = linkFlow

        /** The connection drops; [reconnect] brings it back. */
        fun drop() = linkFlow.update { it.copy(state = MaLink.State.LOST) }
        fun reconnect() = linkFlow.update { MaLink(MaLink.State.OPEN, it.count + 1) }
        /** Turned away on reconnecting. */
        fun turnAway() = linkFlow.update { it.copy(state = MaLink.State.REFUSED) }

        override suspend fun call(command: String, args: JSONObject): Any? {
            val line = "$command ${args.toString().replace("\\/", "/")}"
            calls += line
            slow?.invoke(line)?.takeIf { it > 0 }?.let { delay(it) }
            fail?.let { throw it }
            refuse?.invoke(line)?.let { throw it }
            return when (command) {
                "player_queues/all" -> JSONArray(queues)
                "player_queues/items" -> JSONArray(items)
                "players/all" -> JSONArray(players)
                else -> null
            }
        }
        override fun release() { released++ }

        /** An event as the server sends it, read the way [MaClient] reads one. */
        fun replay(raw: String) {
            val json = JSONObject(raw)
            flow.tryEmit(MaEvent(json.getString("event"), json.optString("object_id").ifBlank { null }, json.opt("data")))
        }

        fun sent(command: String) = calls.filter { it.startsWith("$command ") }
    }

    private fun media(id: String = "dQw4w9WgXcQ", backup: String? = null) =
        CastMedia(id, MusicAssistant.youTubeUri(id), "audio/mp4", "T", "A", null, null, 200_000, fallbackUrl = backup)

    /** Waits for [check], since commands and events are handled on other threads. */
    private fun waitUntil(ms: Long = 3_000, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline && !check()) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        ShadowLooper.idleMainLooper()
    }

    private fun kitchen(ma: FakeMa) = MusicAssistant("Kitchen", "media_player.kitchen", "media_player.kitchen", ma).also { runBlocking { it.attach() } }

    /** The phone's queue goes over in one hand-off: the first song alone, so it starts at once, then the rest in batches. */
    @Test fun handsOverTheQueueInOneGo() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val songs = (1..60).map { media("song%07d".format(it)) }
        runBlocking { kitchen.handOff(songs, 0) }
        val plays = ma.sent("player_queues/play_media").map { JSONObject(it.substringAfter(' ')) }
        assertEquals(listOf("replace", "add", "add", "add"), plays.map { it.getString("option") })
        assertEquals(listOf(1, 25, 25, 9), plays.map { it.getJSONArray("media").length() })
        assertEquals("ytmusic://track/song0000001", plays[0].getJSONArray("media").getString(0))
        assertEquals("ytmusic://track/song0000060", plays[3].getJSONArray("media").getString(8))
        // Started from the top: nothing to seek.
        Thread.sleep(200)
        assertTrue(ma.sent("player_queues/seek").isEmpty())
        // Music Assistant's own autoplay is left as the owner has it.
        assertTrue(ma.calls.none { it.startsWith("player_queues/dont_stop_the_music") })
    }

    @Test fun aSongFromThePhoneGoesWithItsDetails() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val url = "http://192.168.1.20:41234/s/a2c1e1862f4e.m4a"
        val song = CastMedia("song", url, "audio/mp4", "Night Swim", "Bonobo", "Fragments", "https://lh3.example/cover.jpg", 194_000)
        runBlocking { kitchen.handOff(listOf(song), 0) }
        val sent = JSONObject(ma.sent("player_queues/play_media").single().substringAfter(' '))
        val track = sent.getJSONArray("media").getJSONObject(0)
        assertEquals("Night Swim", track.getString("name"))
        assertEquals("track", track.getString("media_type"))
        assertEquals(url, track.getString("item_id"))
        assertEquals("builtin", track.getJSONArray("provider_mappings").getJSONObject(0).getString("provider_domain"))
        assertEquals("Bonobo", track.getJSONArray("artists").getJSONObject(0).getString("name"))
        assertEquals("Fragments", track.getJSONObject("album").getString("name"))
        assertEquals(194, track.getInt("duration"))
        assertEquals("https://lh3.example/cover.jpg", track.getJSONObject("metadata").getJSONArray("images").getJSONObject(0).getString("path"))
    }

    @Test fun aServerThatWontTakeDetailsGetsTheAddress() {
        val ma = FakeMa()
        ma.refuse = { line -> if (line.startsWith("player_queues/play_media") && "\"name\"" in line) MaException(3, "Invalid data") else null }
        val kitchen = kitchen(ma)
        val url = "http://192.168.1.20:41234/s/a2c1e1862f4e.m4a"
        val song = CastMedia("song", url, "audio/mp4", "Night Swim", "Bonobo", null, "https://lh3.example/cover.jpg", 194_000)
        runBlocking { kitchen.handOff(listOf(song, song.copy(id = "next")), 0) }
        val plays = ma.sent("player_queues/play_media")
        // Turned down once with its details, then the address alone, and from then on the address alone.
        assertEquals(3, plays.size)
        assertTrue("\"name\"" in plays[0])
        assertTrue(plays[1].endsWith(""""media":["$url"],"option":"replace"}"""))
        assertTrue(plays[2].endsWith(""""media":["$url"],"option":"add"}"""))
    }

    /** MA lists a YouTube Music provider that can't play the songs: they come through the phone instead. */
    @Test fun aFailingYouTubeMusicFallsBackToThePhone() {
        val ma = FakeMa()
        ma.refuse = { line -> if ("ytmusic://" in line) MaException(8, "There is nothing to play here.") else null }
        val kitchen = kitchen(ma)
        val songs = (1..3).map { media("song%07d".format(it), backup = "http://192.168.1.20:41234/s/backup$it.m4a").copy(title = "Song $it") }
        runBlocking { kitchen.handOff(songs, 0) }
        val plays = ma.sent("player_queues/play_media").map { JSONObject(it.substringAfter(' ')) }
        // YouTube Music tried for the first, then the phone's addresses for it and the rest.
        assertEquals(3, plays.size)
        assertEquals("ytmusic://track/song0000001", plays[0].getJSONArray("media").getString(0))
        assertEquals("http://192.168.1.20:41234/s/backup1.m4a", plays[1].getJSONArray("media").getJSONObject(0).getString("item_id"))
        assertEquals("Song 1", plays[1].getJSONArray("media").getJSONObject(0).getString("name"))
        assertEquals("add", plays[2].getString("option"))
        assertEquals(2, plays[2].getJSONArray("media").length())
        assertNull(runBlocking { kitchen.youTubeMusic() })
    }

    @Test fun followsTheQueue() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        ma.replay(queueEvent("media_player.kitchen", "playing", "new-item", "ytmusic--x7Qk://track/dQw4w9WgXcQ", 3.0, index = 2, shuffle = true, repeat = "all"))
        waitUntil { kitchen.queue.value.itemId == "new-item" && kitchen.status.value.state == RemoteState.PLAYING }
        val q = kitchen.queue.value
        assertEquals("playing", q.state)
        assertEquals(2, q.index)
        assertTrue(q.shuffle)
        assertEquals("all", q.repeat)
        assertTrue(q.positionNow() in 3_000L..4_000L)
        assertEquals(RemoteState.PLAYING, kitchen.status.value.state)
        // Another queue's events are none of its business.
        ma.replay(queueEvent("media_player.lounge", "paused", "x", "ytmusic://track/other", 1.0))
        ma.replay("""{"event":"queue_time_updated","object_id":"media_player.lounge","data":99}""")
        ma.replay("""{"event":"queue_time_updated","object_id":"media_player.kitchen","data":61.5}""")
        waitUntil { kitchen.queue.value.positionMs == 61_500L }
        assertEquals("new-item", kitchen.queue.value.itemId)
        assertEquals(61_500L, kitchen.queue.value.positionMs)
        // Stopped (an Echo Show stops rather than pauses): 0:00 reported, held where it was.
        ma.replay(queueEvent("media_player.kitchen", "idle", "new-item", "ytmusic://track/dQw4w9WgXcQ", 0.0))
        waitUntil { kitchen.queue.value.state == "idle" }
        assertTrue(kitchen.queue.value.positionMs in 61_500L..63_000L)
        ma.replay("""{"event":"player_updated","object_id":"media_player.kitchen","data":{"player_id":"media_player.kitchen","available":true,"volume_level":35}}""")
        waitUntil { kitchen.status.value.volume == 0.35f }
        assertEquals(0.35f, kitchen.status.value.volume!!, 0.001f)
    }

    @Test fun readsTheQueuesSongs() {
        val ma = FakeMa(items = ITEMS)
        val kitchen = kitchen(ma)
        val items = kitchen.items.value
        assertEquals(listOf("i1", "i2", "i3"), items.map { it.id })
        assertEquals("cccccccccc3", items[2].youTubeId)
        assertEquals("Third", items[2].title)
        assertEquals("Bonobo, Totally Enormous Extinct Dinosaurs", items[2].artist)
        assertEquals("Fragments", items[2].album)
        assertEquals("https://img.example/i3.jpg", items[2].imageUrl)
        assertEquals(185_000L, items[2].durationMs)
        assertNull(items[1].youTubeId)
        // The songs changed on the speaker: read again.
        ma.items = JSONArray(ITEMS).apply { remove(1) }.toString()
        ma.replay("""{"event":"queue_items_updated","object_id":"media_player.kitchen","data":{"queue_id":"media_player.kitchen","state":"playing","items":2}}""")
        waitUntil { kitchen.items.value.size == 2 }
        assertEquals(listOf("i1", "i3"), kitchen.items.value.map { it.id })
        assertNull(MusicAssistant.youTubeIdOf("ytmusic://track/short"))
        assertEquals("dQw4w9WgXcQ", MusicAssistant.youTubeIdOf("ytmusic_free--Abcd1234://track/dQw4w9WgXcQ"))
    }

    /** MA turns a seek down while the song handed over is starting: it's tried again once it's under way. */
    @Test fun aHandOffStartsWhereThePhoneWas() {
        val ma = FakeMa()
        var refusals = 1
        ma.refuse = { line -> if (line.startsWith("player_queues/seek") && refusals-- > 0) MaException(12, "Invalid or unsupported command.") else null }
        val kitchen = kitchen(ma)
        runBlocking { kitchen.handOff(listOf(media()), 42_000) }
        ma.replay(queueEvent("media_player.kitchen", "playing", "new-item", "ytmusic://track/dQw4w9WgXcQ", 0.0))
        waitUntil(5_000) { ma.sent("player_queues/seek").size >= 2 }
        val seeks = ma.sent("player_queues/seek")
        assertEquals(2, seeks.size)
        assertTrue(seeks.all { "\"position\":4" in it })
        // A later seek still goes: the refusal was only for the moment.
        runBlocking { kitchen.seek(90_000) }
        assertTrue(ma.sent("player_queues/seek").last().contains("\"position\":90"))
    }

    /** A player that turns seeking down as unsupported is asked once; no more seeks are sent to it. */
    @Test fun aPlayerThatCantSeekIsAskedOnce() {
        val ma = FakeMa()
        ma.refuse = { line -> if (line.startsWith("player_queues/seek")) MaException(9, "Unsupported feature") else null }
        val kitchen = kitchen(ma)
        runBlocking {
            kitchen.seek(30_000)
            kitchen.seek(60_000)
        }
        assertEquals(1, ma.sent("player_queues/seek").size)
    }

    @Test fun commandsGoToTheQueue() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        ma.calls.clear()
        runBlocking {
            kitchen.play()
            kitchen.pause()
            kitchen.next()
            kitchen.previous()
            kitchen.playItem("i3", 30_000)
            kitchen.remove("i2")
            kitchen.move("i3", -1)
            kitchen.shuffle(true)
            kitchen.repeat("one")
            kitchen.setVolume(0.62f)
            kitchen.add(listOf(media("aaaaaaaaaa1"), media("bbbbbbbbbb2")), next = true)
        }
        assertEquals(
            listOf(
                """player_queues/play {"queue_id":"media_player.kitchen"}""",
                """player_queues/pause {"queue_id":"media_player.kitchen"}""",
                """player_queues/next {"queue_id":"media_player.kitchen"}""",
                """player_queues/previous {"queue_id":"media_player.kitchen"}""",
                """player_queues/play_index {"index":"i3","seek_position":30,"queue_id":"media_player.kitchen"}""",
                """player_queues/delete_item {"item_id_or_index":"i2","queue_id":"media_player.kitchen"}""",
                """player_queues/move_item {"queue_item_id":"i3","pos_shift":-1,"queue_id":"media_player.kitchen"}""",
                """player_queues/shuffle {"shuffle_enabled":true,"queue_id":"media_player.kitchen"}""",
                """player_queues/repeat {"repeat_mode":"one","queue_id":"media_player.kitchen"}""",
                """players/cmd/volume_set {"player_id":"media_player.kitchen","volume_level":62}""",
                """player_queues/play_media {"queue_id":"media_player.kitchen","media":["ytmusic://track/aaaaaaaaaa1","ytmusic://track/bbbbbbbbbb2"],"option":"next"}""",
            ),
            ma.calls.toList(),
        )
    }

    @Test fun aPlayerTakenAwayIsGone() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        ma.replay("""{"event":"player_removed","object_id":"media_player.kitchen","data":null}""")
        waitUntil { kitchen.status.value.state == RemoteState.GONE }
        assertEquals(RemoteState.GONE, kitchen.status.value.state)
    }

    @Test fun aRefusedTokenEndsTheCastWithoutRetrying() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        ma.fail = MaException(23, "Invalid or expired token")
        runBlocking { kitchen.handOff(listOf(media(), media("bbbbbbbbbb2")), 0) }
        assertEquals(RemoteState.GONE, kitchen.status.value.state)
        assertEquals(1, ma.sent("player_queues/play_media").size)
    }

    @Test fun closeStopsIt() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        kitchen.close()
        waitUntil { ma.released > 0 }
        assertEquals(1, ma.released)
        assertTrue(ma.calls.any { it.startsWith("player_queues/stop") })
    }

    /** The token turned down on reconnecting, or a command turned down for it: the speaker can't be used, and the cast ends. */
    @Test fun aSpeakerThatCantBeUsedAnyMoreIsGone() {
        val refused = kitchen(FakeMa())
        refused.onLink(MaLink(MaLink.State.REFUSED))
        assertEquals(RemoteState.GONE, refused.status.value.state)
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        ma.fail = MaException(23, "Invalid or expired token")
        runBlocking { kitchen.play() }
        assertEquals(RemoteState.GONE, kitchen.status.value.state)
    }

    /** The server out of reach for a while (the phone left home): the cast ends. Back in time, it goes on. */
    @Test fun aServerOutOfReachEndsTheCast() {
        val ma = FakeMa(queues = playing())
        val kitchen = kitchen(ma).also { it.unreachableMs = 300 }
        ma.drop()
        Thread.sleep(100)
        ma.reconnect()
        Thread.sleep(600)
        assertEquals(RemoteState.PLAYING, kitchen.status.value.state)
        ma.drop()
        waitUntil { kitchen.status.value.state == RemoteState.GONE }
        assertEquals(RemoteState.GONE, kitchen.status.value.state)
        // Nothing to stop on a server that can't be reached.
        kitchen.close()
        waitUntil { ma.released == 1 }
        assertTrue(ma.sent("player_queues/stop").isEmpty())
    }

    /** A reply with something in it that isn't what was asked for is read past, not taken as a reason to stop. */
    @Test fun aMalformedReplyIsReadPast() {
        val queues = playing().trim().removePrefix("[").removeSuffix("]")
        val ma = FakeMa(
            queues = """[1, null, "queue", [], $queues]""",
            players = """[null, 7, {"player_id":"media_player.kitchen","volume_level":35}]""",
        )
        val kitchen = kitchen(ma)
        assertEquals(RemoteState.PLAYING, kitchen.status.value.state)
        assertEquals(0.35f, kitchen.status.value.volume!!, 0.001f)
        // Read again on every reconnect: still read past, and events after it still followed.
        ma.reconnect()
        ma.replay("""{"event":"queue_updated","object_id":"media_player.kitchen","data":"not an object"}""")
        ma.replay("""{"event":"player_removed","object_id":"media_player.kitchen"}""")
        waitUntil { kitchen.status.value.state == RemoteState.GONE }
        assertEquals(RemoteState.GONE, kitchen.status.value.state)
    }

    /** One song MA's YouTube Music can't get fails the batch it's in: only that one comes through the phone. */
    @Test fun aBadSongInABatchComesThroughThePhoneAlone() {
        val ma = FakeMa()
        ma.refuse = { line -> if (line.startsWith("player_queues/play_media") && "ytmusic://track/song0000003" in line) MaException(8, "There is nothing to play here.") else null }
        val kitchen = kitchen(ma)
        val songs = (1..5).map { media("song%07d".format(it), backup = "http://192.168.1.20:41234/s/backup$it.m4a") }
        runBlocking { kitchen.handOff(songs, 0) }
        val plays = ma.sent("player_queues/play_media").map { JSONObject(it.substringAfter(' ')) }
        // The first alone; the other four turned down for the bad one; then one at a time, the bad one again through the phone.
        assertEquals(listOf(1, 4, 1, 1, 1, 1, 1), plays.map { it.getJSONArray("media").length() })
        assertEquals("ytmusic://track/song0000002", plays[2].getJSONArray("media").getString(0))
        assertEquals("http://192.168.1.20:41234/s/backup3.m4a", plays[4].getJSONArray("media").getJSONObject(0).getString("item_id"))
        assertEquals("ytmusic://track/song0000005", plays[6].getJSONArray("media").getString(0))
        assertTrue(plays.drop(1).all { it.getString("option") == "add" })
        // YouTube Music still gets the songs after.
        assertFalse(kitchen.youTubeMusicFailed)
    }

    /** MA slow to answer for the first song (its YouTube Music can take a while): the rest go once it has it, not into the queue it replaces. */
    @Test fun aSlowFirstSongStillGetsTheRest() {
        val ma = FakeMa()
        ma.refuse = { line ->
            if (line.startsWith("player_queues/play_media") && "\"replace\"" in line) MaException(MaException.TIMED_OUT, "No answer to player_queues/play_media") else null
        }
        val kitchen = kitchen(ma)
        val songs = (1..3).map { media("song%07d".format(it), backup = "http://192.168.1.20:41234/s/backup$it.m4a") }
        val handing = CoroutineScope(Dispatchers.IO).launch { kitchen.handOff(songs, 0) }
        Thread.sleep(300)
        assertEquals(1, ma.sent("player_queues/play_media").size)
        ma.replay(queueEvent("media_player.kitchen", "playing", "new-item", "ytmusic://track/song0000001", 0.0))
        runBlocking { withTimeout(3_000) { handing.join() } }
        val plays = ma.sent("player_queues/play_media").map { JSONObject(it.substringAfter(' ')) }
        assertEquals(listOf("replace", "add"), plays.map { it.getString("option") })
        assertEquals("ytmusic://track/song0000002", plays[1].getJSONArray("media").getString(0))
        // No answer in time isn't YouTube Music failing.
        assertFalse(kitchen.youTubeMusicFailed)
    }

    /** A hand-off stops when it's cancelled or the cast ends, and a second one never mixes its songs with the first's. */
    @Test fun aHandOffStopsWhenToldTo() {
        val ma = FakeMa()
        ma.slow = { line -> if ("\"add\"" in line) 300 else 0 }
        val kitchen = kitchen(ma)
        val first = (1..80).map { media("first%06d".format(it)) }
        val handing = CoroutineScope(Dispatchers.IO).launch { kitchen.handOff(first, 0) }
        waitUntil { ma.sent("player_queues/play_media").size == 2 }
        handing.cancel()
        val second = (1..2).map { media("other%06d".format(it)) }
        runBlocking { withTimeout(3_000) { kitchen.handOff(second, 0) } }
        Thread.sleep(500)
        val plays = ma.sent("player_queues/play_media").map { JSONObject(it.substringAfter(' ')) }
        assertEquals(listOf("replace", "add", "replace", "add"), plays.map { it.getString("option") })
        assertEquals("ytmusic://track/other000001", plays[2].getJSONArray("media").getString(0))
        // And none at all once the cast has ended.
        val more = CoroutineScope(Dispatchers.IO).launch { kitchen.handOff(first, 0) }
        waitUntil { ma.sent("player_queues/play_media").size == 6 }
        kitchen.close()
        runBlocking { withTimeout(3_000) { more.join() } }
        Thread.sleep(500)
        assertEquals(6, ma.sent("player_queues/play_media").size)
    }

    /** Moved while paused, the song isn't started (MA's seek would): it starts from there when played. */
    @Test fun aSeekWhilePausedWaitsForPlay() {
        val ma = FakeMa(queues = paused(), items = ITEMS)
        val kitchen = kitchen(ma)
        runBlocking { kitchen.cue(120_000) }
        assertTrue(ma.sent("player_queues/seek").isEmpty())
        assertEquals(120_000L, kitchen.queue.value.positionMs)
        // MA says where it paused: the place moved to stands.
        ma.replay(queueEvent("media_player.kitchen", "paused", "i3", "ytmusic://track/cccccccccc3", 61.0, index = 2))
        Thread.sleep(200)
        assertEquals(120_000L, kitchen.queue.value.positionMs)
        runBlocking { kitchen.play() }
        assertEquals("""player_queues/play_index {"index":"i3","seek_position":120,"queue_id":"media_player.kitchen"}""", ma.sent("player_queues/play_index").single())
        assertTrue(ma.sent("player_queues/play").isEmpty())
    }

    /** A seek made while the song handed over is starting takes the place of the hand-off's own. */
    @Test fun aSeekTakesThePlaceOfTheHandOffsOwn() {
        val ma = FakeMa()
        val refusing = java.util.concurrent.atomic.AtomicBoolean(true)
        ma.refuse = { line -> if (line.startsWith("player_queues/seek") && refusing.get()) MaException(12, "Invalid or unsupported command.") else null }
        val kitchen = kitchen(ma)
        runBlocking { kitchen.handOff(listOf(media()), 42_000) }
        ma.replay(queueEvent("media_player.kitchen", "playing", "new-item", "ytmusic://track/dQw4w9WgXcQ", 0.0))
        waitUntil(3_000) { ma.sent("player_queues/seek").isNotEmpty() }
        runBlocking { kitchen.seek(180_000) }
        val asked = ma.sent("player_queues/seek").size
        refusing.set(false)
        waitUntil(3_000) { ma.sent("player_queues/seek").size > asked }
        Thread.sleep(1_500)
        val after = ma.sent("player_queues/seek").drop(asked)
        assertEquals(1, after.size)
        assertTrue(after.single(), "\"position\":18" in after.single())
    }

    /** A queue longer than is read: the songs around the current one, read once, not again on every change. */
    @Test fun aLongQueueIsReadAroundItsSong() {
        val ma = FakeMa(queues = long(), items = ITEMS)
        val kitchen = kitchen(ma)
        assertTrue(ma.sent("player_queues/items").first().contains("\"offset\":200"))
        assertEquals(listOf(200, 201, 202), kitchen.items.value.map { it.index })
        Thread.sleep(600)
        val reads = ma.sent("player_queues/items").size
        repeat(3) { ma.replay(queueEvent("media_player.kitchen", "playing", "i2", "spotify://track/4uLU6hMCjMI75M1A2tKUQC", it.toDouble(), index = 301, items = 1000)) }
        Thread.sleep(600)
        assertEquals(reads, ma.sent("player_queues/items").size)
    }

    // ---- The session's player while casting ----------------------------------------------

    private fun phoneSong(id: String) = MediaItem.Builder()
        .setMediaId(id)
        .setUri("https://example.com/$id")
        .setMediaMetadata(MediaMetadata.Builder().setTitle("Song $id").setArtist("Bonobo").build())
        .build()

    private fun player(kitchen: MusicAssistant, scope: CoroutineScope) = MusicAssistantPlayer(kitchen, scope) { item, _ ->
        CastMedia(item.mediaId, MusicAssistant.youTubeUri(item.mediaId), "audio/mp4", item.mediaMetadata.title.toString(), "Artist", null, null, 0)
    }

    /** Cast to a speaker already playing: the player shows its queue, where it is, and drives it. */
    @Test fun thePlayerShowsAndDrivesTheSpeakersQueue() {
        val ma = FakeMa(queues = playing(), items = ITEMS)
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val player = player(kitchen, scope)
            waitUntil { player.mediaItemCount == 3 }
            assertEquals(3, player.mediaItemCount)
            assertEquals(2, player.currentMediaItemIndex)
            assertEquals("cccccccccc3", player.currentMediaItem!!.mediaId)
            assertEquals("Third", player.currentMediaItem!!.mediaMetadata.title.toString())
            assertTrue(player.playWhenReady)
            assertTrue(player.currentPosition in 61_000L..64_000L)
            assertEquals(185_000L, player.duration)
            assertEquals(40, player.deviceVolume)
            // Paused on the phone: shown at once, and sent.
            ma.calls.clear()
            player.pause()
            assertFalse(player.playWhenReady)
            waitUntil { ma.sent("player_queues/pause").isNotEmpty() }
            assertEquals(1, ma.sent("player_queues/pause").size)
            // Back to the first song, from the phone's queue screen.
            player.seekTo(0, 0)
            waitUntil { ma.sent("player_queues/play_index").isNotEmpty() }
            assertTrue(ma.sent("player_queues/play_index").single().contains("\"index\":\"i1\""))
            assertEquals(0, player.currentMediaItemIndex)
            // The phone's Next goes to the speaker's queue.
            player.seekTo(2, 0)
            player.seekToNextMediaItem()
            player.seekToPrevious()
            waitUntil { ma.sent("player_queues/previous").isNotEmpty() }
            assertTrue(ma.calls.any { it.startsWith("player_queues/play_index") && "\"index\":\"i3\"" in it })
            // The volume keys move the speaker's volume.
            player.setDeviceVolume(70, 0)
            waitUntil { ma.sent("players/cmd/volume_set").isNotEmpty() }
            assertTrue(ma.sent("players/cmd/volume_set").single().contains("\"volume_level\":70"))
            player.release()
        } finally {
            scope.cancel()
        }
    }

    /** Cast while the phone is paused: its songs show, paused, and go over only when played. */
    @Test fun aPausedPhonesQueueGoesOverWhenPlayed() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val player = player(kitchen, scope)
            val songs = listOf("aaaaaaaaaa1", "bbbbbbbbbb2", "cccccccccc3").map(::phoneSong)
            player.stage(songs, 1, 30_000)
            ShadowLooper.idleMainLooper()
            assertEquals(3, player.mediaItemCount)
            assertEquals("bbbbbbbbbb2", player.currentMediaItem!!.mediaId)
            assertFalse(player.playWhenReady)
            Thread.sleep(200)
            assertTrue(ma.sent("player_queues/play_media").isEmpty())
            // Played: the phone's songs from the current one go to the speaker.
            player.play()
            waitUntil { ma.sent("player_queues/play_media").size >= 2 }
            val plays = ma.sent("player_queues/play_media").map { JSONObject(it.substringAfter(' ')) }
            assertEquals("ytmusic://track/bbbbbbbbbb2", plays[0].getJSONArray("media").getString(0))
            assertEquals("replace", plays[0].getString("option"))
            assertEquals("ytmusic://track/cccccccccc3", plays[1].getJSONArray("media").getString(0))
            assertTrue(player.playWhenReady)
            // The speaker takes them up: its queue is shown, the phone's songs as the phone had them.
            ma.items = """[
                {"queue_item_id":"n2","name":"x","duration":200,"media_item":{"uri":"ytmusic://track/bbbbbbbbbb2","name":"x"}},
                {"queue_item_id":"n3","name":"y","duration":200,"media_item":{"uri":"ytmusic://track/cccccccccc3","name":"y"}}
            ]"""
            ma.replay(queueEvent("media_player.kitchen", "playing", "n2", "ytmusic://track/bbbbbbbbbb2", 0.5, index = 0, items = 2))
            waitUntil { player.mediaItemCount == 2 }
            assertEquals(2, player.mediaItemCount)
            assertEquals("Song bbbbbbbbbb2", player.currentMediaItem!!.mediaMetadata.title.toString())
            assertEquals(Player.STATE_READY, player.playbackState)
            player.release()
        } finally {
            scope.cancel()
        }
    }

    @Test fun cancellingAnUnsupportedSelectionKeepsPositionAndSpeakerQueue() {
        val ma = FakeMa(queues = playing(), items = ITEMS)
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val player = player(kitchen, scope)
        try {
            val songs = listOf("aaaaaaaaaa1", "tg:selected", "bbbbbbbbbb2").map(::phoneSong)
            player.handOff(songs, 1, 92_000)
            val prompt = checkNotNull(kitchen.handOffPrompt.value)
            assertEquals(MusicAssistant.HandOffPrompt.Action.PLAY_NEXT, prompt.action)
            kitchen.answerHandOff(prompt, confirm = false)
            kitchen.answerHandOff(prompt, confirm = true)
            ShadowLooper.idleMainLooper()
            assertNull(kitchen.handOffPrompt.value)
            assertFalse(player.playWhenReady)
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(92_000L, player.currentPosition)
            assertEquals(songs, (0 until player.mediaItemCount).map(player::getMediaItemAt))
            assertTrue(ma.sent("player_queues/play_media").isEmpty())
            assertTrue(ma.sent("player_queues/seek").isEmpty())
        } finally {
            player.release()
            scope.cancel()
        }
    }

    @Test fun playNextSkipsOnlyPhoneOnlySongsAndStartsAtZeroOnce() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val player = player(kitchen, scope)
        try {
            val songs = listOf("tg:selected", "tg:also", "bbbbbbbbbb2", "cccccccccc3").map(::phoneSong)
            player.handOff(songs, 0, 92_000)
            val prompt = checkNotNull(kitchen.handOffPrompt.value)
            assertFalse(player.playWhenReady)
            assertTrue(ma.sent("player_queues/play_media").isEmpty())
            kitchen.answerHandOff(prompt, confirm = true)
            kitchen.answerHandOff(prompt, confirm = true)
            waitUntil { ma.sent("player_queues/play_media").size >= 2 }
            val plays = ma.sent("player_queues/play_media")
            assertEquals(2, plays.size)
            assertTrue(plays.first().contains("bbbbbbbbbb2"))
            assertTrue(plays.last().contains("cccccccccc3"))
            assertTrue(plays.none { it.contains("tg:") })
            assertTrue(ma.sent("player_queues/seek").isEmpty())
            assertEquals(0L, player.currentPosition)
            assertEquals(2, player.currentMediaItemIndex)
            assertEquals(songs.size, player.mediaItemCount)
            assertNull(kitchen.handOffPrompt.value)
        } finally {
            player.release()
            scope.cancel()
        }
    }

    @Test fun noCandidateStaysPausedAndNewQueueEditsReplaceThePrompt() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val player = player(kitchen, scope)
        try {
            val songs = listOf("aaaaaaaaaa1", "tg:one", "tg:two").map(::phoneSong)
            player.handOff(songs, 1, 35_000)
            val none = checkNotNull(kitchen.handOffPrompt.value)
            assertEquals(MusicAssistant.HandOffPrompt.Action.NONE, none.action)
            assertFalse(player.playWhenReady)
            assertEquals(35_000L, player.currentPosition)
            player.addMediaItem(phoneSong("bbbbbbbbbb2"))
            val next = checkNotNull(kitchen.handOffPrompt.value)
            assertEquals(MusicAssistant.HandOffPrompt.Action.PLAY_NEXT, next.action)
            player.removeMediaItem(3)
            kitchen.answerHandOff(next, confirm = true)
            assertEquals(MusicAssistant.HandOffPrompt.Action.NONE, kitchen.handOffPrompt.value?.action)
            player.seekTo(0, 0)
            assertNull(kitchen.handOffPrompt.value)
            assertTrue(ma.sent("player_queues/play_media").isEmpty())
        } finally {
            player.release()
            scope.cancel()
        }
    }

    @Test fun oldPromptCannotDriveAReplacementOrReleasedPlayer() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val player = player(kitchen, scope)
        try {
            val songs = listOf("tg:one", "bbbbbbbbbb2").map(::phoneSong)
            player.handOff(songs, 0, 97_000)
            val previous = checkNotNull(kitchen.handOffPrompt.value)
            player.handOff(songs, 0, 30_000)
            val latest = checkNotNull(kitchen.handOffPrompt.value)
            kitchen.answerHandOff(previous, confirm = true)
            assertEquals(latest, kitchen.handOffPrompt.value)
            assertEquals(30_000L, player.currentPosition)
            player.release()
            kitchen.answerHandOff(latest, confirm = true)
            assertNull(kitchen.handOffPrompt.value)
            assertTrue(ma.sent("player_queues/play_media").isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test fun aTemporaryLookupFailureRetriesTheSelectedTrackAtItsLatestPosition() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var attempt = 0
        val player = MusicAssistantPlayer(kitchen, scope) { item, first ->
            if (first && ++attempt == 1) throw java.io.IOException("offline")
            media(item.mediaId)
        }
        try {
            player.handOff(listOf("aaaaaaaaaa1", "bbbbbbbbbb2").map(::phoneSong), 0, 32_000)
            val prompt = checkNotNull(kitchen.handOffPrompt.value)
            assertEquals(MusicAssistant.HandOffPrompt.Action.RETRY, prompt.action)
            assertTrue(ma.sent("player_queues/play_media").isEmpty())
            player.seekTo(55_000)
            kitchen.answerHandOff(prompt, confirm = true)
            waitUntil { ma.sent("player_queues/play_media").isNotEmpty() }
            assertTrue(ma.sent("player_queues/play_media").first().contains("aaaaaaaaaa1"))
            assertEquals(55_000L, player.currentPosition)
            assertNull(kitchen.handOffPrompt.value)
        } finally {
            player.release()
            scope.cancel()
        }
    }

    @Test fun laterTelegramTracksAreOmittedWithOneNoticeForTheBatch() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val player = player(kitchen, scope)
        val notices = mutableListOf<String>()
        scope.launch { Cast.messages.collect { notices += it } }
        try {
            val ids = listOf("aaaaaaaaaa1", "tg:one", "tg:two", "bbbbbbbbbb2")
            player.handOff(ids.map(::phoneSong), 0, 0)
            waitUntil { ma.sent("player_queues/play_media").size >= 2 && notices.isNotEmpty() }
            val plays = ma.sent("player_queues/play_media")
            assertEquals(2, plays.size)
            assertTrue(plays.first().contains("aaaaaaaaaa1"))
            assertTrue(plays.last().contains("bbbbbbbbbb2"))
            assertTrue(plays.none { it.contains("tg:") })
            assertEquals(1, notices.count { it.contains("Telegram") })
            assertNull(kitchen.handOffPrompt.value)
        } finally {
            player.release()
            scope.cancel()
        }
    }

    @Test fun preparationTimeoutKeepsThePositionAndEditsForRetry() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val gate = CompletableDeferred<Unit>()
        val player = MusicAssistantPlayer(kitchen, scope) { item, first ->
            if (first) gate.await()
            media(item.mediaId)
        }
        try {
            val selected = phoneSong("aaaaaaaaaa1")
            val added = phoneSong("bbbbbbbbbb2")
            player.handOff(listOf(selected), 0, 12_000)
            player.addMediaItem(added)
            ShadowLooper.idleMainLooper(MusicAssistantPlayer.HAND_OFF_GIVE_UP_MS + 200, TimeUnit.MILLISECONDS)
            // Media3 waits for the cancelled edit and its final asynchronous refresh.
            waitUntil { !player.playWhenReady }
            gate.complete(Unit)
            ShadowLooper.idleMainLooper()
            assertEquals(MusicAssistant.HandOffPrompt.Action.RETRY, kitchen.handOffPrompt.value?.action)
            assertFalse(player.playWhenReady)
            assertEquals(12_000L, player.currentPosition)
            assertEquals(selected.mediaId, player.currentMediaItem!!.mediaId)
            assertEquals(added.mediaId, player.getMediaItemAt(1).mediaId)
            assertTrue(ma.sent("player_queues/play_media").isEmpty())
            player.play()
            waitUntil { ma.sent("player_queues/play_media").isNotEmpty() }
            assertTrue(ma.sent("player_queues/play_media").first().contains(selected.mediaId))
        } finally {
            player.release()
            scope.cancel()
        }
    }

    @Test fun editsDuringFailedPreparationStayOnThePhone() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val first = CompletableDeferred<Unit>()
        var fail = true
        val player = MusicAssistantPlayer(kitchen, scope) { item, lookUpNow ->
            if (lookUpNow && fail) {
                first.await()
                null
            } else media(item.mediaId)
        }
        try {
            val selected = phoneSong("aaaaaaaaaa1")
            val added = phoneSong("bbbbbbbbbb2")
            player.handOff(listOf(selected), 0, 0)
            player.addMediaItem(added)
            first.complete(Unit)
            waitUntil { !player.playWhenReady }
            assertFalse(player.playWhenReady)
            assertEquals(2, player.mediaItemCount)
            assertEquals(added.mediaId, player.getMediaItemAt(1).mediaId)
            assertTrue(ma.sent("player_queues/play_media").isEmpty())

            fail = false
            player.play()
            waitUntil { ma.sent("player_queues/play_media").size >= 2 }
            val plays = ma.sent("player_queues/play_media")
            assertEquals(2, plays.size)
            assertTrue(plays.first().contains(selected.mediaId))
            assertTrue(plays.last().contains(added.mediaId))
        } finally {
            player.release()
            scope.cancel()
        }
    }

    @Test fun failedFirstTrackKeepsThePhoneQueuePausedForRetry() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var fail = true
        val player = MusicAssistantPlayer(kitchen, scope) { item, _ ->
            if (fail && item.mediaId == "bbbbbbbbbb2") null else media(item.mediaId)
        }
        try {
            val songs = listOf("aaaaaaaaaa1", "bbbbbbbbbb2", "cccccccccc3").map(::phoneSong)
            player.handOff(songs, 1, 90_000)
            waitUntil { !player.playWhenReady }
            assertFalse(player.playWhenReady)
            assertEquals(3, player.mediaItemCount)
            assertEquals(1, player.currentMediaItemIndex)
            assertEquals(90_000L, player.currentPosition)
            assertTrue(ma.sent("player_queues/play_media").isEmpty())
            assertTrue(ma.sent("player_queues/seek").isEmpty())

            fail = false
            player.play()
            waitUntil { ma.sent("player_queues/play_media").isNotEmpty() }
            assertTrue(ma.sent("player_queues/play_media").first().contains("bbbbbbbbbb2"))
        } finally {
            player.release()
            scope.cancel()
        }
    }

    /** The first song goes as soon as it's ready, not once all the songs are (a music server's each take a request). */
    @Test fun theFirstSongGoesBeforeTheRestAreReady() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val rest = CompletableDeferred<Unit>()
        try {
            val player = MusicAssistantPlayer(kitchen, scope) { item, lookUpNow ->
                if (!lookUpNow) rest.await()
                CastMedia(item.mediaId, MusicAssistant.youTubeUri(item.mediaId), "audio/mp4", "T", "A", null, null, 0)
            }
            player.handOff(listOf("aaaaaaaaaa1", "bbbbbbbbbb2", "cccccccccc3").map(::phoneSong), 0, 0)
            waitUntil { ma.sent("player_queues/play_media").isNotEmpty() }
            Thread.sleep(200)
            assertEquals(1, ma.sent("player_queues/play_media").size)
            assertTrue(ma.sent("player_queues/play_media").single().contains("\"replace\""))
            rest.complete(Unit)
            waitUntil { ma.sent("player_queues/play_media").size == 2 }
            assertEquals(2, JSONObject(ma.sent("player_queues/play_media")[1].substringAfter(' ')).getJSONArray("media").length())
            player.release()
        } finally {
            scope.cancel()
        }
    }

    @Test fun aRejectedReplacementDoesNotAppendAnAnchoredEditToTheOldQueue() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val first = CompletableDeferred<Unit>()
        try {
            val player = MusicAssistantPlayer(kitchen, scope) { item, lookUpNow ->
                if (lookUpNow) first.await()
                CastMedia(item.mediaId, MusicAssistant.youTubeUri(item.mediaId), "audio/mp4", "T", "A", null, null, 0)
            }
            ma.refuse = { if ("\"replace\"" in it) MaException(2, "Rejected") else null }
            player.handOff(listOf("aaaaaaaaaa1", "bbbbbbbbbb2", "cccccccccc3").map(::phoneSong), 0, 0)
            player.addMediaItem(2, phoneSong("dddddddddd4"))
            val reads = ma.sent("player_queues/items").size
            first.complete(Unit)
            waitUntil { ma.sent("player_queues/items").size > reads }
            assertTrue(ma.sent("player_queues/items").size > reads)
            assertTrue(ma.sent("player_queues/play_media").single().contains("\"replace\""))
            player.release()
        } finally {
            scope.cancel()
        }
    }

    /** Pause and seek pressed while the songs go over aren't lost: they're applied once the speaker has them. */
    @Test fun pressesWhileHandingOverAreKept() {
        val ma = FakeMa()
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val player = player(kitchen, scope)
            player.handOff(listOf("aaaaaaaaaa1", "bbbbbbbbbb2").map(::phoneSong), 0, 0)
            waitUntil { ma.sent("player_queues/play_media").size == 2 }
            player.pause()
            player.seekTo(90_000)
            assertFalse(player.playWhenReady)
            assertEquals(90_000L, player.currentPosition)
            Thread.sleep(200)
            assertTrue(ma.sent("player_queues/pause").isEmpty())
            // The speaker takes them up.
            ma.items = """[
                {"queue_item_id":"n1","name":"x","duration":200,"media_item":{"uri":"ytmusic://track/aaaaaaaaaa1","name":"x"}},
                {"queue_item_id":"n2","name":"y","duration":200,"media_item":{"uri":"ytmusic://track/bbbbbbbbbb2","name":"y"}}
            ]"""
            ma.replay(queueEvent("media_player.kitchen", "playing", "n1", "ytmusic://track/aaaaaaaaaa1", 0.5, index = 0, items = 2))
            waitUntil { ma.sent("player_queues/pause").isNotEmpty() }
            assertEquals(1, ma.sent("player_queues/pause").size)
            // Paused, so moved without being started; it starts there when played.
            assertTrue(ma.sent("player_queues/seek").isEmpty())
            assertFalse(player.playWhenReady)
            assertEquals(90_000L, player.currentPosition)
            player.play()
            waitUntil { ma.sent("player_queues/play_index").isNotEmpty() }
            assertTrue(ma.sent("player_queues/play_index").single().contains(""""index":"n1","seek_position":90"""))
            player.release()
        } finally {
            scope.cancel()
        }
    }

    /** A queue edit goes by the songs shown, though the speaker's list has changed meanwhile: no crash, and the right song. */
    @Test fun editsGoBySongsAsShown() {
        val ma = FakeMa(queues = playing(), items = ITEMS)
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val player = player(kitchen, scope)
            waitUntil { player.mediaItemCount == 3 }
            // Two songs gone on the speaker, before the phone has shown it (its looper isn't run meanwhile).
            ma.items = JSONArray(ITEMS).apply { remove(1); remove(0) }.toString()
            ma.replay("""{"event":"queue_items_updated","object_id":"media_player.kitchen","data":{"queue_id":"media_player.kitchen","state":"playing","items":1}}""")
            val deadline = System.currentTimeMillis() + 3_000
            while (kitchen.items.value.size != 1 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(1, kitchen.items.value.size)
            assertEquals(3, player.mediaItemCount)
            // Answered a little later, as a real one does: at once, and the list is shown as it is before the next edit.
            ma.slow = { line -> if (line.startsWith("player_queues/delete_item")) 100 else 0 }
            player.removeMediaItem(2)
            player.moveMediaItem(0, 1)
            waitUntil { ma.sent("player_queues/move_item").isNotEmpty() }
            assertEquals("""player_queues/delete_item {"item_id_or_index":"i3","queue_id":"media_player.kitchen"}""", ma.sent("player_queues/delete_item").single())
            assertTrue(ma.sent("player_queues/move_item").single().contains(""""queue_item_id":"i1","pos_shift":1"""))
            player.release()
        } finally {
            scope.cancel()
        }
    }

    /** The volume keys wait for the speaker to say its volume, and quick presses add up. */
    /**
     * A group of speakers, and one leading speakers synced to it: their volume is the group's
     * (`group_volume`, the loudest of them), set through `players/cmd/group_volume`, as Music
     * Assistant's own apps do. The group's own `volume_level` isn't its volume, and a leader's
     * is only its own.
     */
    @Test fun aGroupsVolumeIsTheGroups() {
        listOf(
            "group" to """{"player_id":"media_player.kitchen","name":"Downstairs","type":"group","available":true,"group_members":["a","b"],"volume_level":null,"group_volume":40}""",
            "leader" to """{"player_id":"media_player.kitchen","name":"Kitchen","type":"player","available":true,"group_members":["media_player.kitchen","b"],"volume_level":80,"group_volume":40}""",
            "group with its speakers not listed" to """{"player_id":"media_player.kitchen","name":"Downstairs","type":"group","available":true,"group_members":[],"volume_level":null,"group_volume":40}""",
        ).forEach { (kind, json) ->
            val ma = FakeMa(queues = playing(), items = ITEMS, players = "[$json]")
            val kitchen = kitchen(ma)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val player = player(kitchen, scope)
                waitUntil { player.mediaItemCount == 3 && player.isCommandAvailable(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS) }
                assertEquals(kind, 40, player.deviceVolume)
                repeat(2) { player.increaseDeviceVolume(0) }
                assertEquals(kind, 50, player.deviceVolume)
                waitUntil { ma.sent("players/cmd/group_volume").lastOrNull()?.contains("\"volume_level\":50") == true }
                assertTrue(kind, ma.sent("players/cmd/group_volume").last().contains("\"volume_level\":50"))
                assertTrue(kind, ma.sent("players/cmd/volume_set").isEmpty())
                // A speaker of it changed on its own: the group says so, and its own level, which isn't the group's, doesn't count.
                ma.replay("""{"event":"player_updated","object_id":"media_player.kitchen","data":${JSONObject(json).put("group_volume", 25).put("volume_level", 90)}}""")
                waitUntil(15_000) { player.deviceVolume == 25 }
                assertEquals(kind, 25, player.deviceVolume)
                player.release()
            } finally {
                scope.cancel()
            }
        }
    }

    /** A speaker on its own (with no group, or one of just itself) is set by its own volume, whatever group volume it says. */
    @Test fun aSpeakerOnItsOwnIsSetByItsOwnVolume() {
        listOf("[]", """["media_player.kitchen"]""").forEach { members ->
            val ma = FakeMa(queues = playing(), items = ITEMS, players = """[{"player_id":"media_player.kitchen","name":"Kitchen","type":"player","available":true,"group_members":$members,"volume_level":40,"group_volume":0}]""")
            val kitchen = kitchen(ma)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val player = player(kitchen, scope)
                waitUntil { player.mediaItemCount == 3 && player.isCommandAvailable(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS) }
                assertEquals(members, 40, player.deviceVolume)
                player.increaseDeviceVolume(0)
                waitUntil { ma.sent("players/cmd/volume_set").isNotEmpty() }
                assertTrue(members, ma.sent("players/cmd/volume_set").single().contains("\"volume_level\":45"))
                assertTrue(members, ma.sent("players/cmd/group_volume").isEmpty())
                player.release()
            } finally {
                scope.cancel()
            }
        }
    }

    @Test fun volumeKeysGoFromTheSpeakersVolume() {
        val ma = FakeMa(queues = playing(), items = ITEMS, players = """[{"player_id":"media_player.kitchen","name":"Kitchen","available":true,"volume_level":null}]""")
        val kitchen = kitchen(ma)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val player = player(kitchen, scope)
            waitUntil { player.mediaItemCount == 3 }
            // Not known: from nothing, a press set 5%.
            assertFalse(player.isCommandAvailable(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS))
            ma.replay("""{"event":"player_updated","object_id":"media_player.kitchen","data":{"player_id":"media_player.kitchen","available":true,"volume_level":40}}""")
            waitUntil { player.isCommandAvailable(Player.COMMAND_ADJUST_DEVICE_VOLUME_WITH_FLAGS) }
            repeat(3) { player.increaseDeviceVolume(0) }
            assertEquals(55, player.deviceVolume)
            waitUntil { ma.sent("players/cmd/volume_set").lastOrNull()?.contains("\"volume_level\":55") == true }
            assertTrue(ma.sent("players/cmd/volume_set").last().contains("\"volume_level\":55"))
            assertEquals(55, player.deviceVolume)
            player.release()
        } finally {
            scope.cancel()
        }
    }

    /**
     * A server with a YouTube Music provider other than the official one (a free one,
     * `ytmusic_free`) gets songs addressed to it: sent as `ytmusic://`, MA looked for the
     * official one, and every song failed and came through the phone.
     */
    @Test fun songsGoToTheYouTubeMusicProviderTheServerHas() {
        fun p(domain: String, instance: String = domain, available: Boolean = true) =
            JSONObject().put("domain", domain).put("instance_id", instance).put("available", available)
        assertEquals("ytmusic_free", MusicAssistant.youTubeMusicOf(listOf(p("spotify"), p("ytmusic_free"))))
        // The official one first, when both are working.
        assertEquals("ytmusic", MusicAssistant.youTubeMusicOf(listOf(p("ytmusic_free"), p("ytmusic"))))
        // One that isn't working is passed over.
        assertEquals("ytmusic_free", MusicAssistant.youTubeMusicOf(listOf(p("ytmusic", available = false), p("ytmusic_free"))))
        // The instance is named, so a second copy of a provider gets the song too.
        assertEquals("ytmusic--a1b2", MusicAssistant.youTubeMusicOf(listOf(p("ytmusic", "ytmusic--a1b2"))))
        assertNull(MusicAssistant.youTubeMusicOf(listOf(p("spotify"), p("ytmusic", available = false))))
        assertEquals("ytmusic_free://track/dQw4w9WgXcQ", MusicAssistant.youTubeUri("dQw4w9WgXcQ", "ytmusic_free"))
        // What it plays is known as the song sent.
        assertTrue(MusicAssistant.sameMedia("ytmusic_free://track/dQw4w9WgXcQ", "ytmusic_free://track/dQw4w9WgXcQ"))
    }

    /** Disconnect in Settings ends a cast through the server, and leaves any other going. */
    @Test fun disconnectingFromTheServerEndsItsCast() {
        val ma = FakeMa()
        try {
            castTo(kitchen(ma))
            MaServer.forget()
            assertNull(Cast.session.value)
            waitUntil { ma.released == 1 }
            assertEquals(1, ma.sent("player_queues/stop").size)
            // One to something else has nothing to do with the server.
            val dlna = DlnaDevice("Kitchen Speaker", "http://127.0.0.1:1/avt", null, "uuid:1")
            castTo(Dlna(dlna.name, dlna.transportUrl, dlna.renderingUrl), CastTarget("uuid:1", dlna.name, CastTarget.Kind.DLNA, "127.0.0.1", dlna = dlna))
            MaServer.forget()
            assertEquals("uuid:1", Cast.session.value?.target?.id)
        } finally {
            Cast.disconnect()
        }
    }

    // ---- The phone's side, in the service that plays -----------------------------------

    /** Cast while paused: a queue left paused on the speaker doesn't take the place of the phone's, which is held until played. */
    @Test fun aQueueLeftPausedOnTheSpeakerGivesWay() = withService { session ->
        val ma = FakeMa(queues = paused(), items = ITEMS_WITHOUT_ART)
        castTo(kitchen(ma))
        waitUntil { session.player is MusicAssistantPlayer }
        val shown = session.player
        assertTrue(shown is MusicAssistantPlayer)
        assertEquals(listOf("local:1", "local:2", "local:3"), shown.songs())
        assertEquals(1, shown.currentMediaItemIndex)
        assertEquals(20_000L, shown.currentPosition)
        assertFalse(shown.playWhenReady)
        assertTrue(ma.sent("player_queues/play_media").isEmpty())
    }

    /** Cast while paused to a speaker that's playing: the phone joins its queue rather than taking its place. */
    @Test fun aPlayingSpeakerIsJoined() = withService(songs = listOf("cccccccccc3", "local:1", "local:2")) { session ->
        val ma = FakeMa(queues = playing(), items = ITEMS_WITHOUT_ART)
        castTo(kitchen(ma))
        waitUntil { session.player is MusicAssistantPlayer }
        val shown = session.player
        assertTrue(shown is MusicAssistantPlayer)
        assertEquals(listOf("aaaaaaaaaa1", "spotify://track/4uLU6hMCjMI75M1A2tKUQC", "cccccccccc3"), shown.songs())
        assertEquals(2, shown.currentMediaItemIndex)
        assertTrue(shown.isPlaying)
        assertTrue(ma.calls.none { it.startsWith("player_queues/play") })
    }

    /** The speaker switched off, taken out of Music Assistant, or its token refused: the cast ends, and the phone has the queue again. */
    @Test fun aSpeakerThatGoesAwayGivesTheQueueBack() {
        val ways = mapOf<String, (FakeMa) -> Unit>(
            "switched off" to { it.replay("""{"event":"player_updated","object_id":"media_player.kitchen","data":{"player_id":"media_player.kitchen","available":false}}""") },
            "taken out" to { it.replay("""{"event":"player_removed","object_id":"media_player.kitchen"}""") },
            "refused" to { it.turnAway() },
            "out of reach" to { it.drop() },
        )
        ways.forEach { (way, goAway) ->
            withService { session ->
                val phone = session.player
                val ma = FakeMa(queues = paused(), items = ITEMS_WITHOUT_ART)
                castTo(kitchen(ma).also { it.unreachableMs = 200 })
                waitUntil { session.player is MusicAssistantPlayer }
                // Moved on while the speaker had it: the phone goes to the same song and place.
                session.player.seekTo(2, 30_000)
                assertEquals(way, 2, session.player.currentMediaItemIndex)
                goAway(ma)
                waitUntil { session.player === phone }
                assertNull(way, Cast.session.value)
                assertTrue(way, session.player === phone)
                assertEquals(way, "local:3", phone.currentMediaItem?.mediaId)
                assertEquals(way, 30_000L, phone.currentPosition)
                assertFalse(way, phone.playWhenReady)
                waitUntil { ma.released == 1 }
                assertEquals(way, 1, ma.released)
                assertTrue(way, ma.sent("player_queues/stop").isEmpty())
            }
        }
    }

    /**
     * A speaker that goes away while it plays: the phone has the speaker's song and place, paused, as
     * from any device that drops out. One out of reach may be playing still; the phone doesn't start
     * up out loud over it.
     */
    @Test fun thePhoneStaysPausedWhenAPlayingSpeakerGoesAway() = withService(songs = listOf("cccccccccc3", "local:1", "local:2")) { session ->
        val phone = session.player
        val ma = FakeMa(queues = playing(), items = ITEMS_WITHOUT_ART)
        castTo(kitchen(ma))
        waitUntil { session.player is MusicAssistantPlayer && session.player.isPlaying }
        assertFalse(phone.playWhenReady)
        ma.replay("""{"event":"player_removed","object_id":"media_player.kitchen"}""")
        waitUntil { session.player === phone }
        assertNull(Cast.session.value)
        assertEquals("cccccccccc3", phone.currentMediaItem?.mediaId)
        assertTrue("at ${phone.currentPosition}", phone.currentPosition in 60_000L..75_000L)
        ShadowLooper.idleMainLooper()
        assertFalse(phone.playWhenReady)
    }

    /** The cast stopped on purpose while the speaker plays: the phone plays on from there. */
    @Test fun thePhonePlaysOnWhenTheCastIsStopped() = withService(songs = listOf("cccccccccc3", "local:1", "local:2")) { session ->
        val phone = session.player
        val ma = FakeMa(queues = playing(), items = ITEMS_WITHOUT_ART)
        castTo(kitchen(ma))
        waitUntil { session.player is MusicAssistantPlayer && session.player.isPlaying }
        Cast.disconnect()
        waitUntil { session.player === phone }
        // The player the session had before, as it wraps the phone's: not the phone's own underneath it.
        assertTrue("${session.player}", session.player === phone)
        assertEquals("cccccccccc3", phone.currentMediaItem?.mediaId)
        assertTrue("at ${phone.currentPosition}", phone.currentPosition in 60_000L..75_000L)
        assertTrue(phone.playWhenReady)
    }

    /** Runs [test] with the service that plays, holding [songs] (each a file), paused at the second, 20 seconds in. */
    private fun withService(songs: List<String> = listOf("local:1", "local:2", "local:3"), test: (MediaSession) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        AppSettings.init(context)
        val settings = AppSettings.playback.value
        // Nothing is asked of the network: the songs are files with their artists, and nothing more is looked up for them.
        AppSettings.updatePlayback { it.copy(autoplay = false, preloadUpcoming = false, sponsorBlock = false, loudnessNormalization = false, pauseListeningHistory = true) }
        val file = File.createTempFile("silence", ".wav").apply { writeBytes(silence(seconds = 120)) }
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        try {
            val info = MediaSession.ControllerInfo.createTestOnlyControllerInfo("test", 0, 0, 0, 0, true, android.os.Bundle.EMPTY, true)
            val session = service.get().onGetSession(info)!!
            session.player.setMediaItems(songs.map { phoneSong(it).buildUpon().setUri(android.net.Uri.fromFile(file)).build() }, 1, 20_000)
            ShadowLooper.idleMainLooper()
            test(session)
        } finally {
            Cast.disconnect()
            ShadowLooper.idleMainLooper()
            service.destroy()
            AppSettings.updatePlayback { settings }
            file.delete()
        }
    }

    /** As [Cast.connect] leaves it, connected to [receiver]; with no server to connect to, its session is set here. */
    private fun castTo(receiver: Receiver, target: CastTarget = CastTarget("ma:s:media_player.kitchen", receiver.name, CastTarget.Kind.MUSIC_ASSISTANT, "127.0.0.1")) {
        val session = Cast::class.java.getDeclaredField("_session").apply { isAccessible = true }.get(Cast)
        @Suppress("UNCHECKED_CAST")
        (session as MutableStateFlow<Cast.Session?>).value = Cast.Session(target, receiver)
    }

    private fun Player.songs() = (0 until mediaItemCount).map { getMediaItemAt(it).mediaId }

    @Test fun picksCastablePlayers() {
        val players = MaPlayers.castable(JSONArray(PLAYERS))
        assertEquals(listOf("media_player.kitchen", "downstairs"), players.map { it.getString("player_id") })
        val group = MaPlayers.target(players[1], "ws://homeassistant.local:8095/ws", "srv1")
        assertEquals(CastTarget.Kind.MUSIC_ASSISTANT, group.kind)
        assertEquals("ma:srv1:downstairs", group.id)
        assertEquals("downstairs", group.ma!!.queueId)
        assertEquals("homeassistant.local", group.host)
        assertTrue(MaPlayers.sameName("Kitchen Echo Show", "kitchen echo-show"))
        assertFalse(MaPlayers.sameName("Kitchen", "Lounge"))
    }

    @Test fun readsServerAddresses() {
        assertEquals("ws://homeassistant.local:8095/ws", MaClient.wsUrl("homeassistant.local"))
        assertEquals("ws://192.168.1.5:8095/ws", MaClient.wsUrl("http://192.168.1.5:8095/"))
        assertEquals("ws://192.168.1.5:9000/ws", MaClient.wsUrl("192.168.1.5:9000"))
        assertEquals("wss://ma.example.com/ws", MaClient.wsUrl("https://ma.example.com"))
        assertEquals("ws://10.0.0.2:8095/ws", MaClient.wsUrl("ws://10.0.0.2:8095/ws"))
        // As a phone's keyboard may write it.
        assertEquals("ws://homeassistant.local:8095/ws", MaClient.wsUrl(" Http://HomeAssistant.local:8095/ "))
        assertEquals("ws://[fe80::1]:8095/ws", MaClient.wsUrl("[fe80::1]:8095"))
        listOf("", "my server", "http://", "living_room:8095", "ftp://192.168.1.5").forEach { assertNull(it, MaClient.wsUrlOrNull(it)) }
    }

    @Test fun matchesQueueItemsToWhatWasSent() {
        assertTrue(MusicAssistant.sameMedia("ytmusic://track/abc123", "ytmusic://track/abc123"))
        assertTrue(MusicAssistant.sameMedia("ytmusic--x7Qk://track/abc123", "ytmusic://track/abc123"))
        assertFalse(MusicAssistant.sameMedia("ytmusic://track/zzz", "ytmusic://track/abc123"))
        val url = "http://192.168.1.20:41234/s/4f1c2a9e.m4a"
        assertTrue(MusicAssistant.sameMedia(url, url))
        assertTrue(MusicAssistant.sameMedia("builtin://track/" + java.net.URLEncoder.encode(url, "UTF-8"), url))
        assertNull(MusicAssistant.uriOf(JSONObject("""{"queue_item_id":"x","name":"y"}""")))
    }

    /**
     * A pretend Music Assistant server on a real WebSocket: says who it is, answers `auth`, and
     * sends `players/all` in two partial pieces. The `auth` reply arrives while the client is still
     * signing in, which once had it taken for a second, schema-less server greeting.
     */
    internal class PretendServer(private val goodToken: String) : AutoCloseable {
        private val server = java.net.ServerSocket(0)
        private val open: MutableList<java.net.Socket> = CopyOnWriteArrayList()
        val connections = java.util.concurrent.atomic.AtomicInteger()
        /** Connections the client closed. */
        val closed = java.util.concurrent.atomic.AtomicInteger()
        val commands: MutableList<String> = CopyOnWriteArrayList()
        /** How long it takes over its players, in milliseconds. */
        @Volatile var slow = 0L
        /** The tokens it was sent. */
        val tokens: MutableList<String> = CopyOnWriteArrayList()
        /** The id it gives when a connection opens: another server at the same address gives another. */
        @Volatile var serverId = "srv1"
        @Volatile var authReply = """{"authenticated":true,"user":{"username":"owner"}}"""
        @Volatile var invalidPlayers = false
        /** How many events it sends once signed in, all at once. */
        @Volatile var burst = 0
        val port get() = server.localPort
        val url get() = "ws://127.0.0.1:$port/ws"

        init {
            kotlin.concurrent.thread(isDaemon = true) {
                while (!server.isClosed) {
                    val s = runCatching { server.accept() }.getOrNull() ?: break
                    connections.incrementAndGet()
                    open += s
                    kotlin.concurrent.thread(isDaemon = true) { runCatching { serve(s) }; runCatching { s.close() } }
                }
            }
        }

        private fun serve(s: java.net.Socket) {
            val input = java.io.DataInputStream(s.getInputStream())
            val output = s.getOutputStream()
            var key = ""
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                if (line.startsWith("Sec-WebSocket-Key:", true)) key = line.substringAfter(':').trim()
            }
            val accept = java.util.Base64.getEncoder().encodeToString(
                java.security.MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
            )
            output.write("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n".toByteArray())
            fun send(text: String) = synchronized(output) {
                val bytes = text.toByteArray()
                output.write(0x81)
                if (bytes.size < 126) output.write(bytes.size) else { output.write(126); output.write(bytes.size shr 8); output.write(bytes.size and 0xff) }
                output.write(bytes)
                output.flush()
            }
            send("""{"server_id":"$serverId","server_version":"2.10.12","schema_version":65,"min_supported_schema_version":28,"homeassistant_addon":true,"onboard_done":true}""")
            while (true) {
                val head = input.readUnsignedByte()
                var length = (input.readUnsignedByte() and 0x7f).toLong()
                if (length == 126L) length = input.readUnsignedShort().toLong() else if (length == 127L) length = input.readLong()
                val mask = ByteArray(4).also(input::readFully)
                val payload = ByteArray(length.toInt()).also(input::readFully).also { p -> for (i in p.indices) p[i] = (p[i].toInt() xor mask[i % 4].toInt()).toByte() }
                when (head and 0x0f) {
                    8 -> {
                        closed.incrementAndGet()
                        return
                    }
                    1 -> Unit
                    else -> continue
                }
                val json = JSONObject(String(payload))
                val id = json.getString("message_id")
                val command = json.getString("command")
                commands += command
                if (command == "auth") tokens += json.getJSONObject("args").optString("token")
                when (command) {
                    "auth" -> if (json.getJSONObject("args").optString("token") == goodToken) {
                        send("""{"message_id":"$id","result":$authReply}""")
                        repeat(burst) { send("""{"event":"queue_time_updated","object_id":"media_player.kitchen","data":$it}""") }
                    } else {
                        send("""{"message_id":"$id","error_code":23,"details":"Invalid or expired token"}""")
                    }
                    "players/all" -> {
                        if (invalidPlayers) {
                            send("""{"message_id":"$id","result":{}}""")
                            continue
                        }
                        Thread.sleep(slow)
                        send("""{"message_id":"$id","result":[{"player_id":"a","name":"Kitchen"}],"partial":true}""")
                        send("""{"message_id":"$id","result":[{"player_id":"b","name":"Lounge"}]}""")
                    }
                    else -> send("""{"message_id":"$id","error_code":12,"details":"Invalid command: $command"}""")
                }
            }
        }

        private fun readLine(input: java.io.DataInputStream): String {
            val line = StringBuilder()
            while (true) {
                val c = input.readUnsignedByte()
                if (c == '\n'.code) return line.toString().trimEnd('\r')
                line.append(c.toChar())
            }
        }

        /** Drops every connection, without saying so. */
        fun drop() = open.forEach { runCatching { it.close() } }

        override fun close() = server.close()
    }

    /** On the home network the server's first words can be there before the call that opened the connection is done. */
    @Test fun aServerThatSpeaksAtOnceIsHeard() {
        val late = object : okhttp3.OkHttpClient() {
            override fun newWebSocket(request: okhttp3.Request, listener: okhttp3.WebSocketListener) =
                super.newWebSocket(request, listener).also { Thread.sleep(500) }
        }
        PretendServer("good-token").use { server ->
            val client = MaClient(server.url, { "good-token" }, late)
            try {
                assertEquals("srv1", runBlocking { client.connect() }.serverId)
                assertEquals(1, server.connections.get())
            } finally {
                client.closeNow()
            }
        }
    }

    /** Nobody there: said as soon as it's known, not once the wait for an answer is over. */
    @Test fun aServerThatIsntThereIsSaidAtOnce() {
        val late = object : okhttp3.OkHttpClient() {
            override fun newWebSocket(request: okhttp3.Request, listener: okhttp3.WebSocketListener) =
                super.newWebSocket(request, listener).also { Thread.sleep(500) }
        }
        val port = java.net.ServerSocket(0).use { it.localPort }
        val client = MaClient("ws://127.0.0.1:$port/ws", { "good-token" }, late)
        val began = System.nanoTime()
        val failure = runCatching { runBlocking { client.connect() } }.exceptionOrNull()
        assertTrue("$failure", failure is java.io.IOException)
        assertTrue((System.nanoTime() - began) / 1_000_000 < 5_000)
        client.closeNow()
    }

    @Test fun signsInAndReadsAPartialList() {
        PretendServer("good-token").use { server ->
            val client = MaClient(server.url, { "good-token" }, okhttp3.OkHttpClient())
            client.retain()
            try {
                val info = runBlocking { client.connect() }
                assertEquals("2.10.12", info.version)
                assertEquals(65, info.schema)
                val players = runBlocking { client.call("players/all") } as JSONArray
                assertEquals(listOf("a", "b"), (0 until players.length()).map { players.getJSONObject(it).getString("player_id") })
                assertEquals(listOf("auth", "players/all"), server.commands.toList())
                // Asked again, the same connection answers.
                runBlocking { client.connect() }
                assertEquals(1, server.connections.get())
                // Let go and taken up again soon after (the scan, then a speaker picked): still the same one.
                client.release()
                client.retain()
                runBlocking { client.call("players/all") }
                assertEquals(1, server.connections.get())
            } finally {
                client.release()
            }
        }
    }

    @Test fun aWrongTokenIsRefusedOnceAndNotRetried() {
        PretendServer("good-token").use { server ->
            val client = MaClient(server.url, { "revoked" }, okhttp3.OkHttpClient())
            client.retain()
            try {
                val first = runCatching { runBlocking { client.connect() } }.exceptionOrNull()
                assertTrue(first is MaException && first.signIn)
                val again = runCatching { runBlocking { client.call("players/all") } }.exceptionOrNull()
                assertTrue(again is MaException && again.signIn)
                Thread.sleep(1_500)
                // Turned down once: no second connection, and nothing sent after the refusal.
                assertEquals(1, server.connections.get())
                assertEquals(listOf("auth"), server.commands.toList())
                assertEquals("Invalid or expired token", client.problem.value)
            } finally {
                client.release()
            }
        }
    }

    /**
     * More events than the buffer holds, with nothing reading them: the connection dropping, and
     * coming back, is still seen. As one more event, it would have been dropped with the rest.
     */
    @Test fun aBurstOfEventsDoesntHideTheConnectionDropping() {
        PretendServer("good-token").use { server ->
            server.burst = 200
            val client = MaClient(server.url, { "good-token" }, okhttp3.OkHttpClient())
            client.retain()
            // Stuck on the first event: the buffer fills behind it, and the rest are dropped.
            val stuck = CoroutineScope(Dispatchers.IO).launch { client.events.collect { awaitCancellation() } }
            try {
                runBlocking { client.connect() }
                assertEquals(MaLink(MaLink.State.OPEN, 1), client.link.value)
                waitUntil(500) { false }
                server.drop()
                waitUntil { client.link.value.state != MaLink.State.OPEN }
                assertEquals(MaLink.State.LOST, client.link.value.state)
                waitUntil { client.link.value == MaLink(MaLink.State.OPEN, 2) }
                assertEquals(MaLink(MaLink.State.OPEN, 2), client.link.value)
            } finally {
                stuck.cancel()
                client.closeNow()
            }
        }
    }

    /** Settings changed while casting: the cast's connection goes on until the cast lets it go, then shuts. */
    @Test fun aRetiredConnectionLastsWhileItsUsed() {
        PretendServer("good-token").use { server ->
            val client = MaClient(server.url, { "good-token" }, okhttp3.OkHttpClient())
            client.retain()
            runBlocking { client.connect() }
            client.retire()
            runBlocking { client.call("players/all") }
            assertEquals(1, server.connections.get())
            assertEquals(0, server.closed.get())
            // Let go: shut at once, not after the usual wait for another user.
            client.release()
            waitUntil { server.closed.get() == 1 }
            assertEquals(1, server.closed.get())
        }
    }

    private fun queueEvent(
        queue: String,
        state: String,
        item: String,
        uri: String,
        elapsed: Double,
        index: Int = 0,
        shuffle: Boolean = false,
        repeat: String = "off",
        items: Int? = null,
    ) = JSONObject()
        .put("event", "queue_updated")
        .put("object_id", queue)
        .put("data", JSONObject()
            .put("queue_id", queue)
            .put("state", state)
            .put("current_index", index)
            .put("shuffle_enabled", shuffle)
            .put("repeat_mode", repeat)
            .put("elapsed_time", elapsed)
            .put("elapsed_time_last_updated", System.currentTimeMillis() / 1000.0)
            .apply { if (items != null) put("items", items) }
            .put("current_item", JSONObject().put("queue_item_id", item).put("name", "Song").put("duration", 200)
                .put("media_item", JSONObject().put("uri", uri))))
        .toString()

    internal companion object {
        /** A WAV file of nothing: 8 kHz, 16 bits, mono. */
        fun silence(seconds: Int): ByteArray {
            val data = seconds * 8_000 * 2
            return ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".toByteArray()).putInt(36 + data).put("WAVEfmt ".toByteArray()).putInt(16)
                .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
                .put("data".toByteArray()).putInt(data).array()
        }

        /** A queue playing the third of [ITEMS], a minute in as of now. */
        fun playing() = """[
            {"queue_id":"media_player.kitchen","state":"playing","current_index":2,"items":3,"elapsed_time":61.0,
             "elapsed_time_last_updated":${System.currentTimeMillis() / 1000.0},
             "current_item":{"queue_item_id":"i3","name":"Third","media_item":{"uri":"ytmusic_free--Abcd1234://track/cccccccccc3"}}}
        ]"""

        /** A queue paused on the third of [ITEMS], a minute in. */
        fun paused() = """[
            {"queue_id":"media_player.kitchen","state":"paused","current_index":2,"items":3,"elapsed_time":61.0,
             "current_item":{"queue_item_id":"i3","name":"Third","media_item":{"uri":"ytmusic_free--Abcd1234://track/cccccccccc3"}}}
        ]"""

        /** A queue of a thousand songs, playing the three hundred and first ([ITEMS]' second, read around it). */
        fun long() = """[
            {"queue_id":"media_player.kitchen","state":"playing","current_index":300,"items":1000,"elapsed_time":5.0,
             "elapsed_time_last_updated":${System.currentTimeMillis() / 1000.0},
             "current_item":{"queue_item_id":"i2","name":"Other","media_item":{"uri":"spotify://track/4uLU6hMCjMI75M1A2tKUQC"}}}
        ]"""

        /** Shaped as `player_queues/items` answers: two YouTube Music songs and one from elsewhere. */
        const val ITEMS = """[
            {"queue_item_id":"i1","name":"First","duration":200,"media_item":{"uri":"ytmusic://track/aaaaaaaaaa1","name":"First"}},
            {"queue_item_id":"i2","name":"Other","duration":200,"media_item":{"uri":"spotify://track/4uLU6hMCjMI75M1A2tKUQC","name":"Other"}},
            {"queue_item_id":"i3","name":"Third","duration":185,"image":{"path":"https://img.example/i3.jpg"},
             "media_item":{"uri":"ytmusic_free--Abcd1234://track/cccccccccc3","name":"Third",
              "artists":[{"name":"Bonobo"},{"name":"Totally Enormous Extinct Dinosaurs"}],"album":{"name":"Fragments"}}}
        ]"""

        /** [ITEMS], with no artwork to fetch. */
        val ITEMS_WITHOUT_ART = ITEMS.replace(Regex(""""image":\{[^}]*\},"""), "").also { check("https:" !in it) }

        /** Shaped as `player_queues/all` answers, cut down. */
        const val QUEUES = """[
            {"queue_id":"media_player.kitchen","display_name":"Kitchen Echo Show","state":"idle","dont_stop_the_music_enabled":true,
             "current_item":{"queue_item_id":"old-item","name":"Old","media_item":{"uri":"ytmusic://track/oldSong"}},"elapsed_time":0},
            {"queue_id":"media_player.lounge","display_name":"Lounge","state":"idle","dont_stop_the_music_enabled":false,"current_item":null}
        ]"""

        /** Shaped as `players/all` answers, cut down. */
        const val PLAYERS = """[
            {"player_id":"media_player.kitchen","name":"Kitchen Echo Show","type":"player","available":true,"enabled":true,"hide_in_ui":false,
             "playback_state":"idle","volume_level":40,"provider":"hass","device_info":{"model":"Echo Show 8"},"group_members":[],"synced_to":null},
            {"player_id":"hidden_one","name":"Hidden","type":"player","available":true,"enabled":true,"hide_in_ui":true},
            {"player_id":"offline","name":"Offline","type":"player","available":false,"enabled":true},
            {"player_id":"downstairs","name":"Downstairs","type":"group","available":true,"enabled":true,"group_members":["a","b"]},
            {"player_id":"a","name":"Member A","type":"player","available":true,"enabled":true,"synced_to":"downstairs"}
        ]"""
    }
}
