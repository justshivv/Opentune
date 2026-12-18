package com.opentune.data.spotify

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** #261: a song whose search failed was counted as not found, so each import missed different songs. */
class PlaylistImportRetryTest {
    @Test fun aFailedSearchIsAskedAgain() = runBlocking {
        var asks = 0
        val found = PlaylistImport.retrying(listOf(1L, 1L)) {
            asks++
            if (asks < 3) throw IOException("429") else "song"
        }
        assertEquals("song", found)
        assertEquals(3, asks)
    }

    @Test fun noMatchIsAnAnswerAndIsNotAskedAgain() = runBlocking {
        var asks = 0
        val found = PlaylistImport.retrying<String?>(listOf(1L, 1L)) { asks++; null }
        assertNull(found)
        assertEquals(1, asks)
    }

    @Test fun theLastFailureIsThrownAfterEveryWait() = runBlocking {
        var asks = 0
        try {
            PlaylistImport.retrying(listOf(1L, 1L)) { asks++; throw IOException("down $asks") }
            fail("expected the failure")
        } catch (e: IOException) {
            assertEquals("down 3", e.message)
        }
        assertEquals(3, asks)
    }

    @Test fun cancellingIsNotRetried() = runBlocking {
        var asks = 0
        try {
            PlaylistImport.retrying(listOf(1L, 1L)) { asks++; throw CancellationException("stopped") }
            fail("expected the cancellation")
        } catch (e: CancellationException) {
            assertTrue(e.message == "stopped")
        }
        assertEquals(1, asks)
    }
}
