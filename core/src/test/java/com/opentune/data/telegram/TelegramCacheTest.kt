package com.opentune.data.telegram

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Telegram cache: the limits chosen become TDLib's optimizeStorage request, and a song
 * playing or queued keeps its file through every clearing.
 */
class TelegramCacheTest {
    private val client = FakeTelegramClient()
    private val store = TelegramStore(null, null)
    private val inUse = TelegramInUse()
    private val cache = TelegramCache(client, store, inUse)
    private val mb = TelegramCache.MB

    @Test fun settingsBecomeTheRequest() {
        val two = TelegramCache.request(TelegramCacheSettings(limitMb = 2048, clearAfterDays = 7), listOf(-5L, -9L), now = false)
        assertEquals(2048 * mb, two.sizeBytes)
        assertEquals(7 * 86_400, two.ttlSeconds)
        assertEquals(TelegramCache.IMMUNITY_SECONDS, two.immunitySeconds)
        assertEquals(listOf(-9L, -5L), two.excludeChatIds)
        assertEquals(listOf(TgFileType.AUDIO, TgFileType.DOCUMENT, TgFileType.THUMBNAIL), two.fileTypes)
        val open = TelegramCache.request(TelegramCacheSettings(limitMb = 0, clearAfterDays = 0), emptyList(), now = false)
        assertEquals(TelegramCache.UNLIMITED, open.sizeBytes)
        assertEquals(TelegramCache.NEVER, open.ttlSeconds)
        assertTrue("TDLib takes sizes up to 2^53", open.sizeBytes < (1L shl 53))
        val now = TelegramCache.request(TelegramCacheSettings(), emptyList(), now = true)
        assertEquals(0L, now.sizeBytes)
        assertEquals(0, now.ttlSeconds)
        assertEquals(0, now.immunitySeconds)
    }

    @Test fun noLimitsMeansNothingToDo() = runBlocking {
        store.setCache(TelegramCacheSettings(limitMb = 0, clearAfterDays = 0))
        assertNull(cache.enforce())
        assertTrue(client.storageRequests.isEmpty())
    }

    @Test fun overTheLimitIsMeasured() = runBlocking {
        client.reportedSize = 600 * mb
        assertTrue(cache.overLimit(TelegramCacheSettings(limitMb = 512)))
        assertTrue(!cache.overLimit(TelegramCacheSettings(limitMb = 1024)))
        assertTrue(!cache.overLimit(TelegramCacheSettings(limitMb = 0)))
    }

    private fun twoChats(): Pair<TgFile, TgFile> {
        val playing = client.addFile(1, "u-play", ByteArray(1000))
        val other = client.addFile(2, "u-other", ByteArray(1000))
        val elsewhere = client.addFile(3, "u-elsewhere", ByteArray(1000))
        listOf(audioMessage(-1, 10, playing), audioMessage(-1, 11, other), audioMessage(-2, 20, elsewhere)).forEach { client.post(it); store.add(it) }
        runBlocking { listOf(1, 2, 3).forEach { client.download(it, 0, 0, 1, true) } }
        return playing to other
    }

    @Test fun scheduledRunsLeaveTheChatsOfSongsInUse() = runBlocking {
        twoChats()
        store.setCache(TelegramCacheSettings(limitMb = 512, clearAfterDays = 30))
        inUse.queue(setOf("u-play"))
        cache.enforce()
        val r = client.storageRequests.single()
        assertEquals(listOf(-1L), r.excludeChatIds)
        assertEquals(512 * mb, r.sizeBytes)
        // Nothing in use: nothing left out.
        inUse.queue(emptySet())
        cache.enforce()
        assertEquals(emptyList<Long>(), client.storageRequests.last().excludeChatIds)
    }

    @Test fun clearNowKeepsOnlyWhatsInUse() = runBlocking {
        twoChats()
        inUse.opened("u-play")
        cache.clearNow()
        val r = client.storageRequests.single()
        assertEquals(0L, r.sizeBytes)
        assertEquals(listOf(-1L), r.excludeChatIds)
        // In the chat left out, the file not in use is deleted by itself; the one playing isn't.
        assertEquals(listOf(2), client.deleted.toList())
        assertEquals(1000, client.downloadedBytes(1))
        inUse.closed("u-play")
        assertTrue(inUse.all().isEmpty())
    }
}
