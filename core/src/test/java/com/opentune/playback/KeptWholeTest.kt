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

    /** Reads [uri] through the song cache; true when it had to be fetched. */
    private fun fetched(uri: Uri): Boolean {
        val song = ByteArray(4_000) { it.toByte() }
        val source = throughSongCache(cache) { ByteArrayDataSource(song) }.createDataSource()
        var read = false
        source.addTransferListener(object : androidx.media3.datasource.TransferListener {
            override fun onTransferInitializing(source: androidx.media3.datasource.DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: androidx.media3.datasource.DataSource, dataSpec: DataSpec, isNetwork: Boolean) { if (source is ByteArrayDataSource) read = true }
            override fun onBytesTransferred(source: androidx.media3.datasource.DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) = Unit
            override fun onTransferEnd(source: androidx.media3.datasource.DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        })
        CacheWriter(source, DataSpec(uri), null, null).cache()
        return read
    }

    @Test fun aFlacASongStartedOnIsReadFromThePhoneByAPlayerPutOnItOutright() {
        val flac = externalStreamUri(id, "addon-key")
        // As it's opened by a song that starts on it (see StartupSelection), and by a mix's second player.
        assertTrue(fetched(flac))
        assertTrue(AudioCache.holdsWhole(cache, cacheKeyOf(flac)!!))
        // As the main player opens it, taking the song over.
        assertFalse(fetched(withoutStartup(flac.buildUpon().appendQueryParameter("startup", "s1").build())))
        // The song's other streams are still their own.
        assertTrue(fetched(externalStreamUri(id, "another-key")))
        assertTrue(fetched(streamUri(id, false)))
    }

    @Test fun anotherQualitysCopyDoesNotCount() {
        play(null)
        assertFalse(AudioCache.holdsWhole(cache, cacheKeyOf(streamUri(id, true))!!))
    }
}
