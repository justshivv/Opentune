package com.opentune.ui.settings

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Ignore
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class AppIconTest {
    // The .usbtest app id makes context.packageName differ from the manifest namespace
    // the launcher aliases are declared in, so this test-only build can't compare them.
    @Ignore("test-only app id suffix: launcher aliases use the manifest package")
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

    @Test fun aRetiredIconMovesToClassic() = RETIRED_ICONS.forEach(::retires)

    private fun retires(name: String) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = context.packageManager
        selectAppIcon(context, AppIcon.Midnight)
        // As a phone that had this one picked before the update.
        val retired = ComponentName(context, "${context.packageName}.icon.$name")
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
