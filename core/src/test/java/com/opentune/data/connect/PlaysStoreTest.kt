package com.opentune.data.connect

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PlaysStoreTest {
    @Test fun whatWasSaidToOneGroupIsNotTakenAsSaidToAnother() {
        val prefs = ApplicationProvider.getApplicationContext<android.content.Context>().getSharedPreferences("plays-store", 0)
        val first = PrefsPlaysStore(prefs, "one")
        first.said = mapOf("2026-12-31/0" to "x")
        first.lastFull = 5
        assertEquals(mapOf("2026-12-31/0" to "x"), PrefsPlaysStore(prefs, "one").said)
        assertEquals(5L, PrefsPlaysStore(prefs, "one").lastFull)
        val second = PrefsPlaysStore(prefs, "two")
        assertEquals(emptyMap<String, String>(), second.said)
        assertEquals(0L, second.lastFull)
        second.said = mapOf("2026-12-30/0" to "y")
        assertEquals(0L, second.lastFull)
        assertEquals(emptyMap<String, String>(), first.said)
    }
}
