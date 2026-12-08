package com.opentune.data.innertube

import android.app.Application
import java.util.Locale
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Only a country and language YouTube Music takes are sent: any other is answered 400 on every request. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SupportedLocalesTest {
    private val locale = Locale.getDefault()

    @After fun reset() {
        Innertube.regionOverride = null
        Locale.setDefault(locale)
    }

    @Test fun aCountryYouTubeMusicServesIsSentAsItIs() {
        Innertube.regionOverride = "mx"
        assertEquals("MX", Innertube.currentRegion)
        Innertube.regionOverride = "IN"
        assertEquals("IN", Innertube.currentRegion)
    }

    @Test fun aCountryItDoesNotServeIsSentAsTheNearestOneItDoes() {
        Innertube.regionOverride = "CU"
        assertEquals("US", Innertube.currentRegion)
        Innertube.regionOverride = "RE"
        assertEquals("FR", Innertube.currentRegion)
        Innertube.regionOverride = "AD"
        assertEquals("ES", Innertube.currentRegion)
        Innertube.regionOverride = "419"
        assertEquals("US", Innertube.currentRegion)
    }

    @Test fun aLanguageItDoesNotTakeIsSentAsEnglish() {
        Locale.setDefault(Locale.forLanguageTag("es-CU"))
        assertEquals("es", Innertube.currentLanguage)
        Locale.setDefault(Locale.forLanguageTag("ast-ES"))
        assertEquals("en", Innertube.currentLanguage)
        Locale.setDefault(Locale("iw", "IL"))
        assertEquals("he", Innertube.currentLanguage)
    }

    @Test fun everyParentCountryIsOneItServes() {
        for (code in Locale.getISOCountries()) {
            assert(SupportedLocales.region(code) in SupportedLocales.regions) { code }
        }
    }
}
