package com.opentune.data

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.DataSaver
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35], application = android.app.Application::class)
class DataPolicyTest {
    @After fun back() {
        AppSettings.updatePlayback { it.copy(dataSaver = DataSaver.MOBILE) }
        DataPolicy.onNetwork(false)
        DataPolicy.onSystemSaver(false)
    }

    @Test fun theRuleForEverySettingNetworkAndAndroidsDataSaver() {
        for (metered in listOf(false, true)) for (system in listOf(false, true)) {
            assertFalse("Off is off, metered=$metered system=$system", DataPolicy.decide(DataSaver.OFF, metered, system))
            assertTrue("Always is on, metered=$metered system=$system", DataPolicy.decide(DataSaver.ALWAYS, metered, system))
            assertEquals("On mobile data, metered=$metered system=$system", metered || system, DataPolicy.decide(DataSaver.MOBILE, metered, system))
        }
    }

    @Test fun mobileDataByDefault() {
        assertEquals(DataSaver.MOBILE, com.opentune.data.settings.PlaybackSettings().dataSaver)
    }

    private fun caps(vararg transports: Int, unmetered: Boolean): NetworkCapabilities =
        ShadowNetworkCapabilities.newInstance().also { c ->
            transports.forEach { shadowOf(c).addTransportType(it) }
            shadowOf(c).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (unmetered) shadowOf(c).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        }

    /** The default network's callback, as Android calls it when the phone moves between networks. */
    @Test fun movingBetweenWifiAndMobileDataSwitchesItAtOnce() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        DataPolicy.init(app)
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val callbacks = shadowOf(cm).networkCallbacks
        assertTrue("watches the default network", callbacks.isNotEmpty())
        val network = cm.activeNetwork ?: org.robolectric.shadows.ShadowNetwork.newInstance(7)
        callbacks.forEach { it.onCapabilitiesChanged(network, caps(NetworkCapabilities.TRANSPORT_CELLULAR, unmetered = false)) }
        assertTrue("mobile data", DataPolicy.saving())
        callbacks.forEach { it.onCapabilitiesChanged(network, caps(NetworkCapabilities.TRANSPORT_WIFI, unmetered = true)) }
        assertFalse("Wi-Fi", DataPolicy.saving())
        callbacks.forEach { it.onCapabilitiesChanged(network, caps(NetworkCapabilities.TRANSPORT_WIFI, unmetered = false)) }
        assertTrue("a hotspot's metered Wi-Fi", DataPolicy.saving())
    }

    @Test fun androidsDataSaverCountsOnWifiToo() {
        DataPolicy.onNetwork(false)
        assertFalse(DataPolicy.saving())
        DataPolicy.onSystemSaver(true)
        assertTrue(DataPolicy.saving())
        DataPolicy.onSystemSaver(false)
        assertFalse(DataPolicy.saving())
    }

    @Test fun theSettingTakesHoldAsItsChanged() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        DataPolicy.init(app)
        DataPolicy.onNetwork(false)
        AppSettings.updatePlayback { it.copy(dataSaver = DataSaver.ALWAYS) }
        assertTrue("Always, on Wi-Fi", waitFor(true))
        DataPolicy.onNetwork(true)
        AppSettings.updatePlayback { it.copy(dataSaver = DataSaver.OFF) }
        assertTrue("Off, on mobile data", waitFor(false))
    }

    /** The setting is followed on a background thread: [DataPolicy.saving] settles on [want] within a moment. */
    private fun waitFor(want: Boolean): Boolean {
        val until = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < until) {
            if (DataPolicy.saving() == want) return true
            Thread.sleep(10)
        }
        return false
    }
}
