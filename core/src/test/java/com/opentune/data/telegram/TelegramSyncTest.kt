package com.opentune.data.telegram

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reading the chats picked: a page at a time, music messages and audio files sent as files, the
 * same file once however often it was posted; later only what's new; a first read cut short goes
 * on where it stopped; new, edited and deleted messages follow as they happen.
 */
class TelegramSyncTest {
    private val saved = TgChat(424242, "Saved Messages", TgChatKind.SAVED)
    private val group = TgChat(-100777, "Band practice", TgChatKind.GROUP)
    private val client = FakeTelegramClient()
    private val store = TelegramStore(null, null)
    private val gone = mutableListOf<TgTrack>()
    private val sync = TelegramSync(client, store, pageSize = 3, onGone = { gone += it })

    private fun library() {
        // Saved Messages: seven songs sent as music, ids 1..7; one more posted again in the group.
        for (i in 1L..7L) client.post(audioMessage(saved.id, i, fileOf(i.toInt(), "u$i"), title = "Song $i", performer = "Ada Example"))
        client.post(audioMessage(group.id, 50, fileOf(3, "u3"), title = "Song 3", performer = "Ada Example"))
        // Files sent as files: a FLAC plays, a WavPack doesn't, a PDF and a playlist aren't music.
        client.post(audioMessage(saved.id, 8, fileOf(8, "u8"), fileName = "02 - Ada Example - Night Bus.flac", mime = "application/octet-stream", isAudio = false))
        client.post(audioMessage(saved.id, 9, fileOf(9, "u9"), fileName = "Live set.wv", mime = "application/octet-stream", isAudio = false))
        client.post(audioMessage(saved.id, 10, fileOf(10, "u10"), fileName = "setlist.pdf", mime = "application/pdf", isAudio = false))
        client.post(audioMessage(saved.id, 11, fileOf(11, "u11"), fileName = "mix.m3u", mime = "audio/x-mpegurl", isAudio = false))
        store.setSources(listOf(saved, group))
    }

    @Test fun firstReadPagesThroughAndKeepsEachFileOnce() = runBlocking {
        library()
        val outcome = sync.sync()
        assertEquals(8, store.tracks.size)
        assertEquals(8, outcome.newSongs)
        assertEquals(1, outcome.copies)
        assertEquals(1, outcome.skipped)
        val twice = store.track("u3")!!
        assertEquals(listOf(saved.id, group.id), twice.refs.map { it.chatId })
        // Seven music messages at three a page: three pages, each from where the last ended.
        val audio = client.searches.filter { it.first == saved.id && it.third == TgFilter.AUDIO }.map { it.second }
        assertEquals(listOf(0L, 5L, 2L), audio)
        val source = store.sources.first { it.chatId == saved.id }
        assertTrue(source.scanned)
        assertEquals(7L, source.audio.newest)
        assertEquals(mapOf("wv" to 1), source.skipped)
        assertTrue(source.syncedAt > 0)
        // The FLAC sent as a file is named after its file until its tags are read.
        val flac = store.track("u8")!!
        assertEquals("Night Bus", flac.info.title)
        assertEquals("Ada Example", flac.info.artist)
        assertEquals(2, flac.info.trackNumber)
    }

    @Test fun laterReadsOnlyLookAtWhatsNew() = runBlocking {
        library()
        sync.sync()
        client.searches.clear()
        client.post(audioMessage(saved.id, 12, fileOf(12, "u12"), title = "Song 12"))
        client.post(audioMessage(saved.id, 13, fileOf(13, "u13"), title = "Song 13"))
        val outcome = sync.sync()
        assertEquals(2, outcome.newSongs)
        // One page each: the new messages, then the newest already known stops it.
        assertEquals(1, client.searches.count { it.first == saved.id && it.third == TgFilter.AUDIO })
        assertEquals(13L, store.sources.first { it.chatId == saved.id }.audio.newest)
        assertEquals(10, store.tracks.size)
    }

