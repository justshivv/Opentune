package com.opentune.cast

import android.content.Context
import android.content.ContextWrapper
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import androidx.test.core.app.ApplicationProvider
import com.opentune.cast.MaServer.Problem
import com.opentune.cast.MusicAssistantTest.PretendServer
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.security.Key
import java.security.KeyStoreSpi
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.spec.AlgorithmParameterSpec
import java.util.Collections
import java.util.Date
import java.util.Enumeration
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.KeyGeneratorSpi
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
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
                assertNull(MaServer.save("127.0.0.1:${mine.port}", "good-token"))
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
                assertNull(MaServer.save(mine.url, "new-token"))
                assertFalse(MaServer.allows(speakerOn(old.url)))
                Cast.connect(context, speakerOn(old.url))
                waitUntil { Cast.session.value == null }
                giveItTime()
                assertEquals(0, old.connections.get())
                assertEquals(emptyList<String>(), old.tokens)
                assertNull(Cast.session.value)
                // The server set does, however its address was written.
                val speaker = speakerOn("HTTP://127.0.0.1:${mine.port}/")
                assertTrue(MaServer.allows(speaker))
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
                MaServer.save(old.url, "old-token")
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
            MaServer.save(mine.url, "good-token")
            scope.launch { Cast.findMusicAssistant() }
            waitUntil { listed().size == 2 }
            assertEquals(listOf("Kitchen", "Lounge"), listed())
            // The same server, its address written another way: they stay.
            MaServer.save("127.0.0.1:${mine.port}", null)
            assertEquals(listOf("Kitchen", "Lounge"), listed())
            MaServer.save("192.168.1.5", "good-token")
            assertEquals(emptyList<String>(), listed())
            MaServer.save(mine.url, "good-token")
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
            MaServer.save(old.url, "good-token")
            val asking = scope.async { Cast.findMusicAssistant() }
            waitUntil { "players/all" in old.commands }
            MaServer.save("192.168.1.5", "good-token")
            waitUntil { asking.isCompleted }
            assertTrue(asking.isCompleted)
            assertEquals(emptyList<String>(), listed())
        }
    }

    /** Kept on the phone and read again when the app starts: the token is still only its server's. */
    @Test fun theTokenIsForItsServerAfterARestart() {
        val prefs = MaServer::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val key = MaServer::class.java.getDeclaredField("key").apply { isAccessible = true }
        val saved = context.getSharedPreferences("music_assistant", Context.MODE_PRIVATE)
        fun restart() {
            key.set(MaServer, null)
            MaServer.init(context)
        }
        Security.addProvider(PretendKeyStore())
        try {
            MaServer.init(context)
            assertNull(MaServer.save("192.168.1.5", "good-token"))
            assertFalse("good-token" in saved.all.toString())
            restart()
            assertTrue(MaServer.hasToken.value)
            assertEquals("192.168.1.5", MaServer.address.value)
            assertEquals("good-token", MaServer.tokenFor("ws://192.168.1.5:8095/ws"))
            assertNull(MaServer.tokenFor("192.168.1.6"))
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
        } finally {
            MaServer.forget()
            prefs.set(MaServer, null)
            Security.removeProvider("AndroidKeyStore")
        }
    }

    /** The phone's keystore, as far as [MaServer] uses it; it isn't there off a phone. */
    class PretendKeyStore : Provider("AndroidKeyStore", 1.0, "for tests") {
        init {
            put("KeyStore.AndroidKeyStore", Store::class.java.name)
            put("KeyGenerator.AES", Generator::class.java.name)
        }

        class Generator : KeyGeneratorSpi() {
            override fun engineInit(random: SecureRandom?) = Unit
            override fun engineInit(params: AlgorithmParameterSpec?, random: SecureRandom?) = Unit
            override fun engineInit(size: Int, random: SecureRandom?) = Unit
            override fun engineGenerateKey(): SecretKey = SecretKeySpec(ByteArray(16).also { SecureRandom().nextBytes(it) }, "AES").also { made = it }
        }

        class Store : KeyStoreSpi() {
            override fun engineGetKey(alias: String?, password: CharArray?): Key? = made
            override fun engineDeleteEntry(alias: String?) { made = null }
            override fun engineLoad(stream: InputStream?, password: CharArray?) = Unit
            override fun engineStore(stream: OutputStream?, password: CharArray?) = Unit
            override fun engineGetCertificateChain(alias: String?): Array<Certificate>? = null
            override fun engineGetCertificate(alias: String?): Certificate? = null
            override fun engineGetCreationDate(alias: String?): Date? = null
            override fun engineSetKeyEntry(alias: String?, key: Key?, password: CharArray?, chain: Array<out Certificate>?) = Unit
            override fun engineSetKeyEntry(alias: String?, key: ByteArray?, chain: Array<out Certificate>?) = Unit
            override fun engineSetCertificateEntry(alias: String?, cert: Certificate?) = Unit
            override fun engineAliases(): Enumeration<String> = Collections.emptyEnumeration()
            override fun engineContainsAlias(alias: String?) = made != null
            override fun engineSize() = if (made != null) 1 else 0
            override fun engineIsKeyEntry(alias: String?) = made != null
            override fun engineIsCertificateEntry(alias: String?) = false
            override fun engineGetCertificateAlias(cert: Certificate?): String? = null
        }

        companion object {
            @Volatile private var made: SecretKey? = null
        }
    }
}
