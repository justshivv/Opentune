package com.opentune.playback

import android.app.Application
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.ByteArrayDataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A song the song cache holds whole needs no stream address: the address warm-up for the songs
 * around the one playing, and the readying of songs on screen, skip it. One only partly kept
 * (the start fetched ahead, a song skipped halfway) still gets its address.
 */
@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KeptWholeTest {
    private lateinit var dir: File
    private lateinit var cache: SimpleCache
    private val id = "aaaaaaaaaa1"
    private val key = cacheKeyOf(streamUri(id, false))!!

    @Before fun open() {
        dir = Files.createTempDirectory("kept").toFile()
        cache = SimpleCache(dir, NoOpCacheEvictor(), StandaloneDatabaseProvider(ApplicationProvider.getApplicationContext()))
    }

    @After fun close() {
        cache.release()
        dir.deleteRecursively()
    }

    /** Reads [length] bytes (all when null) of a 4000-byte song through the cache, as the player does. */
    private fun play(length: Long?) {
        val song = ByteArray(4_000) { it.toByte() }
        val source = CacheDataSource(cache, ByteArrayDataSource(song))
        val spec = DataSpec.Builder().setUri(Uri.parse("opentune://track/$id")).setKey(key)
            .apply { if (length != null) setLength(length) }.build()
        CacheWriter(source, spec, null, null).cache()
    }

    @Test fun aSongPlayedToTheEndIsKeptWhole() {
        play(null)
        assertTrue(AudioCache.holdsWhole(cache, key))
    }

    @Test fun aSongWithOnlyItsStartKeptStillNeedsItsAddress() {
        play(1_000)
        assertFalse(AudioCache.holdsWhole(cache, key))
    }

    @Test fun aSongNeverPlayedIsNotKept() {
        assertFalse(AudioCache.holdsWhole(cache, key))
    }

    @Test fun anotherQualitysCopyDoesNotCount() {
        play(null)
        assertFalse(AudioCache.holdsWhole(cache, cacheKeyOf(streamUri(id, true))!!))
    }
}