    @Test fun aFirstReadCutShortGoesOnWhereItStopped() = runBlocking {
        library()
        client.failAfterPages = 2
        val outcome = sync.sync(only = saved.id)
        assertEquals(1, outcome.failed)
        val mark = store.sources.first { it.chatId == saved.id }.audio
        assertFalse(mark.done)
        assertEquals(2L, mark.resumeFrom)
        client.failAfterPages = null
        client.searches.clear()
        sync.sync(only = saved.id)
        assertEquals(2L, client.searches.first { it.third == TgFilter.AUDIO }.second)
        assertTrue(store.sources.first { it.chatId == saved.id }.scanned)
        assertEquals(7, store.tracks.count { t -> t.refs.any { it.chatId == saved.id && it.messageId <= 7 } })
    }

    @Test fun updatesAddEditAndDelete() = runBlocking {
        library()
        sync.sync()
        // A new song in a picked chat comes in; one in a chat not picked doesn't.
        assertTrue(sync.apply(TgUpdate.NewMessage(audioMessage(saved.id, 20, fileOf(20, "u20"), title = "Fresh"))))
        assertFalse(sync.apply(TgUpdate.NewMessage(audioMessage(-100999, 1, fileOf(21, "u21")))))
        assertEquals("Fresh", store.track("u20")!!.info.title)
        assertNull(store.track("u21"))
        // The copy in the group goes; the song stays, from Saved Messages.
        sync.apply(TgUpdate.Deleted(group.id, listOf(50L)))
        assertEquals(listOf(saved.id), store.track("u3")!!.refs.map { it.chatId })
        assertTrue(gone.isEmpty())
        // Its last copy goes: the song goes.
        sync.apply(TgUpdate.Deleted(saved.id, listOf(3L)))
        assertNull(store.track("u3"))
        assertEquals(listOf("u3"), gone.map { it.uniqueId })
        // An edit puts another file in a message: the song follows the file.
        val media = audioMessage(saved.id, 4, fileOf(40, "u40"), title = "Replaced").media
        sync.apply(TgUpdate.ContentChanged(saved.id, 4, media))
        assertNull(store.track("u4"))
        assertEquals("Replaced", store.trackAt(saved.id, 4)!!.info.title)
        // An edit that takes the music away removes it.
        sync.apply(TgUpdate.ContentChanged(saved.id, 5, null))
        assertNull(store.track("u5"))
    }

    @Test fun aNewMessageDoesntHideOnesMissedBefore() = runBlocking {
        library()
        sync.sync()
        // 14 arrived as an update; 13 was posted while the app was closed.
        client.post(audioMessage(saved.id, 13, fileOf(13, "u13")))
        client.post(audioMessage(saved.id, 14, fileOf(14, "u14")))
        sync.apply(TgUpdate.NewMessage(audioMessage(saved.id, 14, fileOf(14, "u14"))))
        sync.sync()
        assertTrue(store.track("u13") != null)
    }

    @Test fun aFullReadDropsCopiesNoLongerThere() = runBlocking {
        library()
        sync.sync()
        client.delete(saved.id, 6)
        client.delete(group.id, 50)
        val outcome = sync.sync(full = true)
        assertEquals(1, outcome.removed)
        assertNull(store.track("u6"))
        assertEquals(1, store.track("u3")!!.refs.size)
    }

    @Test fun droppingASourceTakesItsSongs() = runBlocking {
        library()
        sync.sync()
        val dropped = store.setSources(listOf(group))
        assertEquals(7, dropped.size) // u3 stays: the group has it too
        assertEquals(listOf("u3"), store.tracks.map { it.uniqueId })
        assertNotEquals(0, store.sources.single().audio.newest)
    }

    @Test fun aChatUnpickedWhileItsReadLeavesNothingBehind() = runBlocking {
        library()
        client.onSearch = { if (client.searches.size == 2) store.setSources(listOf(group)) }
        sync.sync()
        assertEquals(listOf(group.id), store.sources.map { it.chatId })
        assertEquals(listOf("u3"), store.tracks.map { it.uniqueId })
    }
}
