package com.opentune.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.SecretSealer
import com.opentune.data.account.AccountStore
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.theme.OpenTuneTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A swipe up on the account photo moves to the next saved account, down to the one before. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AccountSwipeTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val proxyKeys = listOf("https.proxyHost", "https.proxyPort", "http.proxyHost", "http.proxyPort")
    private val savedProxy = proxyKeys.associateWith { System.getProperty(it) }
    private val ids = mutableListOf<String>()

    @Before fun stage() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        // Nothing reaches the network: the profile lookups after each sign-in go to a closed port.
        System.setProperty("https.proxyHost", "127.0.0.1"); System.setProperty("https.proxyPort", "9")
        System.setProperty("http.proxyHost", "127.0.0.1"); System.setProperty("http.proxyPort", "9")
        AppSettings.init(context)
        AccountStore.init(context, object : SecretSealer {
            override fun seal(plain: String) = plain
            override fun open(sealed: String) = sealed
            override fun forget() {}
        })
        while (AccountStore.signedIn.value) AccountStore.signOut()
        listOf("a", "b", "c").forEach { AccountStore.signIn("SAPISID=$it/1; SID=$it") }
        ids += AccountStore.accounts.value.map { it.id }
        assertEquals(3, ids.size)
    }

    @After fun unstage() {
        savedProxy.forEach { (k, v) -> if (v == null) System.clearProperty(k) else System.setProperty(k, v) }
        while (AccountStore.signedIn.value) AccountStore.signOut()
    }

    private fun active() = AccountStore.accounts.value.first { it.active }.id

    private fun show() = compose.setContent {
        OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
            Box(Modifier.padding(40.dp)) { AccountButton(onClick = {}, plain = true) }
        }
    }

    @Test fun swipingUpMovesToTheNextAccountAndDownComesBack() {
        show()
        // The newest sign-in is active; the next one after the last wraps round to the first.
        assertEquals(ids[2], active())
        compose.onNodeWithContentDescription("Settings").performTouchInput { swipeUp() }
        compose.waitForIdle()
        assertEquals(ids[0], active())
        compose.onNodeWithContentDescription("Settings").performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertEquals(ids[2], active())
        compose.onNodeWithContentDescription("Settings").performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertEquals(ids[1], active())
    }

    @Test fun aShortSwipeSpringsBackAndChangesNothing() {
        show()
        compose.onNodeWithContentDescription("Settings").performTouchInput {
            down(center)
            moveBy(Offset(0f, -12.dp.toPx()))
            up()
        }
        compose.waitForIdle()
        assertEquals(ids[2], active())
    }

    @Test fun withOneAccountTheButtonOnlyOpens() {
        AccountStore.signOut(); AccountStore.signOut()
        assertEquals(1, AccountStore.accounts.value.size)
        show()
        val only = active()
        compose.onNodeWithContentDescription("Settings").performTouchInput { swipeUp() }
        compose.waitForIdle()
        assertEquals(only, active())
    }
}
