package com.opentune.cast

import android.content.Context
import android.content.ContextWrapper
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.net.InetAddress
import java.time.Duration
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowConnectivityManager
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class, shadows = [CastDiscoveryTest.DelayedNsd::class])
class CastDiscoveryTest {
    /** Keep the Android callbacks so a test can complete a lookup after its scan ends. */
    @Implements(NsdManager::class)
    class DelayedNsd {
        @Implementation fun discoverServices(type: String, protocol: Int, listener: NsdManager.DiscoveryListener) {
            discovery = listener
        }

        @Implementation fun resolveService(info: NsdServiceInfo, listener: NsdManager.ResolveListener) {
            resolve = listener
        }

        @Implementation fun stopServiceDiscovery(listener: NsdManager.DiscoveryListener) = Unit

        companion object {
            lateinit var discovery: NsdManager.DiscoveryListener
            lateinit var resolve: NsdManager.ResolveListener
        }
    }

    private val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        private val nsd = Shadow.newInstanceOf(NsdManager::class.java)
        override fun getSystemService(name: String): Any? = if (name == Context.NSD_SERVICE) nsd else super.getSystemService(name)
        override fun getApplicationContext(): Context = this
    }
    private val main = shadowOf(Looper.getMainLooper())
    private val cm = shadowOf(context.getSystemService(ConnectivityManager::class.java))
    private val tv = CastTarget("tv", "Living Room", CastTarget.Kind.CHROMECAST, "192.168.1.30")

    @Test fun searchAgainClearsPreviousResultsAndRejectsOldRows() {
        Cast.openDiscovery(context).use {
            main.idle()
            Cast.add(tv)
            main.idleFor(Duration.ofSeconds(9))
            assertFalse(Cast.scanning.value)
            assertEquals(listOf(tv), Cast.devices.value)
            Cast.scan(context)
            assertTrue(Cast.devices.value.isEmpty())
            assertFalse(RecentCasts.shown(Cast.devices.value, null, listOf(tv)).single().found)
            val moved = tv.copy(host = "192.168.1.44")
            Cast.add(moved)
            Cast.connect(context, moved)
            val current = requireNotNull(Cast.session.value)
            try {
                runBlocking {
                    val message = async(start = CoroutineStart.UNDISPATCHED) { Cast.messages.first() }
                    Cast.connect(context, tv)
                    assertEquals("Living Room is no longer available. Search again.", withTimeout(1_000) { message.await() })
                }
                assertSame(current, Cast.session.value)
            } finally {
                Cast.disconnect()
            }
        }
    }

    @Test fun lateResolutionCannotRepopulateTheNextNetwork() {
        val before = cm.networkCallbacks.toSet()
        Cast.openDiscovery(context).use {
            main.idle()
            val info = NsdServiceInfo().apply {
                serviceName = "tv"
                @Suppress("DEPRECATION")
                host = InetAddress.getByName(tv.host)
            }
            DelayedNsd.discovery.onServiceFound(info)
            main.idle()
            val late = DelayedNsd.resolve
            val callback = (cm.networkCallbacks - before).first()
            callback.onAvailable(ShadowNetwork.newInstance(101))
            main.idle()
            late.onServiceResolved(info)
            main.idle()
            assertTrue(Cast.devices.value.isEmpty())
            DelayedNsd.discovery.onServiceFound(info)
            main.idle()
            DelayedNsd.resolve.onServiceResolved(info)
            main.idle()
            assertEquals(tv.host, Cast.devices.value.single().host)
        }
    }

    @Test fun onlyClosingTheLastPickerStopsDiscovery() {
        val before = cm.networkCallbacks.toSet()
        val first = Cast.openDiscovery(context)
        Cast.openDiscovery(context).use {
            first.close()
            first.close()
            assertTrue(Cast.scanning.value)
            assertEquals(2, (cm.networkCallbacks - before).size)
        }
        Cast.scan(context)
        main.idle()
        assertFalse(Cast.scanning.value)
        assertEquals(before, cm.networkCallbacks.toSet())
    }

    @Implements(ConnectivityManager::class)
    class WifiDuringRegistration : ShadowConnectivityManager() {
        @Implementation
        override fun registerDefaultNetworkCallback(callback: ConnectivityManager.NetworkCallback) {
            super.registerDefaultNetworkCallback(callback)
            val capabilities = ShadowNetworkCapabilities.newInstance()
            shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            setNetworkCapabilities(requireNotNull(getActiveNetwork()), capabilities)
        }
    }

    @Test
    @Config(shadows = [WifiDuringRegistration::class])
    fun wifiAppearingDuringRegistrationIsCoveredByTheInitialScan() {
        val manager = context.getSystemService(ConnectivityManager::class.java)!!
        val network = requireNotNull(manager.activeNetwork)
        cm.setNetworkCapabilities(network, ShadowNetworkCapabilities.newInstance())
        val before = cm.networkCallbacks.toSet()
        Cast.openDiscovery(context).use {
            main.idle()
            assertTrue(manager.getNetworkCapabilities(network)!!.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
            val initial = DelayedNsd.discovery
            Cast.add(tv)
            val callbacks = cm.networkCallbacks - before
            assertEquals(2, callbacks.size)
            callbacks.forEach { it.onAvailable(network) }
            main.idle()
            assertSame(initial, DelayedNsd.discovery)
            assertEquals(listOf(tv), Cast.devices.value)
        }
    }

    @Test fun registrationReportsDoNotRestartTheFirstSearch() {
        val manager = context.getSystemService(ConnectivityManager::class.java)!!
        val wifi = requireNotNull(manager.activeNetwork)
        val capabilities = ShadowNetworkCapabilities.newInstance()
        shadowOf(capabilities).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        cm.setNetworkCapabilities(wifi, capabilities)
        val before = cm.networkCallbacks.toSet()
        Cast.openDiscovery(context).use {
            main.idle()
            val initial = DelayedNsd.discovery
            Cast.add(tv)
            val callbacks = cm.networkCallbacks - before
            assertEquals(2, callbacks.size)
            callbacks.forEach { it.onAvailable(wifi) }
            main.idle()
            assertSame(initial, DelayedNsd.discovery)
            assertEquals(listOf(tv), Cast.devices.value)
            callbacks.forEach { it.onLost(wifi) }
            main.idle()
            assertTrue(Cast.devices.value.isEmpty())
        }
    }

    @Test fun networkChangesRestartAnIdlePickerButNeverReopenAClosedOne() {
        val before = cm.networkCallbacks.toSet()
        val picker = Cast.openDiscovery(context)
        val callbacks = cm.networkCallbacks - before
        val wifi = ShadowNetwork.newInstance(101)
        val next = ShadowNetwork.newInstance(102)
        try {
            assertEquals(2, callbacks.size)
            callbacks.forEach { callback ->
                callback.onAvailable(wifi)
                main.idle()
                Cast.add(tv)
                main.idleFor(Duration.ofSeconds(9))
                assertFalse(Cast.scanning.value)
                callback.onAvailable(wifi)
                main.idle()
                assertEquals(listOf(tv), Cast.devices.value)
                callback.onLost(wifi)
                main.idle()
                assertTrue(Cast.devices.value.isEmpty())
                assertTrue(Cast.scanning.value)
                Cast.add(tv)
                callback.onAvailable(next)
                main.idle()
                assertTrue(Cast.devices.value.isEmpty())
            }
        } finally {
            picker.close()
        }
        assertEquals(before, cm.networkCallbacks.toSet())
        callbacks.forEach { it.onAvailable(wifi) }
        main.idle()
        assertFalse(Cast.scanning.value)
        assertTrue(Cast.devices.value.isEmpty())
    }
}
