package com.opentune.data

import android.content.Context
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.WelcomeState
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** A new install is known before the first screen; anyone else is left to the full look at what's on the phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class WelcomeNewInstallTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val welcome get() = AppSettings.ui.value.welcome

    @Before fun undecided() {
        AppSettings.init(context)
        AppSettings.updateUi { it.copy(welcome = WelcomeState.UNDECIDED) }
    }

    @After fun after() {
        AppSettings.updateUi { it.copy(welcome = WelcomeState.UNDECIDED) }
    }

    @Test fun nothingOfTheAppsOnThePhoneIsANewInstall() {
        Welcome.settleIfNew(context, savedSettings = false)
        assertEquals(WelcomeState.DUE, welcome)
    }

    @Test fun savedSettingsAreLeftToTheFullLook() {
        Welcome.settleIfNew(context, savedSettings = true)
        assertEquals(WelcomeState.UNDECIDED, welcome)
    }

    @Test fun anyStoreOnThePhoneIsLeftToTheFullLook() {
        for (name in listOf("history.json", "library.json", "followed-artists.json", "downloads")) {
            val file = File(context.filesDir, name).apply { writeText("{}") }
            Welcome.settleIfNew(context, savedSettings = false)
            assertEquals(name, WelcomeState.UNDECIDED, welcome)
            file.delete()
        }
    }

    @Test fun anUpdatedAppIsLeftToTheFullLook() {
        shadowOf(context.packageManager).getInternalMutablePackageInfo(context.packageName).apply {
            firstInstallTime = 1_000
            lastUpdateTime = 2_000
        }
        Welcome.settleIfNew(context, savedSettings = false)
        assertEquals(WelcomeState.UNDECIDED, welcome)
    }

    @Test fun oneAlreadySeenIsNotShownAgain() {
        AppSettings.updateUi { it.copy(welcome = WelcomeState.SEEN) }
        Welcome.settleIfNew(context, savedSettings = false)
        assertEquals(WelcomeState.SEEN, welcome)
    }

    @Test fun whatWaitsForTheWelcomeGoesOnWithTheAppUpAfterIt() = runBlocking {
        Welcome.settleIfNew(context, savedSettings = false)
        val waiting = launch(Dispatchers.Unconfined) { Welcome.awaitDone() }
        assertTrue(waiting.isActive)
        Welcome.finish()
        assertTrue("Home is still being built", waiting.isActive)
        Welcome.appIsUp()
        withTimeout(5_000) { waiting.join() }
    }

    @Test fun heavyWorkWaitsForAQuietMomentOfTheWelcome() = runBlocking {
        Welcome.settleIfNew(context, savedSettings = false)
        val waiting = launch(Dispatchers.Unconfined) { Welcome.awaitQuiet(quietMs = 100) }
        delay(200)
        assertTrue("the welcome isn't on screen yet", waiting.isActive)
        SystemClock.setCurrentTimeMillis(10_000)
        Welcome.touched()
        delay(20)
        assertTrue("just touched", waiting.isActive)
        SystemClock.setCurrentTimeMillis(10_200)
        withTimeout(5_000) { waiting.join() }
        assertEquals(WelcomeState.DUE, welcome)
    }

    @Test fun nothingWaitsForSomeoneWhoAlreadyUsesTheApp() = runBlocking {
        AppSettings.updateUi { it.copy(welcome = WelcomeState.SEEN) }
        Welcome.settleIfNew(context, savedSettings = true)
        withTimeout(5_000) { Welcome.awaitQuiet(); Welcome.awaitDone() }
    }
}
