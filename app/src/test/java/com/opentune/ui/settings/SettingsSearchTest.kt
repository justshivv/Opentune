package com.opentune.ui.settings

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Searching the real settings, in English and in languages with accents. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class SettingsSearchTest {
    private fun file(path: String) = listOf(path, "../$path").map(::File).first { it.exists() }

    private val keywords = Regex("""\bEntry\(\s*"([^"]+)",\s*"([^"]*)"""")
        .findAll(file("app/src/main/java/com/opentune/ui/settings/SettingsScreen.kt").readText()).associate { it.groupValues[1] to it.groupValues[2] }
    private val rows = SETTINGS_CATEGORIES.flatMap { c -> c.groups.flatMap { (g, titles) -> titles.map { Triple(it, g, c.title) } } }

    private fun find(query: String, language: String? = null): List<String> {
        val table = language?.let { JSONObject(file("core/src/main/assets/i18n/$it.json").readText()) }
        fun both(s: String) = listOfNotNull(s, table?.optString(s)?.takeIf { it.isNotEmpty() })
        val words = rows.map { (t, g, p) -> SettingsSearch.Words(both(t), both(keywords[t].orEmpty()), both(g), both(p)) }
        return SettingsSearch.find(query, words).map { rows[it].first }
    }

    @Test fun theSettingAskedForComesFirst() {
        mapOf(
            "theme" to "Theme", "dark mode" to "Theme", "crossfade" to "Crossfade", "seek bar thickness" to "Seek bar thickness",
            "player background" to "Player background", "download quality" to "Download quality", "lite" to "Lite mode",
            "sponsorblock" to "SponsorBlock", "shazam" to "Listen over other apps", "oled" to "Pure black", "language" to "App language",
        ).forEach { (query, title) -> assertEquals(query, title, find(query).first()) }
    }

    @Test fun wordsComeInAnyOrderAndFromThePlaceToo() {
        assertEquals("Player background", find("background player").first())
        assertTrue("Lyrics text size" in find("size lyrics"))
        assertTrue("Seek bar colour" in find("color seek"))
        assertTrue("Seek bar colour" in find("colour seekbar"))
    }

    @Test fun aPagesNameAloneDoesNotBringEverythingOnIt() {
        val found = find("player")
        assertTrue("Player layout" in found.take(6))
        assertTrue("${found.size}", "Cover corners" !in found)
        assertTrue(SettingsSearch.names("play", listOf("Playback")))
        assertTrue(!SettingsSearch.names("back", listOf("Playback")))
    }

    @Test fun accentsAreOptionalBothWays() {
        assertEquals(find("přehrávač", "cs"), find("prehravac", "cs"))
        assertEquals("Theme", find("tmavy rezim", "cs").first())
        assertEquals("Seek bar colour", find("barva posuvniku", "cs").first())
        assertEquals(find("lautstärke", "de"), find("lautstarke", "de"))
        assertEquals(find("égaliseur", "fr"), find("egaliseur", "fr"))
        assertEquals("zolw lodz strasse isik dau", SettingsSearch.plain("Żółw ŁÓDŹ Straße ışık đầu"))
        assertEquals("café", "cafe", SettingsSearch.plain("Café"))
        // Vowel signs are the spelling in Hindi, not accents.
        assertTrue(SettingsSearch.plain("की") != SettingsSearch.plain("कु"))
    }

    @Test fun everySettingIsFoundByItsOwnNameInEveryLanguage() {
        com.opentune.i18n.Tr.TAGS.forEach { tag ->
            val table = JSONObject(file("core/src/main/assets/i18n/$tag.json").readText())
            val all = rows.map { (t, g, p) -> listOf(t, keywords[t].orEmpty(), g, p).map { s -> listOfNotNull(s, table.optString(s).takeIf { it.isNotEmpty() }) } }
                .map { (t, k, g, p) -> SettingsSearch.Words(t, k, g, p) }
            rows.indices.forEach { i ->
                val name = table.optString(rows[i].first).ifEmpty { rows[i].first }
                assertTrue("$tag: $name", i in SettingsSearch.find(name, all).take(5))
            }
        }
    }

    @Test fun aTypoAndAnotherEndingAreForgivenOnlyWhenNothingElseMatches() {
        assertEquals("Crossfade", find("crosfade").first())
        assertEquals("Equalizer", find("equaliser").first())
        assertTrue("Player background" in find("pozadi prehravace", "cs"))
        assertEquals(emptyList<String>(), find("xyzzy"))
        assertEquals(emptyList<String>(), find("  "))
    }
}
