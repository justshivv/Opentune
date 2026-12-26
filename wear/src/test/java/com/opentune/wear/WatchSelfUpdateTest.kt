package com.opentune.wear

import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.UpdateCheck
import com.opentune.data.settings.AppSettings
import com.opentune.wear.WatchSelfUpdate.Reason
import com.opentune.wear.WatchSelfUpdate.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The update's states around the installer's confirmation, and what a check that found nothing means. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WatchSelfUpdateTest {
    private val release = UpdateCheck.Release("9.0.0", "", "", null, null, null)

    @After fun reset() = WatchSelfUpdate.set(State.Idle)

    private fun installing() = WatchSelfUpdate.set(State.Installing, release)

    @Test fun anUnansweredConfirmationCanBeOpenedAgainAndCancelled() {
        installing()
        WatchSelfUpdate.confirmNeeded(1, Intent("confirm"))
        assertEquals(State.Confirm("9.0.0"), WatchSelfUpdate.state.value)
        WatchSelfUpdate.installEnded(PackageInstaller.STATUS_FAILURE_ABORTED)
        assertEquals(State.Found("9.0.0"), WatchSelfUpdate.state.value)
    }

    @Test fun aSessionAndroidDroppedOffersTheUpdateAgain() {
        installing()
        WatchSelfUpdate.confirmNeeded(12345, Intent("confirm"))
        WatchSelfUpdate.confirm(ApplicationProvider.getApplicationContext())
        assertEquals(State.Found("9.0.0"), WatchSelfUpdate.state.value)
    }

    @Test fun theInstallersAnswerEndsTheWait() {
        installing()
        WatchSelfUpdate.installEnded(PackageInstaller.STATUS_SUCCESS)
        assertEquals(State.UpToDate, WatchSelfUpdate.state.value)
        installing()
        WatchSelfUpdate.installEnded(PackageInstaller.STATUS_FAILURE_STORAGE)
        assertEquals(State.Failed(Reason.INSTALL), WatchSelfUpdate.state.value)
    }

    @Test fun noAnswerFromGitHubIsNotAMissingWatchApp() {
        assertEquals(State.Failed(Reason.NO_CONNECTION), WatchSelfUpdate.unavailable(UpdateCheck.Result.Failed("offline")))
        assertEquals(State.UpToDate, WatchSelfUpdate.unavailable(UpdateCheck.Result.UpToDate))
        assertNull(WatchSelfUpdate.unavailable(UpdateCheck.Result.Newer(release)))
    }

    @Test fun theAutomaticCheckCanBeSwitchedOff() {
        AppSettings.updateUi { it.copy(checkForUpdates = false) }
        try {
            WatchSelfUpdate.checkIfDue(ApplicationProvider.getApplicationContext())
            assertEquals(State.Idle, WatchSelfUpdate.state.value)
        } finally {
            AppSettings.updateUi { it.copy(checkForUpdates = true) }
        }
    }
}
