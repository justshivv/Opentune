package com.opentune.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The icon's shortcuts are published again only when what they carry changed. */
class LauncherShortcutsTest {
    private val now = LauncherShortcuts.stampOf(47, "de", "com.opentune/.IconBlue")

    @Test fun theSameVersionLanguageAndIconLeaveThemAlone() {
        assertFalse(LauncherShortcuts.needsPublish(now, now, held = true, force = false))
    }

    @Test fun aNewVersionLanguageOrIconPublishesThemAgain() {
        assertTrue(LauncherShortcuts.needsPublish(LauncherShortcuts.stampOf(46, "de", "com.opentune/.IconBlue"), now, held = true, force = false))
        assertTrue(LauncherShortcuts.needsPublish(LauncherShortcuts.stampOf(47, "en", "com.opentune/.IconBlue"), now, held = true, force = false))
        assertTrue(LauncherShortcuts.needsPublish(LauncherShortcuts.stampOf(47, "de", "com.opentune/.IconGreen"), now, held = true, force = false))
    }

    @Test fun noneHeldOrNeverPublishedOrForcedPublishes() {
        assertTrue(LauncherShortcuts.needsPublish(now, now, held = false, force = false))
        assertTrue(LauncherShortcuts.needsPublish(null, now, held = true, force = false))
        assertTrue(LauncherShortcuts.needsPublish(now, now, held = true, force = true))
    }
}
