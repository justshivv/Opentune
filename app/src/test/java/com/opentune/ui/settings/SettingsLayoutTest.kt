package com.opentune.ui.settings

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLayoutTest {
    /**
     * A page left off the main list can only be reached by searching, unless
     * a row on a listed page opens it. A nested page may itself open a
     * nested page — the 3D room opens from Audio effects, which opens from
     * Audio Lab — so what must hold is the whole chain: following parents
     * from any nested page reaches a listed page, through real pages only,
     * without ever circling back.
     */
    @Test fun everyPageIsOnTheMainList() {
        val listed = SETTINGS_HOME.flatMap { it.second }
        val pages = SETTINGS_CATEGORIES.map { it.key }.toSet()
        assertEquals(SETTINGS_CATEGORIES.map { it.key }.sorted(), (listed + NESTED_PAGES.keys).sorted())
        assertEquals("nested pages also on the main list", emptySet<String>(), NESTED_PAGES.keys.intersect(listed.toSet()))
        assertEquals("nested pages opened from a page that doesn't exist", emptySet<String>(), NESTED_PAGES.values.toSet() - pages)
        NESTED_PAGES.keys.forEach { start ->
            val seen = mutableSetOf<String>()
            var page = start
            while (page in NESTED_PAGES) {
                assertTrue("nested pages circle back: $start", seen.add(page))
                page = NESTED_PAGES.getValue(page)
            }
            assertTrue("nested page $start never reaches the main list", page in listed)
        }
    }

    /** Every setting on the Settings screen has a page and a group; none falls into a "More" pile. */
    @Test fun everySettingHasItsPlace() {
        val source = listOf("src/main/java", "app/src/main/java").map { File(it, "com/opentune/ui/settings/SettingsScreen.kt") }.first { it.exists() }.readText()
        val rows = Regex("""\bEntry\(\s*"([^"]+)"""").findAll(source).map { it.groupValues[1] }.toSet()
        val named = SETTINGS_CATEGORIES.flatMap { c -> c.groups.flatMap { it.second } }
        assertEquals("named twice", named.groupBy { it }.filter { it.value.size > 1 }.keys, emptySet<String>())
        assertEquals("settings with no place", rows - named.toSet(), emptySet<String>())
        assertEquals("places with no setting", named.toSet() - rows, emptySet<String>())
        assertTrue(rows.size > 100)
    }
}
