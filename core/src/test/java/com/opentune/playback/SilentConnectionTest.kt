package com.opentune.playback

import android.net.ConnectivityManager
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

    /** A song's request, given up on after 200 ms without a byte, while another server's connection is idle. */
    private fun silentOn(answer: String) = Server(whole).use { other ->
        Server(answer).use { server ->
            leaveOneOpen(other)
            assertThrows(SocketTimeoutException::class.java) {
                songClient(local, silenceMs = 200).newCall(Request.Builder().url("http://rr1---sn-test.googlevideo.com:${server.port}/").build())
                    .execute().use { it.body.string() }
            }
            assertEquals(0, Http.client.connectionPool.connectionCount())
        }
    }

    @Test fun aSongThatGoesSilentPartwayLetsGoOfTheConnections() = silentOn(cutShort)

    @Test fun aRequestThatIsNeverAnsweredLetsGoOfThemToo() = silentOn("")

    @Test fun aServerThatCannotBeReachedLeavesThemAlone() = Server(whole).use { other ->
        leaveOneOpen(other)
        val refusing = local.newBuilder().socketFactory(object : javax.net.SocketFactory() {
            override fun createSocket() = object : Socket() {
                override fun connect(endpoint: java.net.SocketAddress?, timeout: Int) = throw SocketTimeoutException("connect timed out")
            }
            override fun createSocket(host: String?, port: Int) = createSocket()
            override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int) = createSocket()
            override fun createSocket(host: InetAddress?, port: Int) = createSocket()
            override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int) = createSocket()
        }).build()
        assertThrows(SocketTimeoutException::class.java) { refusing.newCall(Request.Builder().url("http://www.youtube.com/").build()).execute() }
        assertEquals(1, Http.client.connectionPool.connectionCount())
    }

    @Test fun aSlowServerElsewhereLeavesThemAlone() = Server(whole).use { other ->
        Server("").use { server ->
            leaveOneOpen(other)
            assertThrows(SocketTimeoutException::class.java) {
                Http.impatient(local, 200) { true }.newCall(Request.Builder().url("http://lyrics.example:${server.port}/").build()).execute()
            }
            // The idle one, and its own.
            assertTrue(Http.client.connectionPool.connectionCount() >= 1)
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
