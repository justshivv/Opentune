package com.opentune.data.lyrics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LyricsMemoryCacheTest {
    private fun plain(text: String) = Lyrics.Plain(text, "Test")
    private fun text(lyrics: Lyrics?) = (lyrics as Lyrics.Plain).text

    @Test fun leastRecentlyUsedEntriesAreDroppedPastTheBound() {
        val cache = LyricsMemoryCache(2)
        cache["a"] = plain("A")
        cache["b"] = plain("B")
        // Reading a counts as use: b became the least recently used.
        assertEquals("A", text(cache["a"]))
        cache["c"] = plain("C")
        assertNull(cache["b"])
        assertNotNull(cache["a"])
        assertEquals("C", text(cache["c"]))
    }

    @Test fun anEntryAlreadyKeptIsNotReplacedByAnOlderCopy() {
        val cache = LyricsMemoryCache(2)
        cache["a"] = plain("new")
        cache.putIfAbsent("a", plain("old"))
        assertEquals("new", text(cache["a"]))
    }

    @Test fun keptKeysAreFoundByPrefixAndEarlierSettings() {
        val cache = LyricsMemoryCache(4)
        cache["song1|180|sources|true|null"] = plain("one")
        cache["song10|180|sources|true|null"] = plain("ten")
        assertTrue(cache.hasKeyStartingWith("song1|"))
        assertFalse(cache.hasKeyStartingWith("song2|"))
        val found = cache.firstByKey { it.startsWith("song1|") && it.contains("|180|") }
        assertEquals("one", text(found))
    }

    @Test fun anEvictedKeyIsReported() {
        val dropped = mutableListOf<String>()
        val cache = LyricsMemoryCache(1) { dropped += it }
        cache["a"] = plain("A")
        cache["b"] = plain("B")
        assertEquals(listOf("a"), dropped)
        assertNull(cache["a"])
        assertNotNull(cache["b"])
    }
}
