package com.opentune.data

import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What the watch asks of a download: a checksum in the release's list, and nothing without one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UpdaterChecksumTest {
    private val apk = "not really an apk".toByteArray()
    private var sums = ""
    private var fetched = 0
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) runCatching {
                server.accept().use { socket ->
                    val request = socket.getInputStream().bufferedReader()
                    val path = request.readLine().orEmpty()
                    while (!request.readLine().isNullOrEmpty()) Unit
                    val body = if ("SHA256SUMS.txt" in path) sums.toByteArray() else apk.also { fetched++ }
                    socket.getOutputStream().apply {
                        write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        write(body)
                        flush()
                    }
                }
            }
        }
    }

    @After fun stop() = server.close()

    private fun url(name: String) = "http://127.0.0.1:${server.localPort}/$name"
    private val asset get() = UpdateCheck.Asset("NepTune-Wear-v9.apk", url("NepTune-Wear-v9.apk"), apk.size.toLong())
    private fun release(listsSums: Boolean) = UpdateCheck.Release(
        "9", "", "", null, if (listsSums) UpdateCheck.Asset("SHA256SUMS.txt", url("SHA256SUMS.txt"), 0) else null, asset,
    )

    private fun download(listsSums: Boolean) = runBlocking {
        Updater.download(ApplicationProvider.getApplicationContext(), release(listsSums), asset, requireSum = true) {}
    }

    @Test fun aReleaseWithoutChecksumsIsRefusedBeforeDownloading() {
        assertThrows(IOException::class.java) { download(listsSums = false) }
        sums = "abc  some-other.apk\n"
        assertThrows(IOException::class.java) { download(listsSums = true) }
        assertEquals(0, fetched)
    }

    @Test fun aListedFileIsKept() {
        val hash = MessageDigest.getInstance("SHA-256").digest(apk).joinToString("") { "%02x".format(it) }
        sums = "$hash  NepTune-Wear-v9.apk\n"
        assertEquals(apk.size.toLong(), download(listsSums = true).length())
    }
}
