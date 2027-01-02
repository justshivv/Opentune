package com.opentune.data.download

import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RangedFetchTest {
    private val data = Random(7).nextBytes(5 * 1024 * 1024 + 12_345)
    private val ranges = Collections.synchronizedList(mutableListOf<LongRange>())
    private val dropped = AtomicBoolean(false)

    /** A server that answers Range requests from [data]; the second range is cut short once, as a dropped connection would be. */
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val (a, b) = request.header("Range")!!.removePrefix("bytes=").split('-').map { it.toLong() }
        val end = minOf(b, data.size - 1L)
        ranges += a..end
        val body = data.copyOfRange(a.toInt(), end.toInt() + 1)
        val cut = a == RangedFetch.CHUNK && dropped.compareAndSet(false, true)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(206).message("Partial Content")
            .header("Content-Range", "bytes $a-$end/${data.size}")
            .body((if (cut) body.copyOf(body.size / 2) else body).toResponseBody())
            .build()
    }.build()

    @Test fun fetchesTheFileInPlayerSizedRanges() = runBlocking {
        val part = File.createTempFile("ranged", ".part")
        var last = 0f
        RangedFetch.fetch(client, "https://media.invalid/audio?clen=${data.size}", emptyMap(), part) { last = it }
        assertArrayEquals(data, part.readBytes())
        // No range larger than the player's, and the cut one was asked for again.
        assertTrue(ranges.all { it.last - it.first + 1 <= RangedFetch.CHUNK })
        assertTrue(ranges.count { it.first == RangedFetch.CHUNK } >= 2)
        assertTrue(last > 0.9f && last <= 1f)
        part.delete()
        Unit
    }

    @Test fun findsTheSizeWhenTheUrlDoesntSay() = runBlocking {
        dropped.set(true)
        val part = File.createTempFile("ranged", ".part")
        RangedFetch.fetch(client, "https://media.invalid/audio", emptyMap(), part) {}
        assertEquals(data.size.toLong(), part.length())
        assertArrayEquals(data, part.readBytes())
        part.delete()
        Unit
    }
    // YouTube's address stopped working partway, and a new one was asked for.
    @Test fun theSameFileFromANewAddressGoesOnWhereItWas() = runBlocking {
        dropped.set(true)
        val expired = AtomicBoolean(false)
        val expiring = client.newBuilder().apply {
            interceptors().add(0, okhttp3.Interceptor { chain ->
                val second = chain.request().header("Range") != "bytes=0-${RangedFetch.CHUNK - 1}"
                if (second && chain.request().url.host == "old.invalid") {
                    expired.set(true)
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden").body("".toResponseBody()).build()
                } else chain.proceed(chain.request())
            })
        }.build()
        val part = File.createTempFile("ranged", ".part")
        val kept = RangedFetch.Kept()
        fun url(host: String, made: Int) = "https://$host/audio?itag=251&lmt=$made&clen=${data.size}"
        assertTrue(runCatching { RangedFetch.fetch(expiring, url("old.invalid", 1), emptyMap(), part, parallel = 1, kept = kept) {} }.isFailure)
        assertTrue(expired.get())
        assertEquals(RangedFetch.CHUNK, kept.bytes())
        ranges.clear()
        RangedFetch.fetch(expiring, url("new.invalid", 1), emptyMap(), part, kept = kept) {}
        assertArrayEquals(data, part.readBytes())
        assertTrue("what was here isn't asked for again", ranges.none { it.first == 0L })
        // An address that doesn't say which file it is: nothing to go on from.
        val unnamed = RangedFetch.Kept()
        assertTrue(runCatching { RangedFetch.fetch(expiring, "https://old.invalid/audio?clen=${data.size}", emptyMap(), part, parallel = 1, kept = unnamed) {} }.isFailure)
        assertEquals(0L, unnamed.bytes())
        // Another file, though the same size: all of it.
        ranges.clear()
        RangedFetch.fetch(expiring, url("new.invalid", 2), emptyMap(), part, kept = kept) {}
        assertTrue(ranges.any { it.first == 0L })
        part.delete()
        Unit
    }

    // Bytes still come, so nothing times out: YouTube slows an address down to next to nothing.
    @Test fun anAddressThatOnlyTricklesIsGivenUpAndANewOneGoesOn() = runBlocking {
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        kotlin.concurrent.thread(isDaemon = true) {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                kotlin.concurrent.thread(isDaemon = true) {
                    runCatching {
                        socket.use {
                            val lines = it.getInputStream().bufferedReader().lineSequence().takeWhile(String::isNotEmpty).toList()
                            val (a, b) = lines.first { l -> l.startsWith("Range", ignoreCase = true) }.substringAfter("bytes=").split('-').map(String::toInt)
                            val out = it.getOutputStream()
                            out.write("HTTP/1.1 206 Partial Content\r\nConnection: close\r\nContent-Length: ${b - a + 1}\r\nContent-Range: bytes $a-$b/${data.size}\r\n\r\n".toByteArray())
                            if (a == 0) out.write(data, a, b - a + 1)
                            else for (i in a..b) { out.write(data[i].toInt()); out.flush(); Thread.sleep(50) }
                        }
                    }
                }
            }
        }
        val part = File.createTempFile("trickle", ".part")
        val kept = RangedFetch.Kept()
        try {
            val query = "audio?itag=251&lmt=1&clen=${data.size}"
            val failure = kotlinx.coroutines.withTimeoutOrNull(20_000) {
                runCatching {
                    RangedFetch.fetch(OkHttpClient(), "http://127.0.0.1:${server.localPort}/$query", emptyMap(), part, kept = kept, stallSeconds = 2) {}
                }.exceptionOrNull()
            }
            assertTrue("given up: $failure", failure is java.io.IOException)
            assertEquals("what came whole is kept", RangedFetch.CHUNK, kept.bytes())
            dropped.set(true)
            RangedFetch.fetch(client, "https://new.invalid/$query", emptyMap(), part, kept = kept) {}
            assertArrayEquals(data, part.readBytes())
            assertTrue(ranges.none { it.first == 0L })
        } finally { server.close(); part.delete() }
    }

    @Test fun aDownloadIsTriedAgainWhileItGetsFurther() = runBlocking {
        var here = 0L
        var tries = 0
        suspend fun run(vararg gains: Long) = runCatching {
            here = 0L; tries = 0
            goingOn({ here }, waitMs = 0) { here += gains.getOrElse(tries++) { 0L }; if (here < 100) throw java.io.IOException("cut off") }
        }.isSuccess
        assertTrue(run(10, 0, 0, 0, 40, 0, 50))
        assertTrue("nothing here yet", !run(0))
        assertEquals(1, tries)
        assertTrue("stuck", !run(10))
        assertEquals(5, tries)
        assertTrue("begun again as another file, it still gets further", run(60, -50, 10, 10, 10, 10, 50))
    }

    @Test fun aServerWithoutRangesSendsTheWholeFile() = runBlocking {
        // Answers every request, Range or not, with the whole file and a 200, as many add-ons' hosts do.
        val whole = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "audio/flac")
                .body(data.toResponseBody()).build()
        }.build()
        val part = File.createTempFile("ranged", ".part")
        var last = 0f
        RangedFetch.fetch(whole, "https://media.invalid/file.flac", emptyMap(), part) { last = it }
        assertArrayEquals(data, part.readBytes())
        assertTrue(last > 0.9f)
        part.delete()
        Unit
    }

    @Test fun rejectsWrongRangeEvenWhenResponseHasTheExpectedLength() = runBlocking {
        rejectsResponse("bytes 1-16/16", ByteArray(16), "audio/mp4")
    }

    @Test fun rejectsOversizedBodiesBeforeWritingPastTheRange() = runBlocking {
        rejectsResponse("bytes 0-15/16", ByteArray(32), "audio/mp4")
    }

    @Test fun rejectsAnErrorPageReturnedAsPartialContent() = runBlocking {
        rejectsResponse("bytes 0-15/16", ByteArray(16), "text/html")
    }

    @Test fun unknownLengthDownloadStopsWithoutRetryWhenSmartPolicyChanges() = runBlocking {
        var requests = 0
        val whole = OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            val body = object : okhttp3.ResponseBody() {
                override fun contentType(): okhttp3.MediaType? = null
                override fun contentLength() = -1L
                override fun source(): okio.BufferedSource = okio.Buffer().write(data)
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body).build()
        }.build()
        val part = File.createTempFile("smart-policy", ".part")
        try {
            val failure = runCatching {
                RangedFetch.fetch(whole, "https://media.invalid/file.flac", emptyMap(), part) { throw SmartDownloadDeferred() }
            }.exceptionOrNull()
            assertTrue(failure is SmartDownloadDeferred)
            assertEquals("one size probe and one download, without retrying a policy pause", 2, requests)
            assertTrue(!part.exists())
        } finally { part.delete() }
    }

    @Test fun rangedDownloadDoesNotRetryAPolicyPause() = runBlocking {
        val part = File.createTempFile("smart-range-policy", ".part")
        try {
            val failure = runCatching {
                RangedFetch.fetch(client, "https://media.invalid/audio?clen=${data.size}", emptyMap(), part, parallel = 1) {
                    throw SmartDownloadDeferred()
                }
            }.exceptionOrNull()
            assertTrue(failure is SmartDownloadDeferred)
            assertEquals(1, ranges.size)
        } finally { part.delete() }
    }

    private suspend fun rejectsResponse(range: String, bytes: ByteArray, type: String) {
        val bad = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(206).message("Partial")
                .header("Content-Range", range).header("Content-Type", type)
                .body(bytes.toResponseBody()).build()
        }.build()
        val part = File.createTempFile("wrong-range", ".part")
        try {
            val failure = runCatching { RangedFetch.fetch(bad, "https://media.invalid/audio?clen=16", emptyMap(), part) {} }.exceptionOrNull()
            assertTrue(failure is java.io.IOException)
            assertEquals(16L, part.length())
        } finally { part.delete() }
    }

}
