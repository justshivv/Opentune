package com.opentune.data.connect

import com.opentune.data.settings.AppFont
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.AudioQuality
import com.opentune.data.settings.BitPerfectOutput
import com.opentune.data.settings.EqSnapshot
import com.opentune.data.settings.FilterType
import com.opentune.data.settings.HeadphoneEq
import com.opentune.data.settings.LyricsSource
import com.opentune.data.settings.ParametricFilter
import com.opentune.data.settings.PlayerBackground
import com.opentune.data.settings.PlayerStyle
import com.opentune.data.settings.ReverbLevel
import com.opentune.data.settings.SettingsState
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.WelcomeState
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class SharedSettingsTest {
    private val headphone = HeadphoneEq("HD 600", "oratory1990", -6f, listOf(ParametricFilter(FilterType.PEAK, 100f, -2f, 1f)))

    /** This computer: its own outputs, files, window and searches, and settings of its own choosing. */
    private val desk = SettingsState().let { s ->
        s.copy(
            theme = s.theme.copy(mode = ThemeMode.LIGHT, dynamicColor = false, seedColor = 0xFF43A047.toInt(), font = AppFont.CUSTOM, customFontId = "font-1", customFontName = "Inter"),
            sound = s.sound.copy(speed = 1.1f),
            equalizer = s.equalizer.copy(enabled = false, headphone = headphone, perOutput = true, outputs = mapOf("usb" to EqSnapshot(enabled = true))),
            playback = s.playback.copy(
                floatOutput = false, preferUsbDac = false, bitPerfectUsb = true, bitPerfectOutput = BitPerfectOutput.USB_DIRECT,
                systemEffects = false, dolbyAtmos = true, crossfadeSeconds = 0, autoplay = false, wifiQuality = AudioQuality.MAX,
            ),
            ui = s.ui.copy(liteMode = true, highRefreshRate = false, refreshRateHz = 144, wideLayout = false, sidePlayer = false, welcome = WelcomeState.SEEN, checkForUpdates = false, betaUpdates = true, playerStyle = PlayerStyle.CLASSIC),
            library = s.library.copy(localFolder = "Music/", songCacheMb = 4096, smartDownloads = true, exportDownloads = true),
            lyrics = s.lyrics.copy(floating = true, offsets = mapOf("aaaaaaaaaaa" to 100L, "bbbbbbbbbbb" to 200L)),
            recentSearches = listOf("daft punk"),
            recentAddonSearches = listOf("flac"),
            listOrders = mapOf("liked" to "A_TO_Z"),
        )
    }

    /** The phone: different everywhere. */
    private val phone = SettingsState().let { s ->
        s.copy(
            theme = s.theme.copy(mode = ThemeMode.DARK, dynamicColor = true, seedColor = 0xFFE53935.toInt(), playerBackground = PlayerBackground.MESH, font = AppFont.SERIF, customFontId = "phone-font"),
            sound = s.sound.copy(speed = 0.9f, reverb = ReverbLevel.LARGE_HALL),
            equalizer = s.equalizer.copy(enabled = true, bands = List(15) { 2f }, headphone = null, perOutput = false),
            playback = s.playback.copy(
                floatOutput = true, preferUsbDac = true, bitPerfectUsb = false, bitPerfectOutput = BitPerfectOutput.OFF,
                systemEffects = true, dolbyAtmos = false, crossfadeSeconds = 6, autoplay = true, wifiQuality = AudioQuality.HIGH,
            ),
            ui = s.ui.copy(liteMode = false, highRefreshRate = true, refreshRateHz = 120, wideLayout = true, sidePlayer = true, welcome = WelcomeState.DUE, checkForUpdates = true, betaUpdates = false, playerStyle = PlayerStyle.VINYL, reduceAnimation = true),
            library = s.library.copy(localFolder = null, songCacheMb = 512, smartDownloads = false, exportDownloads = false, hideExplicit = true),
            lyrics = s.lyrics.copy(floating = false, preferWordSynced = false, offsets = mapOf("bbbbbbbbbbb" to -50L, "ccccccccccc" to 300L), chosen = mapOf("ccccccccccc" to LyricsSource.LRCLIB)),
            recentSearches = listOf("the phone's"),
            listOrders = mapOf("liked" to "ARTIST", "playlist:abc" to "DEFAULT"),
        )
    }

    @Test fun mergeKeepsWhatBelongsToThisComputerAndTakesTheRest() {
        val m = SharedSettings.merge(desk, phone)
        // Taken.
        assertEquals(ThemeMode.DARK, m.theme.mode)
        assertEquals(PlayerBackground.MESH, m.theme.playerBackground)
        assertEquals(AppFont.SERIF, m.theme.font)
        assertEquals(phone.sound, m.sound)
        assertEquals(true, m.equalizer.enabled)
        assertEquals(List(15) { 2f }, m.equalizer.bands)
        assertEquals(6, m.playback.crossfadeSeconds)
        assertEquals(true, m.playback.autoplay)
        assertEquals(AudioQuality.HIGH, m.playback.wifiQuality)
        assertEquals(PlayerStyle.VINYL, m.ui.playerStyle)
        assertEquals(true, m.ui.reduceAnimation)
        assertEquals(true, m.library.hideExplicit)
        assertEquals(false, m.lyrics.preferWordSynced)
        // Kept.
        assertEquals(false, m.theme.dynamicColor)
        assertEquals("the phone shows its wallpaper's colours, not its seed", desk.theme.seedColor, m.theme.seedColor)
        assertEquals("font-1", m.theme.customFontId)
        assertEquals("Inter", m.theme.customFontName)
        assertEquals(headphone, m.equalizer.headphone)
        assertEquals(true, m.equalizer.perOutput)
        assertEquals(desk.equalizer.outputs, m.equalizer.outputs)
        with(m.playback) {
            assertEquals(false, floatOutput)
            assertEquals(false, preferUsbDac)
            assertEquals(true, bitPerfectUsb)
            assertEquals(BitPerfectOutput.USB_DIRECT, bitPerfectOutput)
            assertEquals(false, systemEffects)
            assertEquals(true, dolbyAtmos)
        }
        with(m.ui) {
            assertEquals(true, liteMode)
            assertEquals(false, highRefreshRate)
            assertEquals(144, refreshRateHz)
            assertEquals(false, wideLayout)
            assertEquals(false, sidePlayer)
            assertEquals(WelcomeState.SEEN, welcome)
            assertEquals(false, checkForUpdates)
            assertEquals(true, betaUpdates)
        }
        assertEquals("Music/", m.library.localFolder)
        assertEquals(4096, m.library.songCacheMb)
        assertEquals(true, m.library.smartDownloads)
        assertEquals(true, m.library.exportDownloads)
        assertEquals(true, m.lyrics.floating)
        assertEquals(listOf("daft punk"), m.recentSearches)
        assertEquals(listOf("flac"), m.recentAddonSearches)
        assertEquals(mapOf("liked" to "A_TO_Z"), m.listOrders)
        // The songs' own lyrics offsets and sources are joined, the phone's over this computer's.
        assertEquals(mapOf("aaaaaaaaaaa" to 100L, "bbbbbbbbbbb" to -50L, "ccccccccccc" to 300L), m.lyrics.offsets)
        assertEquals(mapOf("ccccccccccc" to LyricsSource.LRCLIB), m.lyrics.chosen)
    }

    @Test fun aPhoneWithItsOwnSeedColourAndAnImportedFont() {
        val p = phone.copy(theme = phone.theme.copy(dynamicColor = false, font = AppFont.CUSTOM))
        val m = SharedSettings.merge(desk.copy(theme = desk.theme.copy(font = AppFont.MONO)), p)
        assertEquals(p.theme.seedColor, m.theme.seedColor)
        assertEquals("its font file is on the phone", AppFont.MONO, m.theme.font)
    }

    @Test fun mergingTheSameSettingsChangesNothing() {
        assertEquals(desk, SharedSettings.merge(desk, desk))
        assertEquals(desk, SharedSettings.read(SharedSettings.document(desk), desk))
    }

    @Test fun theDocumentSentIsTheSavedOneWithoutSearches() {
        val doc = SharedSettings.document(phone)
        assertFalse("recentSearches" in doc)
        assertFalse("recentAddonSearches" in doc)
        assertFalse("listOrders" in doc)
        val saved = AppSettings.json.encodeToJsonElement(SettingsState.serializer(), phone).jsonObject
        assertEquals(JsonObject(saved - "recentSearches" - "recentAddonSearches" - "listOrders"), doc)
        // Saved names, as the web player reads them.
        assertEquals("true", doc["playback"]!!.jsonObject["autoplayOn"]!!.jsonPrimitive.content)
    }

    @Test fun readTakesTheWholeDocumentOverThisComputers() {
        val m = SharedSettings.read(SharedSettings.document(phone), desk)
        assertEquals(SharedSettings.merge(desk, phone), m)
    }

    @Test fun readTakesOnlyWhatWasSent() {
        val sent = JsonObject(mapOf(
            "theme" to JsonObject(mapOf("mode" to JsonPrimitive("DARK"), "somethingNewer" to JsonPrimitive(1))),
            "playback" to JsonObject(mapOf("crossfadeSeconds" to JsonPrimitive(4), "bitPerfectUsb" to JsonPrimitive(false))),
            "future" to JsonObject(emptyMap()),
        ))
        val m = SharedSettings.read(sent, desk)!!
        val expected = desk.copy(theme = desk.theme.copy(mode = ThemeMode.DARK), playback = desk.playback.copy(crossfadeSeconds = 4))
        assertEquals(expected, m)
    }

    @Test fun whatIsntSettingsChangesNothing() {
        assertNull(SharedSettings.read(JsonPrimitive("x"), desk))
        assertNull(SharedSettings.read(JsonArray(emptyList()), desk))
        assertNull("nothing this device knows", SharedSettings.read(JsonObject(mapOf("future" to JsonObject(emptyMap()))), desk))
        assertNull("only searches", SharedSettings.read(JsonObject(mapOf("recentSearches" to JsonArray(listOf(JsonPrimitive("x"))))), desk))
        // A field of the wrong kind: the document doesn't read.
        assertNull(SharedSettings.read(JsonObject(mapOf("theme" to JsonObject(mapOf("pureBlack" to JsonObject(emptyMap()))))), desk))
        assertNull(SharedSettings.read(JsonObject(mapOf("theme" to JsonPrimitive(3))), desk))
    }

    @Test fun aDocumentTooBigLosesItsOptionalPartsInTurn() {
        val doc = SharedSettings.document(phone.copy(equalizer = phone.equalizer.copy(outputs = mapOf("usb" to EqSnapshot()))))
        val first = SharedSettings.lighter(doc, 0)!!
        assertFalse("outputs" in first["equalizer"]!!.jsonObject)
        assertEquals(doc["lyrics"], first["lyrics"])
        val last = SharedSettings.lighter(doc, 3)!!
        assertFalse("offsets" in last["lyrics"]!!.jsonObject)
        assertFalse("chosen" in last["lyrics"]!!.jsonObject)
        assertFalse("pinnedPlaylists" in last["ui"]!!.jsonObject)
        assertNull(SharedSettings.lighter(doc, 4))
        // A device sent the lighter one keeps its own of what was left out.
        val m = SharedSettings.read(last, desk)!!
        assertEquals(desk.lyrics.offsets, m.lyrics.offsets)
    }
}
