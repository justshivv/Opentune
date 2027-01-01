package com.opentune.data.addons

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.model.Song
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AddonResolverTest {
    @Test fun failureDiagnosticsKeepVerificationDistinctAndDoNotLeakPrivateUrls() {
        assertEquals("OpenTune device verification failed", AddonResolver.failureDescription("searching catalogue",
            FirstPartyAddonAuth.VerificationFailure("OpenTune device verification failed")))
        assertEquals("checking audio header: connection timed out", AddonResolver.failureDescription("checking audio header", java.net.SocketTimeoutException("https://private.example/token")))
        assertEquals("resolving audio: connection timed out", AddonResolver.failureDescription("resolving audio", java.io.InterruptedIOException("timeout")))
        assertEquals("searching catalogue: rate limited; retry in 12s", AddonResolver.failureDescription("searching catalogue", AddonHttp.Failure(429, 12)))
        assertEquals("resolving audio: No CD-quality FLAC version of this track is available. Try Hi-Res or Auto quality.",
            AddonResolver.failureDescription("resolving audio", AddonHttp.Failure(404, code = "ceiling_lossless", serverMessage = "raw server words")))
        assertEquals("resolving audio: the add-on's own sentence",
            AddonResolver.failureDescription("resolving audio", AddonHttp.Failure(500, code = "some_future_code", serverMessage = "the add-on's own sentence")))
        assertEquals("resolving audio: invalid JSON response", AddonResolver.failureDescription("resolving audio", org.json.JSONException("private query token")))
        val badUrl = assertThrows(AddonStreamException::class.java) {
            AddonProtocol.stream("""{"url":"https://user:secret@private.example/file?token=secret","quality":"LOSSLESS"}""")
        }
        assertEquals("resolving audio: missing or invalid HTTPS audio URL", AddonResolver.failureDescription("resolving audio", badUrl))
        assertEquals("resolving audio: missing or unsupported audio codec", AddonResolver.failureDescription("resolving audio", AddonStreamException(AddonStreamError.UNSUPPORTED_CODEC)))
    }

    private val song = Song(videoId = "test-song", title = "Wo Noor", artist = "AP Dhillon", thumbnailUrl = null)
    // Add-ons are asked at once, from several threads.
    private val calls: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    @Before fun setup() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        context.getSharedPreferences("audio_addons", 0).edit().clear().commit()
        AddonStore.init(context); AddonStore.outputAllowed = { false }; AddonStore.onChanged = {}; AddonResolver.retry()
    }
    private fun add(name: String, downloads: Boolean = true, gated: Boolean = false) =
        AddonStore.add("https://$name.example/", AddonManifest(name, name, "1", downloads, gated))
    private fun client(base: String) = AddonClient(base, { url ->
        calls += url
        val name = AddonProtocol.url(base).host.substringBefore('.')
        when {
            "manifest.json" in url -> """{"id":"$name","name":"$name","version":"1"}"""
            "/search" in url -> """{"tracks":[{"id":"wrong","title":"Different Song","artist":"AP Dhillon","duration":180},{"id":"right","title":"Wo Noor","artist":"AP Dhillon","duration":180}]}"""
            name == "bad" -> throw AddonHttp.Failure(503)
            else -> """{"url":"https://cdn.example/file","codec":"flac","bitDepth":24,"sampleRate":96000}"""
        }
    })
    private suspend fun resolve(download: Boolean = false): AddonStream? = AddonResolver.resolve(song, 180000, download,
        clientFor = ::client, probe = { _, _, _ -> ByteArray(42).apply {
            "fLaC".toByteArray().copyInto(this); this[4] = 0x80.toByte(); this[7] = 34
            val packed = (44100L shl 44) or (1L shl 41) or (15L shl 36) or (44100L * 180)
            for (i in 0..7) this[18+i] = (packed ushr (56-i*8)).toByte()
        } })
    @Test fun followsPriorityFallsBackAndRejectsUnrelatedRecording() = runBlocking {
        add("bad"); add("good"); add("last")
        val result = resolve()!!
        // Every add-on is asked at once; of equal quality, the higher in the order wins.
        assertEquals("good", result.provider)
        assertEquals(16, result.bits); assertEquals(44100, result.sampleRate)
        assertFalse(calls.any { "/wrong" in it })
        assertTrue(calls.any { "bad.example" in it } && calls.any { "last.example" in it })
        calls.clear(); AddonStore.move(AddonStore.addons.value.last().key, -2)
        assertEquals("last", resolve()!!.provider)
    }

    @Test fun verifiesFlacFromOnlyItsStreamInfoHeader() = runBlocking {
        add("precise")
        val sizes = mutableListOf<Int>()
        val result = AddonResolver.resolve(song, 180000, clientFor = ::client,
            probe = { _, size, prefix ->
                assertTrue(prefix)
                sizes += size
                header(24, 96_000).copyOf(size)
            })!!
        assertEquals(listOf(42), sizes)
        assertEquals(24, result.bits)
        assertEquals(96_000, result.sampleRate)
    }
    @Test fun disabledGatedAndStreamingOnlySourcesReceiveNoDownloadRequests() = runBlocking {
        add("disabled"); AddonStore.enable(AddonStore.addons.value.first().key, false)
        add("gated", gated = true); add("streaming", downloads = false); add("good")
        assertEquals("good", resolve(download = true)!!.provider)
        assertTrue(calls.all { "good.example" in it })
    }
    @Test fun playbackFailureMovesToNextSource() = runBlocking {
        add("first"); add("second")
        val first = resolve()!!
        AddonResolver.failed(first.addonId, song.videoId)
        calls.clear()
        assertEquals("second", resolve()!!.provider)
        assertTrue(calls.all { "second.example" in it })
    }

    /** A FLAC header for [bits]-bit, [rate] Hz stereo, three minutes long. */
    private fun header(bits: Int, rate: Long, seconds: Int = 180) = ByteArray(42).apply {
        "fLaC".toByteArray().copyInto(this); this[4] = 0x80.toByte(); this[7] = 34
        val packed = (rate shl 44) or (1L shl 41) or ((bits - 1).toLong() shl 36) or (rate * seconds)
        for (i in 0..7) this[18 + i] = (packed ushr (56 - i * 8)).toByte()
    }

    @Test fun qualityOnlyStreamIsMeasuredBeforeItCanUpgradePlayback() = runBlocking {
        add("qobuz")
        val client = AddonClient("https://qobuz.example/", { url ->
            when {
                "manifest.json" in url -> """{"id":"qobuz","name":"Qobuz","allowDownloads":0,"settings":[{"key":"quality","default":"lossless","options":[{"value":"lossless"},{"value":"high"}]}]}"""
                "/search" in url -> """{"tracks":[{"id":"opaque-id","title":"Wo Noor","artist":"AP Dhillon","duration":180,"format":"flac","audioQuality":"LOSSLESS"}]}"""
                else -> {
                    assertTrue(url.contains("quality=lossless"))
                    """{"url":"https://cdn.example/file","manifest":"none","encrypted":false,"quality":"LOSSLESS"}"""
                }
            }
        })
        val lines = mutableListOf<String>()
        val result = AddonResolver.resolve(song, 180000, clientFor = { client }, report = { lines += it },
            probe = { _, _, _ -> header(24, 44_100) })!!
        assertEquals(24, result.bits); assertEquals(44100, result.sampleRate)
        assertEquals("opaque-id", result.trackId)
        assertTrue(lines.contains("Qobuz: verified FLAC"))
        // A label cannot make HTML, lossy bytes, or the wrong recording eligible for an upgrade.
        assertNull(AddonResolver.resolve(song, 180000, clientFor = { client },
            probe = { _, _, _ -> "<html>not audio</html>".toByteArray() }))
        assertNull(AddonResolver.resolve(song, 180000, clientFor = { client },
            probe = { _, _, _ -> header(24, 44_100, seconds = 210) }))
        // Refreshing the manifest must also preserve its streaming-only policy.
        assertNull(AddonResolver.resolve(song, 180000, download = true, clientFor = { error("Streaming-only source must not be requested") }))
    }

    @Test fun aSlowerBetterAnswerIsNotCutOffButComesLate() = runBlocking {
        add("fast"); add("slow")
        fun named(base: String) = AddonClient(base, { url ->
            val name = AddonProtocol.url(base).host.substringBefore('.')
            when {
                "manifest.json" in url -> """{"id":"$name","name":"$name","version":"1"}"""
                "/search" in url -> """{"tracks":[{"id":"right","title":"Wo Noor","artist":"AP Dhillon","duration":180}]}"""
                else -> """{"url":"https://cdn.example/$name","codec":"flac"}"""
            }
        })
        val late = kotlinx.coroutines.CompletableDeferred<AddonStream>()
        val result = AddonResolver.resolve(song, 180000, clientFor = ::named, late = { late.complete(it) },
            probe = { url, _, _ -> if ("slow" in url) { kotlinx.coroutines.delay(4_000); header(24, 96_000) } else header(16, 44_100) })!!
        // The quick one plays first, without waiting the slow one out...
        assertEquals("fast", result.provider)
        // ...and the slow one's better file still arrives, to switch to.
        val better = kotlinx.coroutines.withTimeout(10_000) { late.await() }
        assertEquals("slow", better.provider)
        assertEquals(24, better.bits); assertEquals(96000, better.sampleRate)
    }

    @Test fun aSlowerWorseAnswerStillComesLateToFallBackOn() = runBlocking {
        add("fast"); add("slow")
        fun named(base: String) = AddonClient(base, { url ->
            val name = AddonProtocol.url(base).host.substringBefore('.')
            when {
                "manifest.json" in url -> """{"id":"$name","name":"$name","version":"1"}"""
                "/search" in url -> """{"tracks":[{"id":"right","title":"Wo Noor","artist":"AP Dhillon","duration":180}]}"""
                else -> """{"url":"https://cdn.example/$name","codec":"flac"}"""
            }
        })
        val late = kotlinx.coroutines.CompletableDeferred<AddonStream>()
        val started = System.nanoTime()
        val result = AddonResolver.resolve(song, 180000, clientFor = ::named, late = { late.complete(it) },
            probe = { url, _, _ -> if ("slow" in url) { kotlinx.coroutines.delay(1_500); header(16, 44_100) } else header(24, 96_000) })!!
        // The first verified file is handed over at once, not after the others had their say...
        assertEquals("fast", result.provider)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_200)
        // ...and the slower one, though not better, still arrives as a fallback.
        assertEquals("slow", kotlinx.coroutines.withTimeout(10_000) { late.await() }.provider)
    }

    @Test fun eachSourceSaysWhetherItAnsweredOrErredAndAnsweredOnesCanBeLeftOut() = runBlocking {
        add("bad"); add("good")
        val heard = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        val first = AddonResolver.resolveAll(song, 180000, clientFor = ::client, settled = { key, erred -> heard[key] = erred },
            probe = { _, _, _ -> header(16, 44_100) })
        assertEquals("good", first.single().provider)
        val (bad, good) = AddonStore.addons.value.map { it.key }
        // The 503 is an error to ask again about; the verified file is an answer.
        kotlinx.coroutines.withTimeout(5_000) { while (heard.size < 2) kotlinx.coroutines.delay(10) }
        assertEquals(true, heard[bad]); assertEquals(false, heard[good])
        // Asked again, the one that answered is left alone: only the one that erred is asked.
        calls.clear()
        assertTrue(AddonResolver.resolveAll(song, 180000, clientFor = ::client, skip = setOf(good),
            probe = { _, _, _ -> header(16, 44_100) }).isEmpty())
        assertTrue(calls.isNotEmpty() && calls.all { "bad.example" in it })
    }

    @Test fun aRateLimitedSourceIsNotAskedAgainUntilItsWaitIsOver() = runBlocking {
        add("limited"); add("good")
        fun named(base: String) = AddonClient(base, { url ->
            calls += url
            val name = AddonProtocol.url(base).host.substringBefore('.')
            when {
                "manifest.json" in url -> """{"id":"$name","name":"$name","version":"1"}"""
                name == "limited" -> throw AddonHttp.Failure(429, 60)
                "/search" in url -> """{"tracks":[{"id":"right","title":"Wo Noor","artist":"AP Dhillon","duration":180}]}"""
                else -> """{"url":"https://cdn.example/$name","codec":"flac"}"""
            }
        })
        val heard = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        assertEquals("good", AddonResolver.resolve(song, 180000, clientFor = ::named, probe = { _, _, _ -> header(16, 44_100) })!!.provider)
        calls.clear()
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        AddonResolver.resolveAll(song, 180000, clientFor = ::named, report = { lines += it }, settled = { key, erred -> heard[key] = erred },
            probe = { _, _, _ -> header(16, 44_100) })
        // Nothing went to it, yet it still counts as an error to come back to.
        assertFalse(calls.any { "limited.example" in it })
        assertTrue(lines.any { it.startsWith("limited: rate limited; asked again in") })
        assertEquals(true, heard[AddonStore.addons.value.first().key])
    }

    @Test fun aBrokenLinkIsRenewedByTrackIdAndItsSourceIsAskedAgainNotWrittenOff() = runBlocking {
        add("only")
        var links = 0
        val client = AddonClient("https://only.example/", { url ->
            calls += url
            when {
                "manifest.json" in url -> """{"id":"only","name":"only","version":"1"}"""
                "/search" in url -> """{"tracks":[{"id":"right","title":"Wo Noor","artist":"AP Dhillon","duration":180}]}"""
                else -> """{"url":"https://cdn.example/${++links}","codec":"flac"}"""
            }
        })
        val first = AddonResolver.resolveAll(song, 180000, clientFor = { client }, probe = { _, _, _ -> header(16, 44_100) }).single()
        assertEquals("right", first.trackId)
        val key = AddonStore.addons.value.single().key
        // A new link is one stream request for the same track: no search, no new check.
        calls.clear()
        assertEquals("https://cdn.example/2", AddonResolver.freshLink(key, first.trackId, first.tier, song.videoId, clientFor = { client }))
        assertTrue(calls.single().contains("/stream/right"))
        // Its file failed in playback: held for this song a moment, as an error to come back to.
        AddonResolver.failed(key, song.videoId)
        val heard = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        assertTrue(AddonResolver.resolveAll(song, 180000, clientFor = { client }, settled = { k, erred -> heard[k] = erred },
            probe = { _, _, _ -> header(16, 44_100) }).isEmpty())
        assertEquals(true, heard[key])
        // Another song isn't held at all.
        val other = song.copy(videoId = "other-song")
        assertEquals("only", AddonResolver.resolve(other, 180000, clientFor = { client }, probe = { _, _, _ -> header(16, 44_100) })!!.provider)
    }

    @Test fun bestAvailableComparesSourcesAndKeepsPriorityForTies() = runBlocking {
        add("first"); add("second")
        val result = AddonResolver.resolve(song, 180000, bestAvailable = true, clientFor = ::client,
            probe = { _, _, _ -> ByteArray(42).apply {
                "fLaC".toByteArray().copyInto(this); this[4] = 0x80.toByte(); this[7] = 34
                val packed = (44100L shl 44) or (1L shl 41) or (15L shl 36) or (44100L * 180)
                for (i in 0..7) this[18+i] = (packed ushr (56-i*8)).toByte()
            } })!!
        assertEquals("first", result.provider)
        assertTrue(calls.any { "second.example" in it })
    }

    @Test fun aPausedAddonIsLeftAloneForEverySong() {
        assertFalse(AddonResolver.notePaused("paused-test", AddonHttp.Failure(503)))
        assertFalse(AddonResolver.paused("paused-test"))
        assertTrue(AddonResolver.notePaused("paused-test", AddonHttp.Failure(503, 21_600, paused = true)))
        assertTrue(AddonResolver.paused("paused-test"))
        assertFalse(AddonResolver.paused("another"))
    }

    /**
     * The shape that played in BitChord and not here: a YouTube title with the film in it and one
     * singer credited, against a catalogue listing the plain title, both singers and a master a
     * few seconds longer, served as a FLAC with an ID3 tag in front.
     */
    @Test fun aPackagedTitleAndPartialCreditFindTheTaggedFlac() = runBlocking {
        add("unified")
        val searched = mutableListOf<String>()
        val packaged = Song(videoId = "paniyon", title = "Paniyon Sa (From \"Satyamev Jayate\")", artist = "Atif Aslam", thumbnailUrl = null)
        val client = AddonClient("https://unified.example/", { url ->
            when {
                "manifest.json" in url -> """{"id":"unified","name":"Unified","version":"1"}"""
                "/search" in url -> {
                    searched += url.toHttpUrl().queryParameter("q").orEmpty()
                    """{"tracks":[{"id":"paniyon","title":"Paniyon Sa","artist":"Atif Aslam, Tulsi Kumar","album":"Satyamev Jayate","duration":249}]}"""
                }
                else -> """{"url":"https://cdn.example/paniyon.flac","quality":"LOSSLESS"}"""
            }
        })
        val tag = ByteArray(1_010).apply { "ID3".toByteArray().copyInto(this); this[3] = 4; this[8] = 7; this[9] = 0x68 } // 1000-byte body
        val file = tag + header(24, 48_000, seconds = 249)
        val lines = mutableListOf<String>()
        val result = AddonResolver.resolve(packaged, 245_000, clientFor = { client }, report = { lines += it },
            probe = { _, size, _ -> file.copyOf(minOf(size, file.size)) })
        assertNotNull(lines.joinToString("\n"), result)
        assertEquals(24, result!!.bits); assertEquals(48_000, result.sampleRate)
        assertEquals("paniyon sa atif aslam", searched.first())
        assertTrue(lines.contains("Unified: verified FLAC"))
    }

    /** An add-on with a Dolby quality: Atmos when asked for it, FLAC otherwise. */
    private fun dolbyClient(base: String) = AddonClient(base, { url ->
        calls += url
        val name = AddonProtocol.url(base).host.substringBefore('.')
        when {
            "manifest.json" in url -> """{"id":"$name","name":"$name","version":"1","settings":[{"key":"quality","default":"LOSSLESS","options":[{"value":"HI_RES_LOSSLESS"},{"value":"LOSSLESS"},{"value":"DOLBY_ATMOS"}]}]}"""
            "/search" in url -> """{"tracks":[{"id":"right","title":"Wo Noor","artist":"AP Dhillon","duration":180}]}"""
            "DOLBY_ATMOS" in url -> """{"url":"https://cdn.example/atmos.mp4","codec":"eac3-joc"}"""
            else -> """{"url":"https://cdn.example/file.flac","codec":"flac"}"""
        }
    })
    private val eac3 = byteArrayOf(0x0b, 0x77) + ByteArray(62)
    private suspend fun resolveDolby(wanted: Boolean, download: Boolean = false, dolbyBytes: ByteArray = eac3): AddonStream? =
        AddonResolver.resolve(song, 180000, download, clientFor = ::dolbyClient,
            probe = { url, size, _ -> if ("atmos" in url) dolbyBytes.copyOf(minOf(size, dolbyBytes.size)) else header(24, 96_000).copyOf(size) },
            dolby = { wanted })

    @Test fun dolbyIsAskedForAndPlayedOnlyWhenWanted() = runBlocking {
        add("atmos")
        val dolby = resolveDolby(wanted = true)!!
        assertEquals("eac3-joc", dolby.codec)
        assertEquals("DOLBY_ATMOS", dolby.tier)
        calls.clear()
        val flac = resolveDolby(wanted = false)!!
        assertEquals("flac", flac.codec)
        assertFalse(calls.any { "DOLBY_ATMOS" in it })
    }

    @Test fun downloadsNeverTakeDolby() = runBlocking {
        add("atmos")
        assertEquals("flac", resolveDolby(wanted = true, download = true)!!.codec)
        assertFalse(calls.any { "DOLBY_ATMOS" in it })
    }

    @Test fun aFileThatIsNotDolbyFallsBackToLossless() = runBlocking {
        add("atmos")
        val result = resolveDolby(wanted = true, dolbyBytes = "<html>gone</html>".toByteArray())!!
        assertTrue(calls.any { "DOLBY_ATMOS" in it })
        assertEquals("flac", result.codec)
        assertEquals(24, result.bits)
    }

    @Test fun anEncryptedDolbyFileIsRefused() = runBlocking {
        add("atmos")
        val protectedMp4 = byteArrayOf(0, 0, 0, 24) + "ftypmp42".toByteArray() + ByteArray(12) + "moovencasinfec-3".toByteArray()
        assertEquals("flac", resolveDolby(wanted = true, dolbyBytes = protectedMp4)!!.codec)
    }
}
