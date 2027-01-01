package com.opentune.ui.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.Season
import com.opentune.ui.components.SeasonNow
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AppIconTest {
    @Test fun changingIconsKeepsOneLauncherAndTheRealActivityEnabled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager
        for (icon in AppIcon.entries + AppIcon.Classic) {
            selectAppIcon(context, icon)
            assertEquals(icon, AppIcon.selected(context))
            val launchers = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName), 0)
            assertEquals(1, launchers.size)
            assertEquals(icon.component(context).className, launchers.single().activityInfo.name)
            assertNotEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                pm.getComponentEnabledSetting(ComponentName(context.packageName, "com.opentune.MainActivity")))
        }
    }

    @Test fun theIconIsSnowInWinterAndFireTheRestOfTheYear() {
        for (season in Season.entries) {
            val wanted = if (season == Season.WINTER) AppIcon.Snow else AppIcon.Fire
            for (now in listOf(AppIcon.Classic, AppIcon.Snow, AppIcon.Fire)) {
                assertEquals("$season from $now", wanted.takeIf { it != now }, SeasonalIcon.due(on = true, now, season))
                assertNull(SeasonalIcon.due(on = false, now, season))
            }
            // One picked by hand stays.
            for (picked in listOf(AppIcon.Gold, AppIcon.Pearl)) assertNull(SeasonalIcon.due(on = true, picked, season))
        }
        assertNull("changed before the season was known", SeasonalIcon.due(on = true, AppIcon.Classic, null))
    }

    /** Off the screen with no music the icon changes; on screen, or with music on, it waits. */
    @Test fun itChangesOnlyOnceTheAppHasLeftTheScreen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        com.opentune.data.settings.AppSettings.init(context)
        val shown = com.opentune.playback.AppOnScreen.shown
        SeasonNow.country = "GB"; SeasonNow.known = true
        val wanted = SeasonalIcon.of(SeasonNow.today()!!)
        try {
            selectAppIcon(context, AppIcon.Classic)
            fun leave() {
                SeasonalIcon.leftScreen(context)
                org.robolectric.shadows.ShadowLooper.idleMainLooper(5, java.util.concurrent.TimeUnit.SECONDS)
                Thread.getAllStackTraces().keys.filter { it.name == "seasonal-icon" }.forEach { it.join(5_000) }
            }
            shown.value = true
            leave()
            assertEquals("changed on screen", AppIcon.Classic, AppIcon.selected(context))
            shown.value = false
            leave()
            assertEquals(wanted, AppIcon.selected(context))
            val launchers = context.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName), 0)
            assertEquals(1, launchers.size)
            selectAppIcon(context, AppIcon.Gold)
            leave()
            assertEquals("took the picked icon away", AppIcon.Gold, AppIcon.selected(context))
        } finally {
            shown.value = true
            SeasonNow.known = false; SeasonNow.country = null
        }
    }

    @Test fun aRetiredIconMovesToClassic() = RETIRED_ICONS.forEach(::retires)

    private fun retires(name: String) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager
        selectAppIcon(context, AppIcon.Midnight)
        // As a phone that had this one picked before the update.
        val retired = ComponentName(context, "$ICON_PACKAGE.$name")
        pm.setComponentEnabledSetting(retired, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
        pm.setComponentEnabledSetting(AppIcon.Midnight.component(context), PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
        retireAppIcons(context)
        assertEquals(AppIcon.Classic, AppIcon.selected(context))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(retired))
        val launchers = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName), 0)
        assertEquals(1, launchers.size)
        // Someone on an icon still offered stays on it.
        selectAppIcon(context, AppIcon.Gold)
        retireAppIcons(context)
        assertEquals(AppIcon.Gold, AppIcon.selected(context))
    }
}
