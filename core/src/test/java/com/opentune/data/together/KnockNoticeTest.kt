package com.opentune.data.together

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class KnockNoticeTest {
    private val app: Application = RuntimeEnvironment.getApplication()
    private val posted get() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
    private val code = RoomCode.parse("K7QX-M2PA-9DTE")!!

    @Test fun aTapOpensTheRoomAndAnsweringTakesItAway() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        assertTrue(KnockNotice.show(app, code, "Ravi wants to join"))
        val n = posted.single()
        assertEquals("Ravi wants to join", shadowOf(n).contentTitle.toString())
        val link = shadowOf(n.contentIntent).savedIntent.dataString
        assertEquals("opentune://together/K7QXM2PA9DTE", link)
        assertEquals("the app reads its own link", code, RoomCode.parse(link))
        KnockNotice.clear(app)
        assertTrue(posted.isEmpty())
    }

    @Test fun withoutPermissionItSaysSo() {
        assertFalse(KnockNotice.show(app, code, "Ravi wants to join"))
        assertTrue(posted.isEmpty())
    }
}
