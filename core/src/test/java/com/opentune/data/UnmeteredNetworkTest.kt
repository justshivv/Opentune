package com.opentune.data

import org.junit.Assert.*
import org.junit.Test

class UnmeteredNetworkTest {
    private val wifi = NetworkFacts(vpn = false, unmetered = true, validated = true)
    private val mobile = NetworkFacts(vpn = false, unmetered = false, validated = true)
    private val meteredVpn = NetworkFacts(vpn = true, unmetered = false, validated = true)

    @Test fun plainNetworksAreTakenAtTheirWord() {
        assertTrue(unmeteredConnection(wifi, listOf(wifi)))
        assertFalse(unmeteredConnection(mobile, listOf(mobile)))
        assertFalse(unmeteredConnection(null, listOf(wifi)))
    }

    @Test fun aMeteredVpnOverWifiCountsAsWifi() {
        assertTrue(unmeteredConnection(meteredVpn, listOf(meteredVpn, wifi)))
        assertTrue(unmeteredConnection(meteredVpn, listOf(meteredVpn, mobile, wifi)))
    }

    @Test fun aVpnOverMobileDataStaysMetered() {
        assertFalse(unmeteredConnection(meteredVpn, listOf(meteredVpn, mobile)))
        assertFalse(unmeteredConnection(meteredVpn, listOf(meteredVpn)))
    }

    @Test fun wifiWithoutInternetDoesNotCount() {
        val captive = wifi.copy(validated = false)
        assertFalse(unmeteredConnection(meteredVpn, listOf(meteredVpn, captive, mobile)))
    }

    @Test fun anUnmeteredVpnNeedsNoLookUnderneath() {
        assertTrue(unmeteredConnection(meteredVpn.copy(unmetered = true), emptyList()))
    }

    @Test fun meteredWifiIsStillWifiForDownloads() {
        val hotspot = NetworkFacts(vpn = false, unmetered = false, validated = true, wifi = true)
        assertTrue(meteredWifiConnection(hotspot, listOf(hotspot)))
        assertTrue(meteredWifiConnection(meteredVpn, listOf(meteredVpn, hotspot)))
        assertFalse(meteredWifiConnection(mobile, listOf(mobile)))
        assertFalse(meteredWifiConnection(meteredVpn, listOf(meteredVpn, mobile)))
        // Unmetered Wi-Fi is plain Wi-Fi, not this case.
        assertFalse(meteredWifiConnection(wifi.copy(wifi = true), listOf(wifi.copy(wifi = true))))
        assertFalse(meteredWifiConnection(null, listOf(hotspot)))
    }
}
