package com.opentune.cast

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.model.QueueTier
import com.opentune.data.model.QueueTier.AUTOPLAY
import com.opentune.data.model.QueueTier.CONTEXT
import com.opentune.data.model.QueueTier.USER
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.playback.MusicAssistantPlayer
import com.opentune.playback.PlaybackService
import com.opentune.playback.PlayerConnection
import com.opentune.playback.queueTier
import com.opentune.playback.toMediaItem
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper

/**
 * Tapping a row of the queue while casting to a Music Assistant speaker: the app's own tap
 * ([PlayerConnection.playQueueItem]), through the real service, to a server that does what
 * Music Assistant's does with each command.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class QueueTapTest {
    /**
     * A Music Assistant queue that can be played, moved about and added to, as its 2.10 does
     * (`player_queues/controller.py`); each change is made in one step, as there.
     */
    private class PretendQueue : MaApi {
        class Item(val id: String, val uri: String)

        private val lock = Mutex()
        private val flow = MutableSharedFlow<MaEvent>(extraBufferCapacity = 256)
        private var made = 0
        val items: MutableList<Item> = CopyOnWriteArrayList()
        val calls: MutableList<String> = CopyOnWriteArrayList()
        @Volatile var current: Item? = null
        @Volatile var state = "idle"
        /** Every song started, in order: one started again is there twice. */
        val started: MutableList<String> = CopyOnWriteArrayList()
        /** How long a song takes to start. */
        @Volatile var startMs = 150L
        /** How long after that it's a song it says it's playing, as an Echo is slow to. */
        @Volatile var sayMs = 0L
        /** How long before a command is carried out. */
        @Volatile var slow: (command: String) -> Long = { 0L }
        @Volatile var refuseBatch = false
        /** Turns down the commands it names. */
        @Volatile var refuse: (command: String) -> Boolean = { false }
        @Volatile var dropLast = false
        @Volatile var dropFirst = false
        @Volatile var failFirstFullRead = false
        @Volatile var competingAppend = false
        private val removing = AtomicInteger()
        /** The most removals it had at once. */
        val removingAtOnce = AtomicInteger()
        override val events: SharedFlow<MaEvent> = flow

        override suspend fun youTubeMusicProvider() = "ytmusic"
        override val localAddress: InetAddress = InetAddress.getByName("127.0.0.1")
        override fun release() = Unit

        fun songs() = items.map { nameOf(it.uri) }
        var shuffled = false
        fun shuffleTail() {
            shuffled = true
            java.util.Collections.swap(items, 1, 2)
            tell("queue_updated")
            tell("queue_items_updated")
        }
        /** Taken out and added again from Music Assistant's own app: the same song under another id. */
        fun addAgain(name: String) {
            val old = items.single { nameOf(it.uri) == name }
            items.remove(old)
            items.add(Item("again", old.uri))
            tell("queue_items_updated")
        }
        fun playOther(at: Int) {
            items.add(at, Item("other", "spotify://track/other"))
            say(items[at])
            tell("queue_items_updated")
        }
        fun extendQueue(size: Int, playingAt: Int) {
            items.addAll((items.size until size).map { Item("extra$it", "ytmusic://track/extra$it") })
            say(items[playingAt])
            tell("queue_items_updated")
        }

        fun playing() = current?.takeIf { state == "playing" }?.let { nameOf(it.uri) }
        fun sent(command: String) = calls.count { it.startsWith("$command ") }
        private fun nameOf(uri: String) = uri.substringAfterLast('/').substringBefore('0')

        private fun queueJson() = JSONObject()
            .put("queue_id", "media_player.kitchen").put("state", state).put("repeat_mode", "all").put("shuffle_enabled", shuffled).put("items", items.size)
            .put("current_index", items.indexOf(current)).put("elapsed_time", 5.0).put("elapsed_time_last_updated", System.currentTimeMillis() / 1000.0)
            .apply { current?.let { put("current_item", JSONObject().put("queue_item_id", it.id).put("name", it.uri).put("media_item", JSONObject().put("uri", it.uri))) } }

        private fun tell(event: String) { flow.tryEmit(MaEvent(event, "media_player.kitchen", queueJson())) }

        private suspend fun start(item: Item) {
            delay(startMs)
            started += nameOf(item.uri)
            if (sayMs > 0) CoroutineScope(Dispatchers.IO).launch { delay(sayMs); say(item) } else say(item)
        }

        private fun say(item: Item) {
            current = item
            state = "playing"
            tell("queue_updated")
        }

        override suspend fun call(command: String, args: JSONObject): Any? {
            calls += "$command ${args.toString().replace("\\/", "/")}"
            if (command == "player_queues/delete_item") removingAtOnce.accumulateAndGet(removing.incrementAndGet(), ::maxOf)
            slow(command).takeIf { it > 0 }?.let { delay(it) }
            if (refuse(command)) throw MaException(999, "Not now")
            when (command) {
                "player_queues/all" -> return JSONArray().put(queueJson())
                "players/all" -> return JSONArray().put(JSONObject().put("player_id", "media_player.kitchen").put("name", "Kitchen").put("available", true).put("volume_level", 40))
                "player_queues/items" -> return JSONArray().apply {
                    if (failFirstFullRead && items.size > 1) {
                        failFirstFullRead = false
                        throw java.io.IOException("First queue refresh failed")
                    }
                    items.toList().drop(args.optInt("offset")).take(args.optInt("limit", 500)).forEach {
                        put(JSONObject().put("queue_item_id", it.id).put("name", it.uri).put("duration", 200).put("media_item", JSONObject().put("uri", it.uri)))
                    }
                }
                "player_queues/play_media" -> lock.withLock {
                    val media = args.getJSONArray("media")
                    val added = (0 until media.length()).map { Item("q${made++}", media.getString(it)) }
                    val option = args.getString("option")
                    if (refuseBatch && option == "add") throw java.io.IOException("Batch refused")
                    if (competingAppend && option == "add") {
                        items += Item("other", added.single().uri)
                        tell("queue_items_updated")
                        throw java.io.IOException("Our append failed")
                    }
                    synchronized(items) {
                        if (option == "replace") items.clear()
                        if (option == "next") items.addAll(items.indexOf(current) + 1, added)
                        else items += when {
                            dropLast && option == "add" -> added.dropLast(1)
                            dropFirst && option == "add" -> {
                                dropFirst = false
                                added.drop(1)
                            }
                            else -> added
                        }
                    }
                    tell("queue_items_updated")
                    if (option == "replace") start(added.first())
                }
                "player_queues/play_index" -> lock.withLock {
                    start(items.firstOrNull { it.id == args.getString("index") } ?: throw MaException(2, "Item not found in queue"))
                }
                // Unpauses; on a queue that isn't paused, it starts the current song again where it is.
                "player_queues/play" -> if (state == "paused") {
                    state = "playing"
                    tell("queue_updated")
                } else {
                    lock.withLock { current?.let { start(it) } }
                }
                "player_queues/pause" -> { state = "paused"; tell("queue_updated") }
                // What's been played, or is, can't be taken out or moved.
                "player_queues/delete_item" -> {
                    removing.decrementAndGet()
                    synchronized(items) {
                        val at = items.indexOfFirst { it.id == args.getString("item_id_or_index") }
                        if (at < 0) throw MaException(2, "Item not found in queue")
                        if (at > items.indexOf(current)) items.removeAt(at)
                    }
                    tell("queue_items_updated")
                }
                "player_queues/move_item" -> {
                    synchronized(items) {
                        val at = items.indexOfFirst { it.id == args.getString("queue_item_id") }
                        // None is "next to play", not "where it is".
                        val shift = args.getInt("pos_shift")
                        val to = if (shift == 0) items.indexOf(current) + 1 else at + shift
                        if (at < 0 || at <= items.indexOf(current)) throw MaException(2, "already played/buffered")
                        if (to > items.indexOf(current) && to <= items.size) items.add(to, items.removeAt(at))
                    }
                    tell("queue_items_updated")
                }
            }
            return null
        }
    }

    private fun waitUntil(ms: Long = 4_000, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline && !check()) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        ShadowLooper.idleMainLooper()
    }

    /** Long enough for a second start, or anything else that shouldn't come, to have. */
    private fun settle(ms: Long = 1_000) = waitUntil(ms) { false }

    /** Ten minutes of nothing. One that couldn't be played would have the app look its id up on YouTube. */
    private val file = File.createTempFile("silence", ".wav").apply { writeBytes(MusicAssistantTest.silence(seconds = 600)) }

    /** A song on the phone: "c" under a YouTube id, from a file. */
    private fun song(name: String, tier: QueueTier): MediaItem =
        Song(name.padEnd(11, '0'), name, "Bonobo", null, null).copy(queueTier = tier).toMediaItem().buildUpon().setUri(Uri.fromFile(file)).build()

    private class Casting(val ma: PretendQueue, val player: Player, private val connection: PlayerConnection, val session: MediaSession) {
        /** The app's own tap on the row at [index]. */
        fun tap(index: Int) {
            connection.playQueueItem(index)
            ShadowLooper.idleMainLooper()
        }

        fun shown() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId.substringBefore('0') }
        fun tierShown(index: Int) = player.getMediaItemAt(index).queueTier
    }

    /**
     * [songs] on the phone (each with its part of the queue), cast to a speaker and playing there
     * from [start]; then [test], once the speaker holds them all, or if not [arrived], while
     * they're going over.
     */
    private fun casting(vararg songs: Pair<String, QueueTier>, arrived: Boolean = true, start: Int = 0, test: Casting.() -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        AppSettings.init(context)
        val settings = AppSettings.playback.value
        // Nothing is asked of the network. Repeat is on, too: the app gets a song started on its own
        // more to play from YouTube whatever the settings, unless the queue goes round.
        AppSettings.updatePlayback { it.copy(autoplay = false, preloadUpcoming = false, sponsorBlock = false, loudnessNormalization = false, pauseListeningHistory = true) }
        val service = Robolectric.buildService(PlaybackService::class.java).create()
        val ma = PretendQueue()
        var controller: MediaController? = null
        try {
            CastServer.start(context)
            val info = MediaSession.ControllerInfo.createTestOnlyControllerInfo("test", 0, 0, 0, 0, true, Bundle.EMPTY, true)
            val session = service.get().onGetSession(info)!!
            session.player.repeatMode = Player.REPEAT_MODE_ALL
            session.player.setMediaItems(songs.map { (name, tier) -> song(name, tier) }, start, 0)
            ShadowLooper.idleMainLooper()
            connect(ma, session)
            val building = MediaController.Builder(context, session.token).buildAsync()
            waitUntil { building.isDone }
            controller = building.get()
            val connection = PlayerConnection(context)
            PlayerConnection::class.java.getDeclaredField("controller").apply { isAccessible = true }.set(connection, controller)
            if (!arrived) ma.startMs = 800
            controller.play()
            if (arrived) {
                val sent = songs.drop(start).take(MusicAssistantPlayer.HAND_OFF_MAX)
                // Shown by the speaker's own ids: the phone's songs have been let go.
                waitUntil {
                    ma.songs().size == sent.size && controller.mediaItemCount == sent.size && controller.isPlaying &&
                        session.player.currentTimeline.let { !it.isEmpty && it.getWindow(0, Timeline.Window()).uid == ma.items[0].id }
                }
                assertEquals(sent.map { it.first }, ma.songs())
                assertEquals(sent.map { it.second }, (0 until controller.mediaItemCount).map { controller.getMediaItemAt(it).queueTier })
                ma.calls.clear()
                ma.started.clear()
            } else {
                waitUntil { ma.sent("player_queues/play_media") > 0 }
            }
            Casting(ma, session.player, connection, session).test()
        } finally {
            // Left paused, so the phone doesn't play on.
            ma.slow = { 0 }
            controller?.pause()
            waitUntil(2_000) { ma.state != "playing" }
            controller?.release()
            Cast.disconnect()
            ShadowLooper.idleMainLooper()
            service.destroy()
            AppSettings.updatePlayback { settings }
            file.delete()
        }
    }

    private fun connect(ma: PretendQueue, session: MediaSession) {
        val kitchen = MusicAssistant("Kitchen", "media_player.kitchen", "media_player.kitchen", ma).also { runBlocking { it.attach() } }
        @Suppress("UNCHECKED_CAST")
        (Cast::class.java.getDeclaredField("_session").apply { isAccessible = true }.get(Cast) as MutableStateFlow<Cast.Session?>).value =
            Cast.Session(CastTarget("ma:s:media_player.kitchen", "Kitchen", CastTarget.Kind.MUSIC_ASSISTANT, "127.0.0.1"), kitchen)
        waitUntil { session.player is MusicAssistantPlayer }
    }

    private fun Casting.takeBack(): Player {
        player.pause()
        waitUntil { ma.state == "paused" }
        Cast.disconnect()
        waitUntil { session.player !== player }
        assertTrue(session.player !== player)
        return session.player
    }

    private fun Casting.returned() = (player as MusicAssistantPlayer).queueForPhone()!!
    private fun Casting.returnedNames() = returned().items.map { it.mediaId.substringBefore('0') }

    @Test fun removedHistoryAndTailStayRemoved() {
        val names = ('a'..'z').map { "s$it" } + ('a'..'z').map { "t$it" }
        casting(*names.map { it to CONTEXT }.toTypedArray(), start = 1, arrived = false) {
            player.removeMediaItem(51)
            player.removeMediaItem(0)
            waitUntil { ma.songs().size == 50 && !player.isLoading && shown().size == 50 }
            settle()
            assertEquals(names.drop(1).dropLast(1), returnedNames())
        }
    }

    @Test fun pendingInsertReturnsOnce() = casting("a" to CONTEXT, "b" to CONTEXT) {
        ma.slow = { 500 }
        player.addMediaItem(1, song("x", USER))
        assertEquals(listOf("a", "x", "b"), returnedNames())
    }

    @Test fun takingBackTwicePreservesSkippedHistory() = casting(
        "a" to CONTEXT, "tg:private" to USER, "d" to CONTEXT, "e" to CONTEXT, arrived = false,
    ) {
        waitUntil { shown() == listOf("a", "d", "e") }
        tap(1)
        waitUntil { player.currentMediaItemIndex == 1 }
        val phone = takeBack()
        assertEquals(2, phone.currentMediaItemIndex)
        val second = PretendQueue()
        connect(second, session)
        session.player.play()
        waitUntil { second.songs() == listOf("d", "e") && session.player.isPlaying }
        session.player.pause()
        waitUntil { second.state == "paused" }
        Cast.disconnect()
        waitUntil { session.player === phone }
        phone.seekToDefaultPosition(3)
        settle()
        assertEquals(listOf("a", "tg:private", "d", "e"), phone.names())
    }

    @Test fun pendingRemovalAndInsertKeepSkippedRowOnce() = casting(
        "a" to CONTEXT, "tg:private" to USER, "b" to CONTEXT, "c" to CONTEXT, arrived = false,
    ) {
        waitUntil { shown() == listOf("a", "b", "c") }
        ma.slow = { 500 }
        player.removeMediaItem(2)
        player.addMediaItem(1, song("x", USER))
        assertEquals(listOf("a", "x", "tg:private", "b"), returnedNames())
    }

    @Test fun aRejectedAdditionStaysOnThePhone() = casting("a" to CONTEXT, "b" to CONTEXT) {
        player.addMediaItem(song("tg:private", USER))
        settle()
        assertEquals(listOf("a", "b", "tg:private"), returnedNames())
    }

    @Test fun earlyHandoffEditsStayOnThePhone() = casting("a" to CONTEXT, "b" to CONTEXT, arrived = false) {
        ma.slow = { if (it == "player_queues/play_media") 2000 else 0 }
        waitUntil { shown() == listOf("a") }
        player.addMediaItem(1, song("x", USER))
        assertEquals(listOf("a", "x", "b"), returnedNames())
    }

    @Test fun offPageReceiptsAreNotRemovals() = casting("a" to CONTEXT, "b" to CONTEXT) {
        ma.extendQueue(900, playingAt = 250)
        waitUntil { player.mediaItemCount == 500 }
        assertEquals(listOf("a", "b"), returnedNames().take(2))
    }

    @Test fun twoInsertsBeforeASkippedSongKeepTheirOrder() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "tg:skip" to CONTEXT, "c" to CONTEXT, arrived = false,
    ) {
        player.addMediaItem(2, song("x", USER))
        player.addMediaItem(2, song("y", USER))
        waitUntil { ma.items.size == 5 && ma.songs()[2] == "y" }
        assertEquals(listOf("a", "b", "y", "x", "c"), ma.songs())
        assertEquals(listOf("a", "b", "y", "x", "tg:skip", "c"), returnedNames())
    }

    @Test fun shuffledSpeakerDoesNotOverwritePhoneOrder() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        ma.shuffleTail()
        waitUntil { shown() == listOf("a", "c", "b") && player.shuffleModeEnabled }
        assertEquals(listOf("a", "c", "b"), shown())
        assertEquals(listOf("a", "b", "c"), returnedNames())
    }

    @Test fun replacedDetailsDuringPreparationKeepOneOccurrence() = casting("a" to CONTEXT, "b" to CONTEXT, arrived = false) {
        player.replaceMediaItem(1, song("b", USER))
        waitUntil { ma.items.size == 2 && shown().size == 2 }
        settle()
        assertEquals(listOf("a", "b"), returnedNames())
        assertEquals(USER, returned().items.last().queueTier)
    }

    @Test fun movePastSkippedSongUsesSpeakerDistance() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "tg:skip" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT, arrived = false,
    ) {
        player.moveMediaItem(1, 3)
        waitUntil { ma.sent("player_queues/move_item") > 0 }
        settle()
        assertEquals(listOf("a", "c", "b", "d"), ma.songs())
    }

    @Test fun twoQuickAddsBothLandBeforeAutoplay() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to AUTOPLAY) {
        ma.slow = { if (it == "player_queues/play_media") 150 else 0 }
        player.addMediaItem(2, song("x", USER))
        player.addMediaItem(3, song("y", USER))
        waitUntil { ma.songs() == listOf("a", "b", "x", "y", "c") }
        settle()
        assertEquals(listOf("a", "b", "x", "y", "c"), ma.songs())
        assertEquals(listOf("a", "b", "x", "y", "c"), returnedNames())
    }

    @Test fun draggingPastOnlyASkippedSongMovesNothingOnTheSpeaker() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "tg:skip" to CONTEXT, "d" to CONTEXT, arrived = false,
    ) {
        player.moveMediaItem(2, 3)
        waitUntil { ma.items.size == 4 && shown().size == 4 }
        settle()
        assertEquals(listOf("a", "b", "c", "d"), ma.songs())
        assertEquals(0, ma.sent("player_queues/move_item"))
    }

    @Test fun severalSongsMovedAShortWayGoThatFar() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT, "e" to CONTEXT, arrived = false,
    ) {
        player.moveMediaItems(1, 3, 2)
        waitUntil { ma.songs() == listOf("a", "d", "b", "c", "e") }
        settle()
        assertEquals(listOf("a", "d", "b", "c", "e"), ma.songs())
        assertEquals(listOf("a", "d", "b", "c", "e"), returnedNames())
    }

    // A list goes to the player in chunks: the later ones land while the first songs are going over.
    @Test fun aLongListKeepsItsOrder() {
        val names = ('a'..'z').flatMap { a -> ('a'..'e').map { "$a$it" } }.take(120)
        casting(*names.map { it to CONTEXT }.toTypedArray(), arrived = false) {
            player.addMediaItems(120, listOf(song("late", CONTEXT), song("last", CONTEXT)))
            waitUntil { ma.songs().size >= 50 && shown().size == ma.songs().size }
            settle()
            assertEquals(names.take(50), ma.songs())
            assertEquals(names + "late" + "last", returnedNames())
        }
    }

    @Test fun nextDoesNotWaitForSongsStillGoingOver() {
        val names = ('a'..'z').map { "s$it" } + listOf("ta", "tb", "tc", "td")
        casting(*names.map { it to CONTEXT }.toTypedArray(), arrived = false) {
            ma.slow = { if (it == "player_queues/play_media") 9_000 else 0 }
            waitUntil { ma.state == "playing" && shown() == listOf("sa") }
            player.addMediaItem(1, song("x", USER))
            player.seekToNextMediaItem()
            settle(200)
            assertEquals("a moment's grace first, for the edit", 0, ma.sent("player_queues/next"))
            ShadowLooper.idleMainLooper(MusicAssistantPlayer.EDITS_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            waitUntil(2_000) { ma.sent("player_queues/next") > 0 }
            assertEquals(1, ma.sent("player_queues/next"))
            assertTrue(ma.items.size < names.size)
        }
    }

    /** [test] while the songs after the first two dozen are slow to go over, and an edit waits for them. */
    private fun heldUp(test: Casting.() -> Unit) {
        val names = ('a'..'z').map { "s$it" } + listOf("ta", "tb", "tc", "td")
        casting(*names.map { it to CONTEXT }.toTypedArray(), arrived = false) {
            ma.slow = { if (it == "player_queues/play_media") 9_000 else 0 }
            waitUntil { ma.state == "playing" && shown() == listOf("sa") }
            player.addMediaItem(1, song("x", USER))
            test()
        }
    }

    private fun graceOver() = ShadowLooper.idleMainLooper(MusicAssistantPlayer.EDITS_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)

    @Test fun aPauseAfterNextStands() = heldUp {
        player.seekToNextMediaItem()
        player.pause()
        waitUntil { ma.state == "paused" }
        assertEquals("paused at once, not after the wait", 0, ma.sent("player_queues/next"))
        graceOver()
        waitUntil(2_000) { ma.sent("player_queues/pause") == 2 }
        val order = ma.calls.map { it.substringBefore(' ') }.filter { it.endsWith("/next") || it.endsWith("/pause") }
        assertEquals(listOf("player_queues/pause", "player_queues/next", "player_queues/pause"), order)
    }

    @Test fun aPauseHeldBehindNextLeavesAnotherQueuePlaying() = heldUp {
        player.seekToNextMediaItem()
        player.pause()
        waitUntil { ma.state == "paused" }
        ma.slow = { 0 }
        player.setMediaItems(listOf(song("n", CONTEXT)), 0, 0)
        player.play()
        graceOver()
        settle()
        assertEquals(1, ma.sent("player_queues/pause"))
        assertEquals("n", ma.playing())
    }

    /** The presses that reached the speaker, in order. */
    private fun Casting.presses() = ma.calls.map { it.substringBefore(' ').substringAfterLast('/') }
        .filter { it in setOf("next", "previous", "pause", "play", "seek", "play_index") }

    @Test fun theLastOfPlayAndPauseStands() = heldUp {
        player.pause()
        waitUntil { ma.state == "paused" }
        player.seekToNextMediaItem()
        player.play()
        player.pause()
        graceOver()
        waitUntil(2_000) { presses().size == 4 }
        settle(300)
        assertEquals(listOf("pause", "pause", "next", "pause"), presses())
    }

    // Next starts the speaker: told to play as well, it would start the song over.
    @Test fun playAfterPauseLeavesItToNext() = heldUp {
        player.seekToNextMediaItem()
        player.pause()
        waitUntil { ma.state == "paused" }
        player.play()
        graceOver()
        settle(500)
        assertEquals(listOf("pause", "next"), presses())
    }

    @Test fun aDragAfterNextAndPauseStartsNothing() = heldUp {
        player.seekToNextMediaItem()
        player.pause()
        player.seekTo(60_000)
        graceOver()
        waitUntil(2_000) { presses().size == 3 }
        settle(300)
        assertEquals(listOf("pause", "next", "pause"), presses())
    }

    @Test fun aSongPickedTakesThePlaceOfNext() = heldUp {
        player.addMediaItem(2, song("y", USER))
        player.seekToNextMediaItem()
        tap(2)
        ma.slow = { 0 }
        waitUntil(12_000) { ma.playing() == "y" }
        assertEquals("y", ma.playing())
        assertEquals(0, ma.sent("player_queues/next"))
    }

    // The first is still being answered: whether the pause came before or after it can't be told.
    @Test fun playPausePlayEndsPlaying() = casting("a" to CONTEXT, "b" to CONTEXT) {
        player.pause()
        waitUntil { ma.state == "paused" && !player.playWhenReady }
        settle(300)
        ma.slow = { if (it == "player_queues/play") 300 else 0 }
        player.play()
        player.pause()
        player.play()
        settle(2_000)
        assertEquals("playing", ma.state)
        assertEquals("${presses()} ${ma.state}", "play", presses().last())
    }

    @Test fun playStillGoesAfterANextNoLongerNeeded() = heldUp {
        player.seekToNextMediaItem()
        ma.extendQueue(2, 1)
        settle(200)
        player.pause()
        waitUntil { ma.state == "paused" }
        player.play()
        graceOver()
        waitUntil(2_000) { ma.sent("player_queues/play") == 1 }
        assertEquals(0, ma.sent("player_queues/next"))
        // The server here notes a press before it does it.
        waitUntil(2_000) { ma.state == "playing" }
    }

    // The speaker is slow to say what it's on: still the first song, or the one passed through.
    @Test fun aDragAfterTwoSkipsIsKept() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        ma.sayMs = 300
        ma.slow = { if (it == "player_queues/play_index") 400 else 0 }
        player.seekTo(1, 0)
        settle(100)
        player.seekTo(2, 0)
        settle(100)
        player.seekTo(60_000)
        waitUntil { ma.sent("player_queues/seek") == 1 }
        assertEquals(1, ma.sent("player_queues/seek"))
    }

    // Turned down, the skip never happened: the drag meant for the next song isn't made on this one.
    @Test fun aDragAfterASkipTurnedDownMovesNothing() = casting("a" to CONTEXT, "b" to CONTEXT) {
        ma.refuse = { it == "player_queues/next" }
        ma.slow = { if (it == "player_queues/next") 300 else 0 }
        player.seekToNextMediaItem()
        settle(50)
        player.seekTo(60_000)
        waitUntil { ma.sent("player_queues/next") == 1 }
        settle(800)
        assertEquals(0, ma.sent("player_queues/seek"))
        assertEquals(0, player.currentMediaItemIndex)
    }

    // The speaker never starts the first song, and goes on with a queue of its own.
    @Test fun aHandOffThatNeverStartsLeavesThePhonesQueue() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        ma.refuse = { it == "player_queues/play_media" }
        player.setMediaItems(listOf(song("x", CONTEXT), song("y", CONTEXT), song("z", USER)), 1, 42_000)
        settle(200)
        ShadowLooper.idleMainLooper(MusicAssistantPlayer.HAND_OFF_GIVE_UP_MS + 200, java.util.concurrent.TimeUnit.MILLISECONDS)
        waitUntil { shown() == listOf("a", "b", "c") }
        assertEquals(listOf("a", "b", "c"), shown())
        // The speaker's own queue, changed here and with a song the phone can't play in it: none of the phone's business.
        ma.playOther(1)
        waitUntil { player.mediaItemCount == 4 }
        player.moveMediaItem(3, 2)
        settle(300)
        Cast.disconnect()
        waitUntil { session.player !== player }
        val phone = session.player
        assertEquals(listOf("x", "y", "z"), phone.names())
        assertEquals(1, phone.currentMediaItemIndex)
        assertEquals(42_000L, phone.currentPosition)
        assertFalse(phone.playWhenReady)
    }

    // Given up on too soon: it plays what it was sent, and the phone goes on from there.
    @Test fun aSpeakerThatStartsLateIsFollowed() = casting("a" to CONTEXT, "b" to CONTEXT) {
        ma.sayMs = 1_500
        player.setMediaItems(listOf(song("x", CONTEXT), song("y", CONTEXT)), 0, 42_000)
        settle(500)
        ShadowLooper.idleMainLooper(MusicAssistantPlayer.HAND_OFF_GIVE_UP_MS + 200, java.util.concurrent.TimeUnit.MILLISECONDS)
        waitUntil { ma.playing() == "x" && shown() == listOf("x", "y") }
        settle(300)
        ma.sayMs = 0
        tap(1)
        waitUntil { ma.playing() == "y" && player.currentMediaItemIndex == 1 }
        settle(300)
        val phone = takeBack()
        assertEquals("y", phone.currentMediaItem?.mediaId?.substringBefore('0'))
    }

    // Started from Music Assistant: a song of another of its services, which the phone can't play.
    @Test fun editsComeBackWhileTheSpeakerIsOnAnotherServicesSong() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT) {
        player.removeMediaItem(1)
        waitUntil { ma.songs() == listOf("a", "c", "d") }
        settle(300)
        ma.playOther(1)
        waitUntil { player.currentMediaItem?.localConfiguration == null }
        Cast.disconnect()
        waitUntil { session.player !== player }
        val phone = session.player
        assertEquals(listOf("a", "c", "d"), phone.names())
        assertEquals("c", phone.currentMediaItem?.mediaId?.substringBefore('0'))
        assertFalse(phone.playWhenReady)
    }

    // The second drag is still waiting for the first as the speaker goes on to the next song by itself.
    @Test fun aSecondDragStaysWithItsSong() = casting("a" to CONTEXT, "b" to CONTEXT) {
        ma.slow = { if (it == "player_queues/seek") 500 else 0 }
        player.seekTo(238_000)
        waitUntil { ma.sent("player_queues/seek") == 1 }
        player.seekTo(60_000)
        ma.extendQueue(2, 1)
        settle(1_500)
        assertEquals(1, ma.sent("player_queues/seek"))
    }

    // Seeking starts the song there, as the tap would have; only marking the place wouldn't.
    @Test fun aDragAfterATapWhilePausedReachesTheNewSong() = casting("a" to CONTEXT, "b" to CONTEXT) {
        player.pause()
        waitUntil { ma.state == "paused" && !player.playWhenReady }
        ma.slow = { if (it == "player_queues/play_index") 400 else 0 }
        player.seekTo(1, 0)
        settle(50)
        player.seekTo(60_000)
        waitUntil { ma.sent("player_queues/seek") == 1 }
        assertEquals(1, ma.sent("player_queues/seek"))
        assertEquals("b", ma.playing())
    }

    @Test fun playNextRightAfterNextFollowsTheNewSong() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        ma.slow = { if (it == "player_queues/play_index") 500 else 0 }
        player.seekTo(1, 0)
        player.addMediaItem(2, song("x", USER))
        waitUntil { ma.songs().size == 4 }
        settle(500)
        assertEquals(listOf("a", "b", "x", "c"), ma.songs())
        assertEquals("b", ma.playing())
    }

    // The first tap's command is slow to be carried out.
    @Test fun theLastSongTappedPlays() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        var first = true
        ma.slow = { if (it == "player_queues/play_index" && first) { first = false; 600 } else 0 }
        player.seekTo(1, 0)
        player.seekTo(2, 0)
        waitUntil { ma.started.size == 2 }
        settle(500)
        assertEquals(listOf("b", "c"), ma.started.toList())
        assertEquals("c", ma.playing())
    }

    @Test fun nextIsForgottenOnceAnotherQueueIsPicked() = heldUp {
        player.seekToNextMediaItem()
        player.seekToNextMediaItem()
        player.setMediaItems(listOf(song("n", CONTEXT)), 0, 0)
        graceOver()
        settle()
        assertEquals(0, ma.sent("player_queues/next"))
    }

    @Test fun nextDoesNotSkipTwoSongs() = heldUp {
        player.seekToNextMediaItem()
        // The song ends by itself meanwhile.
        ma.extendQueue(2, 1)
        settle(200)
        graceOver()
        settle(500)
        assertEquals(0, ma.sent("player_queues/next"))
    }

    // Up next laid out again: everything around the song playing is taken out and put back.
    @Test fun playedSongsStayOnThePhoneWhileUpNextIsLaidOutAgain() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT) {
        tap(2)
        waitUntil { ma.playing() == "c" && player.currentMediaItemIndex == 2 }
        ma.slow = { if (it == "player_queues/delete_item") 500 else 0 }
        player.removeMediaItems(0, 2)
        player.addMediaItems(0, listOf(song("a", CONTEXT), song("b", CONTEXT)))
        assertEquals(listOf("a", "b", "c", "d"), returnedNames())
        settle()
        assertEquals(listOf("a", "b", "c", "d"), ma.songs())
        assertEquals(listOf("a", "b", "c", "d"), returnedNames())
    }

    @Test fun playedSongsPutBackAreNotPlayedAgain() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        tap(1)
        waitUntil { ma.playing() == "b" && player.currentMediaItemIndex == 1 }
        player.addMediaItem(0, song("a", CONTEXT))
        settle()
        assertEquals(listOf("a", "b", "c"), ma.songs())
    }

    @Test fun aPlayedSongDraggedAheadGoesToTheSpeaker() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, start = 1, arrived = false,
    ) {
        player.moveMediaItem(0, 2)
        waitUntil { ma.songs() == listOf("b", "c", "a") }
        settle()
        assertEquals(listOf("b", "c", "a"), ma.songs())
        assertEquals(listOf("b", "c", "a"), returnedNames())
    }

    @Test fun aSongDraggedUpFromPastTheOnesSentGoesToTheSpeaker() {
        val names = ('a'..'z').map { "s$it" } + ('a'..'z').map { "t$it" }
        casting(*names.map { it to CONTEXT }.toTypedArray(), arrived = false) {
            player.moveMediaItem(51, 2)
            val expected = names.take(2) + "tz" + names.drop(2).take(48)
            waitUntil { ma.songs() == expected && shown().size == 51 }
            settle()
            assertEquals(expected, ma.songs())
            assertEquals(names.take(2) + "tz" + names.drop(2).dropLast(1), returnedNames())
        }
    }

    @Test fun editsSurviveASpeakerSlowerToStartThanTheWait() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, arrived = false,
    ) {
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(MusicAssistantPlayer.HAND_OFF_GIVE_UP_MS + 1_000))
        waitUntil { ma.songs().size == 3 && shown().size == 3 }
        player.removeMediaItem(1)
        waitUntil { ma.songs() == listOf("a", "c") }
        settle()
        assertEquals(listOf("a", "c"), returnedNames())
    }

    @Test fun aSongAddedAgainInMusicAssistantIsStillThePhones() = casting("a" to CONTEXT, "b" to USER, "c" to CONTEXT) {
        ma.addAgain("b")
        waitUntil { shown() == listOf("a", "c", "b") }
        settle()
        val back = returned().items
        assertEquals(listOf("a", "c", "b"), back.map { it.mediaId.substringBefore('0') })
        assertEquals(USER, back.last().queueTier)
        assertTrue(back.last().localConfiguration != null)
    }

    @Test fun aChangedPartOfTheQueueComesBackInTheSameOrder() = casting("a" to CONTEXT, "b" to AUTOPLAY) {
        player.replaceMediaItem(1, song("b", CONTEXT))
        settle()
        val phone = takeBack()
        assertEquals(listOf("a", "b"), phone.names())
        assertEquals(CONTEXT, phone.getMediaItemAt(1).queueTier)
    }

    @Test fun insertBeforeAutoplayAndTakeEditsBack() = casting("a" to CONTEXT, "b" to USER, "c" to AUTOPLAY, "d" to AUTOPLAY) {
        player.addMediaItems(2, listOf(song("x", USER), song("y", USER)))
        val expected = listOf("a", "b", "x", "y", "c")
        waitUntil { ma.songs() == expected + "d" && shown() == ma.songs() }
        assertEquals(expected + "d", ma.songs())
        player.removeMediaItem(5)
        waitUntil { ma.songs() == expected && shown() == expected }
        val phone = takeBack()
        assertEquals(expected, (0 until phone.mediaItemCount).map { phone.getMediaItemAt(it).mediaId.substringBefore('0') })
        assertEquals(USER, phone.getMediaItemAt(2).queueTier)
    }

    @Test fun keepHistoryAndUnsentTailWhenTakingEditsBack() {
        val names = ('a'..'z').map { "s$it" } + ('a'..'z').map { "t$it" }
        casting(*names.map { it to CONTEXT }.toTypedArray(), start = 1) {
            player.removeMediaItem(1)
            waitUntil { ma.items.size == 49 && player.mediaItemCount == 49 }
            val phone = takeBack()
            assertEquals(1, phone.currentMediaItemIndex)
            assertEquals(names - names[2], (0 until phone.mediaItemCount).map { phone.getMediaItemAt(it).mediaId.substringBefore('0') })
        }
    }

    @Test fun deferredEditSurvivesAFailedFirstRefresh() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, arrived = false,
    ) {
        ma.failFirstFullRead = true
        player.addMediaItem(2, song("x", USER))
        val expected = listOf("a", "b", "x", "c")
        waitUntil { ma.songs() == expected && shown() == expected }
        assertTrue(!ma.failFirstFullRead)
        assertEquals(expected, ma.songs())
        val phone = takeBack()
        assertEquals(expected, (0 until phone.mediaItemCount).map { phone.getMediaItemAt(it).mediaId.substringBefore('0') })
    }

    @Test fun takeBackEditsEvenIfTheSpeakerDroppedASong() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT, arrived = false,
    ) {
        ma.dropLast = true
        waitUntil { shown() == listOf("a", "b", "c") }
        assertEquals(listOf("a", "b", "c"), shown())
        player.removeMediaItem(1)
        waitUntil { ma.songs() == listOf("a", "c") && shown() == ma.songs() }
        val phone = takeBack()
        assertEquals(listOf("a", "c", "d"), phone.names())
    }

    private fun Player.names() = (0 until mediaItemCount).map { getMediaItemAt(it).mediaId.substringBefore('0') }

    @Test fun phoneOnlyAndFailedPreparationKeepTheirPlaces() = casting(
        "a" to CONTEXT, "tg:private" to USER, "subsonic:missing" to CONTEXT, "d" to AUTOPLAY, arrived = false,
    ) {
        waitUntil { shown() == listOf("a", "d") }
        tap(1)
        waitUntil { player.currentMediaItemIndex == 1 }
        val phone = takeBack()
        assertEquals(listOf("a", "tg:private", "subsonic:missing", "d"), phone.names())
        assertEquals(3, phone.currentMediaItemIndex)
        assertEquals(USER, phone.getMediaItemAt(1).queueTier)
        // Once played on the phone it is again subject to the normal repeat-all cleanup.
        phone.seekToDefaultPosition(1)
        ShadowLooper.idleMainLooper()
        phone.seekToDefaultPosition(3)
        waitUntil { phone.mediaItemCount == 3 }
        assertEquals(listOf("a", "subsonic:missing", "d"), phone.names())
    }

    @Test fun refusedBatchStaysOnThePhone() = casting(
        "a" to CONTEXT, "b" to USER, "c" to AUTOPLAY, arrived = false,
    ) {
        ma.refuseBatch = true
        waitUntil { ma.sent("player_queues/play_media") >= 2 && shown() == listOf("a") }
        assertEquals(listOf("a", "b", "c"), takeBack().names())
    }

    @Test fun removedPhoneOnlySongDoesNotReturn() = casting(
        "a" to CONTEXT, "tg:skipped" to CONTEXT, "c" to CONTEXT, arrived = false,
    ) {
        player.removeMediaItem(1)
        waitUntil { ma.songs() == listOf("a", "c") && shown() == ma.songs() }
        assertEquals(listOf("a", "c"), takeBack().names())
    }

    @Test fun skippedSongFollowsTheNearestRemainingPredecessor() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "tg:private" to USER, "d" to CONTEXT, arrived = false,
    ) {
        waitUntil { shown() == listOf("a", "b", "d") }
        player.removeMediaItem(1)
        waitUntil { ma.songs() == listOf("a", "d") && shown() == ma.songs() }
        assertEquals(listOf("a", "tg:private", "d"), takeBack().names())
    }

    @Test fun insertBeforeMissingRowUsesNextSpeakerRow() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "tg:skipped" to USER, "c" to CONTEXT, arrived = false,
    ) {
        player.addMediaItem(2, song("x", USER))
        waitUntil { ma.songs() == listOf("a", "b", "x", "c") }
        assertEquals(listOf("a", "b", "x", "c"), ma.songs())
        settle()
        assertEquals(listOf("a", "b", "x", "tg:skipped", "c"), returnedNames())
    }

    @Test fun insertBeforeARowInAPagedQueue() = casting("a" to CONTEXT, "b" to CONTEXT) {
        ma.extendQueue(900, playingAt = 250)
        waitUntil { player.mediaItemCount == 500 && player.currentMediaItemIndex == 100 }
        assertEquals(500, player.mediaItemCount)
        assertEquals(100, player.currentMediaItemIndex)
        val anchor = ma.items[253]
        player.addMediaItems(103, listOf(song("x", USER), song("y", USER)))
        waitUntil { ma.items.size == 902 && ma.items[255] == anchor }
        assertEquals(anchor, ma.items[255])
        assertEquals(listOf("x", "y"), ma.songs().slice(253..254))
        assertEquals(2, ma.sent("player_queues/move_item"))
    }

    @Test fun insertBeforeFirstDuplicateAfterASkippedSong() = casting(
        "a" to CONTEXT, "b" to CONTEXT, "c" to USER, "c" to AUTOPLAY, "d" to CONTEXT, arrived = false,
    ) {
        ma.dropFirst = true
        player.addMediaItem(2, song("x", USER))
        val expected = listOf("a", "x", "c", "c", "d")
        waitUntil { ma.songs() == expected && shown() == expected }
        assertEquals(expected, ma.songs())
        assertEquals(USER, tierShown(2))
        assertEquals(AUTOPLAY, tierShown(3))
    }

    @Test fun removeOnlyTheSecondDuplicateDuringHandoff() = casting(
        "a" to CONTEXT, "b" to USER, "b" to AUTOPLAY, "c" to CONTEXT, arrived = false,
    ) {
        player.removeMediaItem(2)
        waitUntil { ma.songs() == listOf("a", "b", "c") }
        assertEquals(listOf("q0", "q1", "q3"), ma.items.map { it.id })
    }

    @Test fun aMissingDuplicateIsNoAnchorButTheNextSongIs() = casting(
        "a" to CONTEXT, "b" to USER, "b" to CONTEXT, "b" to AUTOPLAY, "c" to CONTEXT, arrived = false,
    ) {
        ma.dropFirst = true
        // Index 2 still holds a b, but it is the third copy rather than the intended second: which
        // can't be told, so the song goes before the next one that's certain, not to the very end.
        player.addMediaItem(2, song("x", USER))
        val expected = listOf("a", "b", "b", "x", "c")
        waitUntil { ma.songs() == expected && shown() == expected }
        assertEquals(expected, ma.songs())
    }

    @Test fun insertDuringHandoff() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, arrived = false) {
        player.addMediaItem(2, song("x", USER))
        val expected = listOf("a", "b", "x", "c")
        waitUntil { ma.songs() == expected }
        assertEquals(expected, ma.songs())
        assertEquals(listOf("a"), ma.started)
    }

    @Test fun concurrentAppendDoesNotMoveAnotherClientsSong() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        ma.slow = { if (it == "player_queues/play_media") 400L else 0L }
        player.addMediaItem(2, song("x", USER))
        waitUntil { ma.sent("player_queues/play_media") > 0 }
        ma.items += PretendQueue.Item("other", "ytmusic://track/other")
        waitUntil { ma.items.size == 5 && player.mediaItemCount == 5 }
        assertEquals(listOf("a", "b", "c", "other", "x"), ma.songs())
        assertEquals(0, ma.sent("player_queues/move_item"))
    }

    @Test fun failedAppendDoesNotMoveAnotherClientsMatchingSong() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        ma.competingAppend = true
        player.addMediaItem(2, song("x", USER))
        waitUntil { ma.items.size == 4 && shown() == ma.songs() }
        assertEquals(listOf("a", "b", "c", "x"), ma.songs())
        assertEquals("other", ma.items.last().id)
        assertEquals(0, ma.sent("player_queues/move_item"))
    }

    @Test fun takeBackSecondOccurrence() = casting("a" to CONTEXT, "b" to CONTEXT, "a" to CONTEXT) {
        tap(2)
        waitUntil { ma.current == ma.items[2] }
        assertEquals(2, takeBack().currentMediaItemIndex)
    }

    @Test fun aRowFurtherOn() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT) {
        tap(2)
        // Shown at once, before the speaker has started it.
        assertEquals(2, player.currentMediaItemIndex)
        waitUntil { ma.playing() == "c" }
        settle()
        assertEquals("c", ma.playing())
        assertEquals("started once", listOf("c"), ma.started)
        assertEquals(listOf("a", "b", "c", "d"), ma.songs())
        assertEquals(2, player.currentMediaItemIndex)
        assertTrue(player.isPlaying)
    }

    @Test fun aRowBefore() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        tap(2)
        waitUntil { ma.playing() == "c" }
        settle()
        tap(0)
        waitUntil { ma.playing() == "a" }
        settle()
        assertEquals(listOf("c", "a"), ma.started)
        assertEquals(0, player.currentMediaItemIndex)
    }

    @Test fun aRowWhilePaused() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
        player.pause()
        waitUntil { ma.state == "paused" && !player.playWhenReady }
        settle(200)
        ma.calls.clear()
        tap(1)
        waitUntil { ma.playing() == "b" }
        settle()
        assertEquals("b", ma.playing())
        assertEquals(listOf("b"), ma.started)
        // Starting the song is all it takes.
        assertEquals(1, ma.sent("player_queues/play_index"))
        assertEquals(0, ma.sent("player_queues/play"))
        assertTrue(player.isPlaying)
    }

    /** A song of the autoplay: it becomes the list, and those passed over go. */
    @Test fun anAutoplayRow() = casting("a" to CONTEXT, "b" to AUTOPLAY, "c" to AUTOPLAY, "d" to AUTOPLAY) {
        tap(2)
        waitUntil { ma.playing() == "c" }
        settle()
        assertEquals("c", ma.playing())
        assertEquals("started once", listOf("c"), ma.started)
        assertEquals(listOf("a", "c", "d"), ma.songs())
        assertEquals(listOf("a", "c", "d"), shown())
        assertEquals(1, player.currentMediaItemIndex)
        assertEquals(CONTEXT, tierShown(1))
        // Only what's passed over is taken out, and nothing is sent again.
        assertEquals(1, ma.sent("player_queues/delete_item"))
        assertEquals(0, ma.sent("player_queues/play_media"))
    }

    /** Shown as picked all the while a slow speaker takes to say so. */
    @Test fun anAutoplayRowOnASlowSpeaker() = casting("a" to CONTEXT, "b" to AUTOPLAY, "c" to AUTOPLAY) {
        ma.sayMs = 700
        tap(2)
        waitUntil { ma.started == listOf("c") }
        val deadline = System.currentTimeMillis() + 500
        while (System.currentTimeMillis() < deadline) {
            assertEquals("c", shown()[player.currentMediaItemIndex])
            waitUntil(20) { false }
        }
        assertEquals("still not said", "a", ma.playing())
        waitUntil { ma.playing() == "c" }
        assertEquals("c", shown()[player.currentMediaItemIndex])
        assertEquals(listOf("c"), ma.started)
    }

    @Test fun theNextAutoplayRow() = casting("a" to CONTEXT, "b" to AUTOPLAY, "c" to AUTOPLAY) {
        tap(1)
        waitUntil { ma.playing() == "b" }
        settle()
        assertEquals(listOf("b"), ma.started)
        assertEquals(listOf("a", "b", "c"), ma.songs())
        assertEquals(CONTEXT, tierShown(1))
        assertEquals(AUTOPLAY, tierShown(2))
    }

    /** The last of a long autoplay: those passed over are taken out together, so it doesn't wait for each. */
    @Test fun anAutoplayRowFarDown() = casting(*(listOf("a" to CONTEXT) + ('b'..'m').map { it.toString() to AUTOPLAY }).toTypedArray()) {
        ma.slow = { if (it == "player_queues/delete_item") 150 else 0 }
        tap(12)
        waitUntil { ma.playing() == "m" }
        settle()
        assertEquals(listOf("m"), ma.started)
        assertEquals(listOf("a", "m"), ma.songs())
        assertEquals(11, ma.removingAtOnce.get())
    }

    @Test fun aRowQueuedByHand() = casting("a" to CONTEXT, "u" to USER, "v" to USER, "b" to CONTEXT) {
        tap(2)
        waitUntil { ma.playing() == "v" }
        settle()
        assertEquals(listOf("v"), ma.started)
        assertEquals(listOf("a", "v", "b"), ma.songs())
    }

    /** Past songs queued by hand, which come after it; the moves are made in order, however long each takes. */
    @Test fun aRowPastThoseQueuedByHand() = casting("a" to CONTEXT, "u" to USER, "b" to CONTEXT, "c" to CONTEXT) {
        val moves = AtomicInteger()
        ma.slow = { if (it == "player_queues/move_item" && moves.getAndIncrement() == 0) 300 else 0 }
        tap(3)
        waitUntil { ma.playing() == "c" }
        settle()
        assertEquals(listOf("c"), ma.started)
        assertEquals(listOf("a", "b", "c", "u"), ma.songs())
    }

    /** A change is shown as made until the speaker's list has it: the next command's place in the queue is the one seen. */
    @Test fun aChangeStaysAsShown() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT) {
        player.moveMediaItem(3, 1)
        // Done by the speaker at once, and its list not yet read again: looked at all the while.
        val deadline = System.currentTimeMillis() + 800
        while (System.currentTimeMillis() < deadline) {
            assertEquals(listOf("a", "d", "b", "c"), shown())
            Thread.sleep(2)
            ShadowLooper.idleMainLooper()
        }
        assertEquals(listOf("a", "d", "b", "c"), ma.songs())
        tap(1)
        waitUntil { ma.playing() == "d" }
        assertEquals("d", ma.playing())
    }

    /** Tapped straight after it was added, before the speaker has it. */
    @Test fun aRowJustAdded() = casting("a" to CONTEXT, "b" to CONTEXT) {
        ma.slow = { if (it == "player_queues/play_media") 300 else 0 }
        player.addMediaItem(song("n", CONTEXT))
        assertEquals(0, ma.songs().count { it == "n" })
        tap(2)
        waitUntil { ma.playing() == "n" }
        settle()
        assertEquals(listOf("n"), ma.started)
        assertEquals(listOf("a", "b", "n"), ma.songs())
    }

    /** Taken out straight after it was added. */
    @Test fun aRowJustAddedTakenOut() = casting("a" to CONTEXT, "b" to CONTEXT) {
        ma.slow = { if (it == "player_queues/play_media") 300 else 0 }
        player.addMediaItem(song("n", CONTEXT))
        player.removeMediaItem(2)
        waitUntil { ma.sent("player_queues/delete_item") > 0 }
        settle()
        assertEquals(listOf("a", "b"), ma.songs())
    }

    /** In the first moments of a cast, while the songs are still going over: they go again, from the row tapped. */
    @Test fun aRowWhileTheSongsGoOver() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT, arrived = false) {
        tap(2)
        waitUntil { ma.playing() == "c" && ma.songs().size == 2 }
        settle()
        assertEquals("c", ma.playing())
        assertEquals(listOf("c", "d"), ma.songs())
    }

    @Test fun anAutoplayRowWhileTheSongsGoOver() = casting("a" to CONTEXT, "b" to AUTOPLAY, "c" to AUTOPLAY, "d" to AUTOPLAY, arrived = false) {
        tap(2)
        waitUntil { ma.playing() == "c" && ma.songs().size == 2 }
        settle()
        assertEquals("c", ma.playing())
        assertEquals(listOf("c", "d"), ma.songs())
    }

    @Test fun aRowPastThoseQueuedByHandWhileTheSongsGoOver() = casting("a" to CONTEXT, "u" to USER, "b" to CONTEXT, "c" to CONTEXT, arrived = false) {
        tap(3)
        waitUntil { ma.playing() == "c" && ma.songs().size == 2 }
        settle()
        assertEquals("c", ma.playing())
        assertEquals(listOf("c", "u"), ma.songs())
    }

    /** Taken out while the songs are going over, and nothing tapped: gone here at once, and there when they've arrived. */
    @Test fun aRowTakenOutWhileTheSongsGoOver() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, arrived = false) {
        player.removeMediaItem(1)
        assertEquals(listOf("a", "c"), shown())
        waitUntil { ma.playing() == "a" && ma.songs() == listOf("a", "c") }
        settle()
        assertEquals(listOf("a", "c"), ma.songs())
        assertEquals(listOf("a"), ma.started)
    }

    /** Changes still waiting for the songs to go over were to those; going over again, with the changes in them, they aren't made twice. */
    @Test fun changesAreNotMadeTwice() = casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT, "d" to CONTEXT, "e" to CONTEXT, arrived = false) {
        player.moveMediaItem(4, 3)
        assertEquals(listOf("a", "b", "c", "e", "d"), shown())
        tap(1)
        waitUntil { ma.playing() == "b" && ma.songs().size == 4 }
        settle()
        assertEquals(listOf("b", "c", "e", "d"), ma.songs())
    }

    @Test fun songsAreNotAddedTwice() = casting("a" to CONTEXT, "b" to CONTEXT, arrived = false) {
        player.addMediaItem(song("n", CONTEXT))
        assertEquals(listOf("a", "b", "n"), shown())
        tap(1)
        waitUntil { ma.playing() == "b" && ma.songs().size >= 2 }
        settle()
        assertEquals(listOf("b", "n"), ma.songs())
    }

    /** Added while the songs are going over, and nothing tapped: shown at once, and there when they've arrived. */
    @Test fun aRowAddedWhileTheSongsGoOver() = casting("a" to CONTEXT, "b" to CONTEXT, arrived = false) {
        player.addMediaItem(song("n", CONTEXT))
        assertEquals(listOf("a", "b", "n"), shown())
        waitUntil { ma.songs() == listOf("a", "b", "n") }
        settle()
        assertEquals(listOf("a", "b", "n"), ma.songs())
        assertEquals(listOf("a"), ma.started)
    }

    /** Play, when it's playing, isn't sent: Music Assistant would start the song over. When it's paused, it is. */
    @Test fun playIsOnlySentWhenItsNeeded() = casting("a" to CONTEXT, "b" to CONTEXT) {
        player.play()
        settle(400)
        assertEquals(0, ma.sent("player_queues/play"))
        player.pause()
        waitUntil { ma.state == "paused" }
        player.play()
        waitUntil { ma.state == "playing" }
        settle(400)
        assertEquals(1, ma.sent("player_queues/pause"))
        assertEquals(1, ma.sent("player_queues/play"))
        assertEquals("not started over", emptyList<String>(), ma.started)
        // Paused and played again before the speaker has said it paused: the play still goes.
        ma.calls.clear()
        ma.slow = { if (it == "player_queues/pause") 200 else 0 }
        player.pause()
        player.play()
        waitUntil { ma.sent("player_queues/play") == 1 }
        assertEquals(1, ma.sent("player_queues/play"))
    }

    /** Songs that come through the phone can all be fetched from it, not just a few, however many hand-offs there are. */
    @Test fun everySongSentCanBeFetched() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        CastServer.start(context)
        try {
            val song = File.createTempFile("song", ".m4a").apply { writeBytes(ByteArray(100)) }
            fun publish(inQueue: Boolean = true) = CastServer.publish(CastServer.Source.OnPhone(song, "audio/mp4"), InetAddress.getByName("127.0.0.1"), inQueue)
            fun fetch(url: String) = (URL(url).openConnection() as HttpURLConnection).responseCode
            val urls = (1..MusicAssistantPlayer.HAND_OFF_MAX).map { publish() }
            assertEquals(urls.size, urls.count { fetch(it) == 200 })
            // Several hand-offs later, and a mirrored cast's songs coming and going: the first are still there.
            val later = (1..3 * MusicAssistantPlayer.HAND_OFF_MAX).map { publish() }
            repeat(20) { publish(inQueue = false) }
            assertEquals(200, fetch(urls.first()))
            assertEquals(later.size, later.count { fetch(it) == 200 })
            song.delete()
        } finally {
            CastServer.stop()
        }
    }

    /** The cast ended while songs were still being got ready: logged, not a crash. */
    @Test fun endingTheCastWhileSongsGoOverIsNoCrash() {
        val crashes = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes += e }
        try {
            casting("a" to CONTEXT, "b" to CONTEXT, "c" to CONTEXT) {
                CastServer.stop()
                player.setMediaItems(listOf(song("d", CONTEXT), song("e", CONTEXT)))
                player.addMediaItem(song("f", CONTEXT))
                settle()
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
        assertEquals(emptyList<Throwable>(), crashes)
    }
}
