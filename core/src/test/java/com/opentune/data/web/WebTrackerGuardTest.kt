package com.opentune.data.web

import android.net.Uri
import android.webkit.WebResourceRequest
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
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

    @Test fun aPageThatFailedOrStalledIsBlockedAgainNextTime() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val view = android.webkit.WebView(context)
        val tag = request("https://www.googletagmanager.com/gtag/js?id=G-ABC")
        repeat(2) {
            val guard = WebTrackerGuard(context, "lost-connection")
            guard.started(view)
            assertNotNull("blocked at each sign-in", guard.intercept(tag))
            assertTrue(guard.failed(view, "load error -2"))
            assertNull("not for the rest of this one", guard.intercept(tag))
        }
    }
}
