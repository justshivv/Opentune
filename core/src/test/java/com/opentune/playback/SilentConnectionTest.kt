package com.opentune.playback

import android.net.ConnectivityManager
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.opentune.data.DataPolicy
import com.opentune.data.Http
import java.io.Closeable
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import okhttp3.Dns
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

/** Connections that stay open and never answer again: how they're noticed, and let go of. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
@androidx.annotation.OptIn(UnstableApi::class)
class SilentConnectionTest {
    /** Answers each request with [answer] and says nothing more. */
    private class Server(private val answer: String) : Closeable {
        private val socket = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        private val open = CopyOnWriteArrayList<Socket>()
        val port get() = socket.localPort

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val s = socket.accept().also { open += it }
                        thread(isDaemon = true) {
                            runCatching {
                                val lines = s.getInputStream().bufferedReader()
                                while (true) if ((lines.readLine() ?: break).isEmpty()) s.getOutputStream().write(answer.toByteArray())
                            }
                        }
                    }
                }
            }
        }

        override fun close() { socket.close(); open.forEach { it.close() } }
    }

    private val whole = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nhi"
    private val cutShort = "HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nhi"

    private val local = Http.client.newBuilder()
        .dns(object : Dns { override fun lookup(hostname: String) = listOf(InetAddress.getLoopbackAddress()) }).build()

    @Before @After fun empty() = Http.client.connectionPool.evictAll()

    /** Leaves a connection open in the app's pool, as an answered request does. */
    private fun leaveOneOpen(server: Server) {
        Http.client.newCall(Request.Builder().url("http://127.0.0.1:${server.port}/").build()).execute().use { it.body.string() }
        assertEquals(1, Http.client.connectionPool.connectionCount())
    }

    @Test fun anotherNetworkLetsGoOfWhatWasOpenBefore() = Server(whole).use { server ->
        val app = RuntimeEnvironment.getApplication()
        DataPolicy.init(app)
        leaveOneOpen(server)
        val callbacks = shadowOf(app.getSystemService(ConnectivityManager::class.java)).networkCallbacks
        callbacks.forEach { it.onAvailable(ShadowNetwork.newInstance(8)) }
        assertEquals(0, Http.client.connectionPool.connectionCount())
    }

    @Test fun aSongThatGoesSilentPartwayLetsGoOfTheConnections() = Server(whole).use { other ->
        Server(cutShort).use { server ->
            leaveOneOpen(other)
            val source = RefusalReportingDataSource.Factory(OkHttpDataSource.Factory(songClient(local, silenceMs = 200))).createDataSource()
            source.open(DataSpec(Uri.parse("http://rr1---sn-test.googlevideo.com:${server.port}/videoplayback")))
            val e = assertThrows(HttpDataSource.HttpDataSourceException::class.java) {
                val buffer = ByteArray(16)
                while (source.read(buffer, 0, buffer.size) != -1) Unit
            }
            assertTrue("${e.cause}", e.cause is SocketTimeoutException)
            assertEquals(0, Http.client.connectionPool.connectionCount())
            source.close()
        }
    }

    @Test fun aSongThatIsNeverAnsweredLetsGoOfThemToo() = Server(whole).use { other ->
        Server("").use { server ->
            leaveOneOpen(other)
            val source = RefusalReportingDataSource.Factory(OkHttpDataSource.Factory(songClient(local, silenceMs = 200))).createDataSource()
            assertThrows(HttpDataSource.HttpDataSourceException::class.java) {
                source.open(DataSpec(Uri.parse("http://rr1---sn-test.googlevideo.com:${server.port}/videoplayback")))
            }
            assertEquals(0, Http.client.connectionPool.connectionCount())
        }
    }

    @Test fun anotherServerKeepsItsTime() = Server(cutShort).use { server ->
        val client = songClient(local.newBuilder().readTimeout(1_500, java.util.concurrent.TimeUnit.MILLISECONDS).build(), silenceMs = 200)
        fun silentFor(host: String): Long {
            val started = System.nanoTime()
            assertThrows(SocketTimeoutException::class.java) {
                client.newCall(Request.Builder().url("http://$host:${server.port}/").build()).execute().use { it.body.string() }
            }
            return (System.nanoTime() - started) / 1_000_000
        }
        assertTrue(silentFor("rr1---sn-test.googlevideo.com") < 1_400)
        assertTrue(silentFor("addon.example") >= 1_400)
    }
}
