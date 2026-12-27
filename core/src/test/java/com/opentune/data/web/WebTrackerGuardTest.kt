package com.opentune.data.web

import android.net.Uri
import android.webkit.WebResourceRequest
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WebTrackerGuardTest {
    private fun request(url: String) = object : WebResourceRequest {
        override fun getUrl(): Uri = Uri.parse(url)
        override fun isForMainFrame() = false
        override fun isRedirect() = false
        override fun hasGesture() = false
        override fun getMethod() = "GET"
        override fun getRequestHeaders(): Map<String, String> = emptyMap()
    }

    private val guard = WebTrackerGuard(ApplicationProvider.getApplicationContext(), "test-site")

    @Test fun aTagScriptIsAnsweredWithAnEmptyScript() {
        val answer = guard.intercept(request("https://www.googletagmanager.com/gtag/js?id=G-ABC"))
        assertNotNull(answer)
        assertEquals(200, answer!!.statusCode)
        assertEquals("application/javascript", answer.mimeType)
        assertTrue(answer.data.readBytes().decodeToString().startsWith("/*"))
    }

    @Test fun aBeaconIsAnsweredWithNothing() {
        val answer = guard.intercept(request("https://region1.google-analytics.com/g/collect?v=2"))
        assertNotNull(answer)
        assertEquals(200, answer!!.statusCode)
        assertEquals(0, answer.data.readBytes().size)
    }

    @Test fun thePagesOwnRequestsGoThrough() {
        assertNull(guard.intercept(request("https://accounts.google.com/v3/signin/identifier")))
        assertNull(guard.intercept(request("https://www.gstatic.com/_/mss/boq-identity/_/js/k=boq.js")))
        assertNull(guard.intercept(request("https://music.youtube.com/")))
    }

    @Test fun aLostConnectionDoesNotTurnBlockingOff() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val view = android.webkit.WebView(context)
        var online = true
        fun guard() = WebTrackerGuard(context, "lost-connection") { online }
        val tag = request("https://www.googletagmanager.com/gtag/js?id=G-ABC")
        guard().run {
            assertNotNull(intercept(tag))
            assertFalse(failed(view, android.webkit.WebViewClient.ERROR_HOST_LOOKUP))
            assertFalse(failed(view, android.webkit.WebViewClient.ERROR_TIMEOUT))
            // The page stalling, or anything else, while there's no connection.
            online = false
            assertFalse(failed(view, "page still loading"))
            online = true
            assertNotNull("still blocked", intercept(tag))
        }
        assertNotNull("and at the next sign-in", guard().intercept(tag))
        guard().run {
            assertNotNull(intercept(tag))
            assertTrue("a page that broke is loaded again without", failed(view, "HTTP 500"))
        }
        assertNull("which is remembered", guard().intercept(tag))
    }
}
