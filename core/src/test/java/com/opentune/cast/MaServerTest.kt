package com.opentune.cast

import android.content.Context
import android.content.ContextWrapper
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.opentune.cast.MaServer.Problem
import com.opentune.cast.MusicAssistantTest.PretendServer
import com.opentune.data.account.FakeSealer
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowLooper

/** Where the Music Assistant token goes: to the server set in Settings, and nowhere else. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, shadows = [MaServerTest.PretendNsd::class])
class MaServerTest {
    /** The Wi-Fi's announcements: whatever is in [announced] is found by a search for it, and resolves as it is. */
    @Implements(NsdManager::class)
    class PretendNsd {
        @Implementation fun discoverServices(type: String, protocol: Int, listener: NsdManager.DiscoveryListener) {
            announced.filter { it.serviceType == type }.forEach(listener::onServiceFound)
        }
        @Implementation fun resolveService(info: NsdServiceInfo, listener: NsdManager.ResolveListener) = listener.onServiceResolved(info)
        @Implementation fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) = Unit

        companion object {
            val announced: MutableList<NsdServiceInfo> = CopyOnWriteArrayList()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val context: Context = object : ContextWrapper(ApplicationProvider.getApplicationContext()) {
        private val nsd = Shadow.newInstanceOf(NsdManager::class.java)
        override fun getSystemService(name: String): Any? = if (name == Context.NSD_SERVICE) nsd else super.getSystemService(name)
        override fun getApplicationContext(): Context = this
    }

    @Before fun clear() {
        Cast.disconnect()
        MaServer.forget()
        MaServer.forgetFound()
        RecentCasts.list.value.forEach { RecentCasts.forget(it.id) }
        PretendNsd.announced.clear()
    }

    @After fun end() {
        scope.cancel()
        clear()
    }

    private fun announce(address: String, port: Int, baseUrl: String? = null) {
        PretendNsd.announced += NsdServiceInfo().apply {
            serviceName = "Music Assistant"
            serviceType = "_mass._tcp"
            @Suppress("DEPRECATION")
            host = InetAddress.getByName(address)
            this.port = port
            baseUrl?.let { setAttribute("base_url", it) }
        }
    }

    private fun waitUntil(ms: Long = 3_000, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < deadline && !check()) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(20)
        }
        ShadowLooper.idleMainLooper()
    }

    /** Long enough for a connection that shouldn't be made to have been. */
    private fun giveItTime() = waitUntil(1_000) { false }

    private fun speakerOn(server: String) = CastTarget(
        "ma:srv1:a", "Kitchen", CastTarget.Kind.MUSIC_ASSISTANT, "127.0.0.1", ma = MaPlayerRef(server, "srv1", "a", "a", null),
    )

    private fun listed() = Cast.devices.value.filter { it.kind == CastTarget.Kind.MUSIC_ASSISTANT }.map { it.name }

    /** With a server set, only it is asked for its players, whatever else announces itself. */
    @Test fun onlyTheServerSetIsAsked() {
        PretendServer("good-token").use { mine ->
            PretendServer("good-token").use { stranger ->
                announce("127.0.0.1", stranger.port)
                saveVerified("127.0.0.1:${mine.port}", "good-token")
                scope.launch { Cast.findServers(context) }
                scope.launch { Cast.findMusicAssistant() }
                waitUntil { listed().size == 2 }
                giveItTime()
                assertEquals(listOf("Kitchen", "Lounge"), listed())
                assertEquals(listOf("good-token"), mine.tokens)
                assertEquals(0, stranger.connections.get())
            }
        }
    }

    /** Servers found are offered before anything is set up, shown as where they lead, and nothing is sent to them. */
    @Test fun serversFoundAreOfferedAndNotSpokenTo() {
        PretendServer("good-token").use { stranger ->
            announce("127.0.0.1", stranger.port)
            announce("127.0.0.1", stranger.port, baseUrl = "http://127.0.0.1:${stranger.port}/")
            announce("127.0.0.1", 1, baseUrl = "https://192.168.1.5@ma.example.com/")
            announce("127.0.0.1", 1, baseUrl = "nonsense://x")
            scope.launch { Cast.findServers(context) }
            waitUntil { MaServer.found.value.size == 2 }
            giveItTime()
            assertEquals(setOf("http://127.0.0.1:${stranger.port}", "https://ma.example.com"), MaServer.found.value.map { it.address }.toSet())
            assertEquals(0, stranger.connections.get())
            // Picked, it's the server set.
            assertNull(MaServer.save("http://127.0.0.1:${stranger.port}", "good-token"))
            assertEquals("good-token", MaServer.tokenFor(stranger.url))
        }
    }

    /** A token isn't kept without the server it's for, one already kept isn't lost to a slip, and another server needs its own. */
    @Test fun aTokenIsNotKeptWithoutItsServer() {
        listOf("", "  ", "my server", "http://", "living_room:8095", "ws://[", "fe80::1:8095", "ftp://192.168.1.5").forEach { typed ->
            assertEquals(typed, Problem.NOT_AN_ADDRESS, MaServer.save(typed, "good-token"))
            assertFalse(typed, MaServer.hasToken.value)
            assertNull(typed, MaServer.address.value)
            assertNull(typed, MaServer.tokenFor(typed))
        }
        // A server with no token is no use: nothing is saved.
        assertEquals(Problem.NEEDS_TOKEN, MaServer.save("192.168.1.5", null))
        assertNull(MaServer.address.value)
        assertNull(MaServer.save("192.168.1.5", "good-token"))
        assertEquals(Problem.NOT_AN_ADDRESS, MaServer.save("my server", "other-token"))
        assertEquals("192.168.1.5", MaServer.address.value)
        assertEquals("good-token", MaServer.tokenFor("http://192.168.1.5:8095/"))
        // The same server written another way keeps it.
        assertTrue(MaServer.keepsToken("HTTP://192.168.1.5:8095/"))
        assertNull(MaServer.save("ws://192.168.1.5:8095/ws", null))
        assertEquals("good-token", MaServer.tokenFor("192.168.1.5"))
        // Another address doesn't: its token has to be typed, and the saved one stays where it was.
        assertFalse(MaServer.keepsToken("192.168.1.6"))
        assertEquals(Problem.NEEDS_TOKEN, MaServer.save("192.168.1.6", null))
        assertEquals("ws://192.168.1.5:8095/ws", MaServer.address.value)
        assertNull(MaServer.tokenFor("192.168.1.6"))
        assertNull(MaServer.save("192.168.1.6", "other-token"))
        assertEquals("other-token", MaServer.tokenFor("192.168.1.6"))
        assertNull(MaServer.tokenFor("192.168.1.5"))
        // Another port is another server.
        assertNull(MaServer.tokenFor("192.168.1.6:9000"))
        MaServer.forget()
        assertNull(MaServer.tokenFor("192.168.1.6"))
    }

    /** Test connection with no token typed sends the saved one only to its own server. */
    @Test fun testingAnotherServerDoesntSendTheSavedToken() {
        PretendServer("good-token").use { mine ->
            PretendServer("good-token").use { stranger ->
                assertNull(MaServer.save(mine.url, "good-token"))
                // Typed in, or picked from those found on the Wi-Fi, with the token left empty.
                val other = runBlocking { MaServer.test("127.0.0.1:${stranger.port}", null) }
                assertTrue(other.isFailure)
                assertEquals(Problem.NEEDS_TOKEN.message, other.exceptionOrNull()?.message)
                giveItTime()
                assertEquals(0, stranger.connections.get())
                // Its own server, however it's written, is sent it.
                val report = runBlocking { MaServer.test("http://127.0.0.1:${mine.port}/", null) }
                assertTrue("$report", report.isSuccess)
                assertEquals(listOf("good-token"), mine.tokens)
                // A token typed for the test goes to the address tested.
                assertTrue(runBlocking { MaServer.test("127.0.0.1:${stranger.port}", "good-token") }.isSuccess)
                assertEquals(listOf("good-token"), stranger.tokens)
            }
        }
    }

    // Arrange an already verified server for tests that count automatic connections.
    private fun saveVerified(url: String, token: String, id: String = "srv1") {
        val report = MaServer.Report("2.10", 0, false, id, MaClient.wsUrl(url))
        assertNull(MaServer.save(url, token, report))
    }

    @Test fun upgradeRequiresAnExplicitTestAndSave() {
        PretendServer("good-token").use { home ->
            assertNull(MaServer.save(home.url, "good-token"))
            runBlocking { repeat(2) { Cast.findMusicAssistant() } }
            assertEquals(0, home.connections.get())
            val failure = signIn(home.url)
            assertTrue(failure is MaException && failure.code == MaClient.WRONG_SERVER)
            assertTrue(home.tokens.isEmpty())
            assertNull(MaServer.serverIdFor(home.url))
            val report = runBlocking { MaServer.test(home.url, null) }.getOrThrow()
            assertNull(MaServer.serverIdFor(home.url))
            assertNull(MaServer.save(home.url, null, report))
            assertEquals(home.serverId, MaServer.serverIdFor(home.url))
            assertNull(signIn(home.url))
            assertEquals(2, home.tokens.size)
        }
    }

    @Test fun incompleteTestsCannotReplaceTheSavedIdentity() {
        PretendServer("good-token").use { home ->
            saveVerified(home.url, "good-token", "original")
            for (reply in listOf("{}", "true", """{"authenticated":"true"}""", """{"authenticated":false}""")) {
                home.authReply = reply
                assertTrue(reply, runBlocking { MaServer.test(home.url, "good-token") }.isFailure)
            }
            assertFalse("players/all" in home.commands)
            home.authReply = """{"authenticated":true}"""
            home.invalidPlayers = true
            assertTrue(runBlocking { MaServer.test(home.url, "good-token") }.isFailure)
            home.invalidPlayers = false
            home.serverId = ""
            assertTrue(runBlocking { MaServer.test(home.url, "good-token") }.isFailure)
            assertNull(MaServer.save(home.url, null))
            assertEquals("original", MaServer.serverIdFor(home.url))
        }
    }

    /** Signs in to the server set, as the cast sheet does; what it fails with, if it does. */
    private fun signIn(address: String): Throwable? {
        val client = MaClient.forServer(address)
        client.retain()
        return try {
            runCatching { runBlocking { client.connect() } }.exceptionOrNull()
        } finally {
            client.release()
        }
    }

    /**
     * The saved address, answered by another server (whatever holds it on hotel Wi-Fi): it isn't
     * sent the token. Back home, the server it was saved with is.
     */
    @Test fun anotherServerAtTheSavedAddressIsntSentTheToken() {
        PretendServer("good-token").use { home ->
            home.serverId = "home"
            saveVerified(home.url, "good-token", "home")
            assertNull(signIn(home.url))
            assertEquals("home", MaServer.serverIdFor(home.url))
            assertEquals(listOf("good-token"), home.tokens)
            // Elsewhere, something else answers at the same address.
            home.serverId = "stranger"
            MaClient.forgetAll()
            val away = signIn(home.url)
            assertTrue("$away", away is MaException && away.code == MaClient.WRONG_SERVER)
            assertEquals(listOf("good-token"), home.tokens)
            // Nor does testing with the saved token send it there; a token typed for the test goes, as asked.
            assertTrue(runBlocking { MaServer.test(home.url, null) }.isFailure)
            assertEquals(listOf("good-token"), home.tokens)
            // Not taken as a refusal: back home, it signs in again.
            home.serverId = "home"
            assertNull(signIn(home.url))
            assertEquals(listOf("good-token", "good-token"), home.tokens)
        }
    }

    /** Tested, then saved: the server that answered the test is the one the token is for, before it's used. */
    @Test fun theServerTestedIsTheOneSaved() {
        PretendServer("good-token").use { home ->
            home.serverId = "home"
            val first = runBlocking { MaServer.test(home.url, "good-token") }.getOrThrow()
            assertNull(MaServer.save("http://127.0.0.1:${home.port}", "good-token", first))
            assertEquals("home", MaServer.serverIdFor(home.url))
            // Set up again, with a new id and token: tested and saved again, the new one is taken.
            home.serverId = "rebuilt"
            val rebuilt = runBlocking { MaServer.test(home.url, "good-token") }.getOrThrow()
            assertNull(MaServer.save(home.url, "good-token", rebuilt))
            assertEquals("rebuilt", MaServer.serverIdFor(home.url))
            // Another address is another server: nothing is known of it until it's seen.
            assertNull(MaServer.save("192.168.1.9", "good-token", rebuilt))
            assertNull(MaServer.serverIdFor("192.168.1.9"))
        }
    }

    /** Plain ws:// is for the home network: a server anywhere else needs wss, and a bare name off it gets wss. */
    @Test fun aServerOffTheHomeNetworkNeedsWss() {
        assertEquals(Problem.NEEDS_WSS, MaServer.save("ws://ma.example.com:8095", "good-token"))
        assertEquals(Problem.NEEDS_WSS, MaServer.save("http://203.0.113.5:8095", "good-token"))
        assertFalse(MaServer.hasToken.value)
        assertNull(MaServer.address.value)
        assertEquals("wss://ma.example.com/ws", MaClient.wsUrl("ma.example.com"))
        assertEquals("wss://ma.example.com:8443/ws", MaClient.wsUrl("ma.example.com:8443"))
        assertNull(MaServer.save("ma.example.com", "good-token"))
        assertEquals("good-token", MaServer.tokenFor("https://ma.example.com/"))
        assertNull(MaServer.save("https://ma.example.com/mass", "good-token"))
        // Tested, it isn't even opened.
        val tested = runBlocking { MaServer.test("ws://203.0.113.5:8095", "good-token") }
        assertEquals(Problem.NEEDS_WSS.message, tested.exceptionOrNull()?.message)
        // Nor by a client made for one some other way.
        val client = MaClient("ws://203.0.113.5:8095/ws", { "good-token" })
        client.retain()
        try {
            val failure = runCatching { runBlocking { client.connect() } }.exceptionOrNull()
            assertTrue("$failure", failure is MaException)
            assertEquals(Problem.NEEDS_WSS.message, client.problem.value)
        } finally {
            client.closeNow()
        }
        // On the home network, ws:// stays as it was.
        assertEquals("ws://homeassistant.local:8095/ws", MaClient.wsUrl("homeassistant.local"))
        assertEquals("ws://192.168.1.5:8095/ws", MaClient.wsUrl("192.168.1.5"))
        assertEquals("wss://homeassistant/ws", MaClient.wsUrl("homeassistant"))
        assertEquals(Problem.NEEDS_WSS, MaServer.save("ws://homeassistant:8095", "good-token"))
        assertNull(MaServer.save("homeassistant.local:8095", "good-token"))
    }

    /** What counts as the home network, read from the address alone. */
    @Test fun homeNetworkAddresses() {
        listOf(
            "192.168.1.5", "10.0.0.2", "172.16.0.1", "172.31.255.255", "127.0.0.1", "169.254.10.1", "localhost",
            "homeassistant.local", "ma.home.arpa", "nas.internal", "server.lan", "[fe80::1]", "[fd12:3456::1]", "[::1]",
        ).forEach { assertTrue(it, MaClient.onHomeNetwork(it)) }
        listOf(
            "8.8.8.8", "203.0.113.5", "172.32.0.1", "192.169.1.1", "11.0.0.1", "ma.example.com", "local.example.com",
            "999.168.1.5", "[2001:db8::1]", "",
            // A name without a dot: Android may look it up under the network's domain, wherever that is.
            "homeassistant", "ma",
            // An address written some other way than a plain dotted quad: a lookup may read it as
            // a public one (8.8.8.8, 8.0.0.1), so it isn't taken as the home network.
            "134744072", "0x08080808", "0x8.0x8.0x8.0x8", "010.0.0.1", "10.1", "192.168.010.5",
        ).forEach { assertFalse(it, MaClient.onHomeNetwork(it)) }
    }

    /** A redirect on the WebSocket upgrade isn't followed: the token doesn't go where it points. */
    @Test fun aRedirectDoesntTakeTheToken() {
        PretendServer("good-token").use { target ->
            val redirector = java.net.ServerSocket(0)
            val asked = AtomicInteger()
            kotlin.concurrent.thread(isDaemon = true) {
                while (!redirector.isClosed) {
                    val s = runCatching { redirector.accept() }.getOrNull() ?: break
                    asked.incrementAndGet()
                    runCatching {
                        val input = s.getInputStream().bufferedReader()
                        while (input.readLine().orEmpty().isNotEmpty()) Unit
                        s.getOutputStream().write("HTTP/1.1 307 Temporary Redirect\r\nLocation: http://127.0.0.1:${target.port}/ws\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        s.getOutputStream().flush()
                    }
                    runCatching { s.close() }
                }
            }
            redirector.use {
                val client = MaClient("ws://127.0.0.1:${redirector.localPort}/ws", { "good-token" }, MaClient.localClient)
                client.retain()
                try {
                    assertTrue(runCatching { runBlocking { client.connect() } }.isFailure)
                } finally {
                    client.closeNow()
                }
                // Asked, maybe again on retrying, and never sent on.
                assertTrue(asked.get() >= 1)
                assertEquals(0, target.connections.get())
                assertEquals(emptyList<String>(), target.tokens)
            }
        }
    }

    /** An address that can't be one fails the test of it, rather than ending the app. */
    @Test fun testingAnAddressThatCantBeReadFails() {
        listOf("", "my server", "http://", "living_room:8095", "ws://[").forEach { typed ->
            assertTrue(typed, runBlocking { MaServer.test(typed, "good-token") }.isFailure)
        }
    }

    /** A recent speaker on a server set before: the new server's token isn't sent to it. */
    @Test fun aSpeakerOnAnotherServerDoesntGetTheToken() {
        PretendServer("new-token").use { old ->
            PretendServer("new-token").use { mine ->
                saveVerified(mine.url, "new-token")
                assertFalse(MaServer.allows(speakerOn(old.url)))
                val stale = speakerOn(old.url)
                Cast.add(stale)
                Cast.connect(context, stale)
                waitUntil { Cast.session.value == null }
                giveItTime()
                assertEquals(0, old.connections.get())
                assertEquals(emptyList<String>(), old.tokens)
                assertNull(Cast.session.value)
                // The server set does, however its address was written.
                val speaker = speakerOn("HTTP://127.0.0.1:${mine.port}/")
                assertTrue(MaServer.allows(speaker))
                Cast.add(speaker)
                Cast.connect(context, speaker)
                // To the end, so what it does when connected is done by the time this is.
                waitUntil { Cast.session.value?.receiver != null || Cast.session.value == null }
                assertEquals(listOf("new-token"), mine.tokens)
                assertEquals(speaker, Cast.session.value?.target)
                assertEquals(listOf(speaker.id), RecentCasts.list.value.map { it.id })
            }
        }
    }

    /** Even asked to connect, a client for a server that isn't the one set has no token to send it. */
    @Test fun aClientForAnotherServerHasNoToken() {
        PretendServer("new-token").use { other ->
            MaServer.save("192.168.1.5", "new-token")
            val client = MaClient.forServer(other.url)
            client.retain()
            try {
                val failure = runCatching { runBlocking { client.connect() } }.exceptionOrNull()
                assertTrue("$failure", failure is MaException && failure.signIn)
                assertEquals(emptyList<String>(), other.tokens)
            } finally {
                client.release()
            }
        }
    }

    /** The server changed while a cast went on, and the old one's connection dropped: it isn't signed in to with the new token. */
    @Test fun reconnectingDoesntSendAnotherServersToken() {
        PretendServer("old-token").use { old ->
            PretendServer("new-token").use { mine ->
                saveVerified(old.url, "old-token")
                val client = MaClient.forServer(old.url)
                client.retain()
                try {
                    runBlocking { client.connect() }
                    MaServer.save(mine.url, "new-token")
                    old.drop()
                    waitUntil(5_000) { old.connections.get() == 2 }
                    giveItTime()
                    assertEquals(2, old.connections.get())
                    assertEquals(listOf("old-token"), old.tokens)
                } finally {
                    client.release()
                }
            }
        }
    }

    /** Players of a server that isn't set any more aren't left in Play on, where they'd stand in for the device itself. */
    @Test fun playersGoWithTheirServer() {
        PretendServer("good-token").use { mine ->
            saveVerified(mine.url, "good-token")
            scope.launch { Cast.findMusicAssistant() }
            waitUntil { listed().size == 2 }
            assertEquals(listOf("Kitchen", "Lounge"), listed())
            // The same server, its address written another way: they stay.
            MaServer.save("127.0.0.1:${mine.port}", null)
            assertEquals(listOf("Kitchen", "Lounge"), listed())
            MaServer.save("192.168.1.5", "good-token")
            assertEquals(emptyList<String>(), listed())
            saveVerified(mine.url, "good-token")
            scope.launch { Cast.findMusicAssistant() }
            waitUntil { listed().size == 2 }
            MaServer.forget()
            assertEquals(emptyList<String>(), listed())
        }
    }

    /** The server changed while the old one was still answering: its players aren't listed. */
    @Test fun playersThatComeTooLateAreLeftOut() {
        PretendServer("good-token").use { old ->
            old.slow = 700
            saveVerified(old.url, "good-token")
            val asking = scope.async { Cast.findMusicAssistant() }
            waitUntil { "players/all" in old.commands }
            MaServer.save("192.168.1.5", "good-token")
            waitUntil { asking.isCompleted }
            assertTrue(asking.isCompleted)
            assertEquals(emptyList<String>(), listed())
        }
    }

    /** Kept on the phone, sealed, and read again when the app starts: the token is still only its server's. */
    @Test fun theTokenIsForItsServerAfterARestart() {
        val prefs = MaServer::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val key = MaServer::class.java.getDeclaredField("key").apply { isAccessible = true }
        val saved = context.getSharedPreferences("music_assistant", Context.MODE_PRIVATE)
        val sealer = FakeSealer()
        fun restart() {
            key.set(MaServer, null)
            MaServer.init(context, sealer)
        }
        try {
            MaServer.init(context, sealer)
            assertNull(MaServer.save("192.168.1.5", "good-token"))
            assertFalse("good-token" in saved.all.toString())
            restart()
            assertTrue(MaServer.hasToken.value)
            assertEquals("192.168.1.5", MaServer.address.value)
            assertEquals("good-token", MaServer.tokenFor("ws://192.168.1.5:8095/ws"))
            assertNull(MaServer.tokenFor("192.168.1.6"))
            // So is the id of the server it was seen with.
            saveVerified("192.168.1.5", "good-token", "home")
            restart()
            assertEquals("home", MaServer.serverIdFor("192.168.1.5"))
            // A new server's token replaces the old one where it's kept, too.
            assertNull(MaServer.save("192.168.1.6", "other-token"))
            restart()
            assertEquals("other-token", MaServer.tokenFor("192.168.1.6"))
            assertNull(MaServer.tokenFor("192.168.1.5"))
            // Kept with no address, as an earlier build could leave it: no server, so no token.
            saved.edit().remove("address").commit()
            restart()
            assertNull(MaServer.address.value)
            assertFalse(MaServer.hasToken.value)
            assertFalse(saved.contains("token"))
            assertEquals(Problem.NEEDS_TOKEN, MaServer.save("192.168.1.7", null))
            assertNull(MaServer.tokenFor("192.168.1.7"))
            // Nor with one that can't be read.
            assertNull(MaServer.save("192.168.1.7", "good-token"))
            saved.edit().putString("address", "my server").commit()
            restart()
            assertNull(MaServer.address.value)
            assertNull(MaServer.tokenFor("my server"))
            // Sealed with a key that's gone (a backup restored on another phone): dropped, not read.
            assertNull(MaServer.save("192.168.1.7", "good-token"))
            sealer.key = 2
            restart()
            assertFalse(MaServer.hasToken.value)
            assertNull(MaServer.tokenFor("192.168.1.7"))
            // Forgotten, the key goes with it.
            sealer.key = 1
            assertNull(MaServer.save("192.168.1.7", "good-token"))
            MaServer.forget()
            assertEquals(1, sealer.forgotten)
            assertTrue(saved.all.isEmpty())
        } finally {
            MaServer.forget()
            prefs.set(MaServer, null)
            MaServer::class.java.getDeclaredField("sealer").apply { isAccessible = true }.set(MaServer, null)
        }
    }
}
