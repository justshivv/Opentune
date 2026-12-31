package com.opentune.data.connect

import com.opentune.data.settings.AppFont
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.SettingsState
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * "Send my settings": a phone's settings as they go to another of the person's devices over
 * Connect ([ConnectMsg.Settings]), and how a device that takes them puts them over its own.
 *
 * Plain Kotlin, so the desktop compiles it as it is.
 */
object SharedSettings {
    /** The parts of [SettingsState] another device may take; the searches and each device's list orders stay where they were made. */
    private val SECTIONS = setOf("theme", "sound", "equalizer", "playback", "ui", "library", "lyrics")
    private val LOCAL = setOf("recentSearches", "recentAddonSearches", "listOrders")

    /** As many songs' own lyrics offsets and sources as AppSettings keeps. */
    private const val MAX_PER_SONG = 500

    /** [state] as it's sent: the document AppSettings saves and exports, without the searches or list orders. */
    fun document(state: SettingsState): JsonObject {
        val all = AppSettings.json.encodeToJsonElement(SettingsState.serializer(), state) as JsonObject
        return JsonObject(all.filterKeys { it !in LOCAL })
    }

    /**
     * What's left out of a document too big for a relay, biggest first, one more each step: each
     * output's saved equalizer, the songs' own lyrics sources and offsets (up to 500 each), and
     * the pinned playlists. A device sent a document without them keeps its own.
     */
    private val OPTIONAL = listOf("equalizer" to "outputs", "lyrics" to "chosen", "lyrics" to "offsets", "ui" to "pinnedPlaylists")

    /** [doc] without the first [step] + 1 of [OPTIONAL]; null once there's nothing more to leave out. */
    fun lighter(doc: JsonObject, step: Int): JsonObject? {
        if (step !in OPTIONAL.indices) return null
        var out = doc
        for ((section, key) in OPTIONAL.take(step + 1)) {
            val part = out[section] as? JsonObject ?: continue
            out = JsonObject(out + (section to JsonObject(part - key)))
        }
        return out
    }

    /**
     * Another device's settings [sent] put over [current], this device's: only what [sent]
     * holds is taken (a field it leaves out stays as it is here), then [merge] keeps what
     * belongs to this device. Read as AppSettings reads its own file, unknown fields ignored
     * and a choice this version doesn't have read as that setting's default. Null when it
     * isn't a settings document at all, or has nothing this device knows: nothing changes.
     */
    fun read(sent: JsonElement, current: SettingsState): SettingsState? = try {
        readOrThrow(sent as? JsonObject, current)
    } catch (e: Exception) {
        null
    }

    private fun readOrThrow(sent: JsonObject?, current: SettingsState): SettingsState? {
        if (sent == null) return null
        val json = AppSettings.json
        // Whole first: a document that doesn't read is no good, whatever part of it might.
        val theirs = json.decodeFromJsonElement(SettingsState.serializer(), sent)
        val normal = json.encodeToJsonElement(SettingsState.serializer(), theirs) as JsonObject
        val mine = json.encodeToJsonElement(SettingsState.serializer(), current) as JsonObject
        var any = false
        val merged = mine.mapValues { (section, here) ->
            val given = sent[section] as? JsonObject
            val read = normal[section] as? JsonObject
            if (section !in SECTIONS || given == null || read == null || here !is JsonObject) here
            else JsonObject(here.mapValues { (key, value) -> if (key in given && key in read) read.getValue(key).also { any = true } else value })
        }
        if (!any) return null
        return merge(current, json.decodeFromJsonElement(SettingsState.serializer(), JsonObject(merged)))
    }

    /**
     * [incoming], another device's settings, taken over [current], this device's, keeping what
     * belongs to this device. Kept as they are here:
     *
     * - The searches: recentSearches, recentAddonSearches.
     * - The order each list was sorted by: listOrders.
     * - theme: dynamicColor (the wallpaper's colours, a phone's own), the seed colour when the
     *   sender uses its wallpaper's (its seed then isn't what it shows), and the imported font
     *   (customFontId and customFontName name a file on this device; a sender's CUSTOM font
     *   leaves the font here as it is).
     * - equalizer: perOutput and outputs (settings by this device's outputs) and headphone (the
     *   correction for the headphones used with this device). The curve, tone and balance go over.
     * - playback: floatOutput, preferUsbDac, bitPerfectUsb, bitPerfectOutput, systemEffects,
     *   dolbyAtmos (what this device's output can decode), normalizeOnSpeaker, losslessOffSpeaker
     *   (a phone's speaker), resumeOnConnect, pauseAtZeroVolume, resumeAfterOtherApps,
     *   stopOnTaskRemoved (Android's), pauseWhenLeaving (a TV's).
     * - ui: the phone-as-remote switches (remotePointerSpeed, remoteNaturalScroll, remoteTapToClick,
     *   remoteStartOnTrackpad, remoteVolumeKeys), liteMode, liteChecked, liteSnapshot,
     *   performanceProfile, saverSnapshot, stillBackdrops, highRefreshRate, refreshRateHz (what
     *   this device can draw), materialLook and materialSnapshot (tied to dynamicColor),
     *   recognizeOverApps, hideDeviceVolumeBar, solidSystemBars, hideNavigationBarOnLyrics,
     *   hideStatusBarOnLyrics, keepScreenOnLyrics, hapticStrength (Android's own), wideLayout and
     *   sidePlayer (the window's size), welcome, checkForUpdates, betaUpdates, countUsage (each install's own)
     *   and glassStyleVersion.
     * - library: localFolder, localTree, localTreeName, filterNonMusic (this device's own files),
     *   songCacheMb, cachePlaylists, downloadWifiOnly, smartDownloads, smartDownloadLimit,
     *   smartDownloadMinBattery, smartDownloadMixes and exportDownloads (what it stores, and where).
     * - lyrics: onWidgets and floating (a phone's home screen and overlay). The songs' own offsets
     *   and sources are joined: the sender's go over this device's for the same song.
     *
     * Output devices, bit-perfect and native output choices, the audio cache's place, the window
     * and the mini player are kept by the desktop apart from these settings, and aren't touched.
     */
    fun merge(current: SettingsState, incoming: SettingsState): SettingsState {
        val t = current.theme
        val e = current.equalizer
        val p = current.playback
        val u = current.ui
        val l = current.library
        val ly = current.lyrics
        val inTheme = incoming.theme
        val customFont = inTheme.font == AppFont.CUSTOM
        return incoming.copy(
            recentSearches = current.recentSearches,
            recentAddonSearches = current.recentAddonSearches,
            listOrders = current.listOrders,
            theme = inTheme.copy(
                dynamicColor = t.dynamicColor,
                seedColor = if (inTheme.dynamicColor) t.seedColor else inTheme.seedColor,
                font = if (customFont) t.font else inTheme.font,
                customFontId = t.customFontId,
                customFontName = t.customFontName,
            ),
            equalizer = incoming.equalizer.copy(perOutput = e.perOutput, outputs = e.outputs, headphone = e.headphone),
            playback = incoming.playback.copy(
                floatOutput = p.floatOutput,
                preferUsbDac = p.preferUsbDac,
                bitPerfectUsb = p.bitPerfectUsb,
                bitPerfectOutput = p.bitPerfectOutput,
                systemEffects = p.systemEffects,
                dolbyAtmos = p.dolbyAtmos,
                normalizeOnSpeaker = p.normalizeOnSpeaker,
                losslessOffSpeaker = p.losslessOffSpeaker,
                resumeOnConnect = p.resumeOnConnect,
                pauseAtZeroVolume = p.pauseAtZeroVolume,
                resumeAfterOtherApps = p.resumeAfterOtherApps,
                stopOnTaskRemoved = p.stopOnTaskRemoved,
                pauseWhenLeaving = p.pauseWhenLeaving,
            ),
            ui = incoming.ui.copy(
                remotePointerSpeed = u.remotePointerSpeed,
                remoteNaturalScroll = u.remoteNaturalScroll,
                remoteTapToClick = u.remoteTapToClick,
                remoteStartOnTrackpad = u.remoteStartOnTrackpad,
                remoteVolumeKeys = u.remoteVolumeKeys,
                liteMode = u.liteMode,
                liteChecked = u.liteChecked,
                liteSnapshot = u.liteSnapshot,
                performanceProfile = u.performanceProfile,
                saverSnapshot = u.saverSnapshot,
                stillBackdrops = u.stillBackdrops,
                highRefreshRate = u.highRefreshRate,
                refreshRateHz = u.refreshRateHz,
                materialLook = u.materialLook,
                materialSnapshot = u.materialSnapshot,
                recognizeOverApps = u.recognizeOverApps,
                hideDeviceVolumeBar = u.hideDeviceVolumeBar,
                solidSystemBars = u.solidSystemBars,
                hideNavigationBarOnLyrics = u.hideNavigationBarOnLyrics,
                hideStatusBarOnLyrics = u.hideStatusBarOnLyrics,
                keepScreenOnLyrics = u.keepScreenOnLyrics,
                hapticStrength = u.hapticStrength,
                wideLayout = u.wideLayout,
                sidePlayer = u.sidePlayer,
                welcome = u.welcome,
                checkForUpdates = u.checkForUpdates,
                betaUpdates = u.betaUpdates,
                countUsage = u.countUsage,
                glassStyleVersion = u.glassStyleVersion,
            ),
            library = incoming.library.copy(
                localFolder = l.localFolder,
                localTree = l.localTree,
                localTreeName = l.localTreeName,
                filterNonMusic = l.filterNonMusic,
                songCacheMb = l.songCacheMb,
                cachePlaylists = l.cachePlaylists,
                downloadWifiOnly = l.downloadWifiOnly,
                smartDownloads = l.smartDownloads,
                smartDownloadLimit = l.smartDownloadLimit,
                smartDownloadMinBattery = l.smartDownloadMinBattery,
                smartDownloadMixes = l.smartDownloadMixes,
                exportDownloads = l.exportDownloads,
            ),
            lyrics = incoming.lyrics.copy(
                onWidgets = ly.onWidgets,
                floating = ly.floating,
                offsets = joined(ly.offsets, incoming.lyrics.offsets),
                chosen = joined(ly.chosen, incoming.lyrics.chosen),
            ),
        )
    }

    /** [mine] with [theirs] over it, the newest [MAX_PER_SONG] kept as AppSettings keeps them. */
    private fun <V> joined(mine: Map<String, V>, theirs: Map<String, V>): Map<String, V> {
        if (theirs.isEmpty() || theirs == mine) return mine
        val all = LinkedHashMap(mine)
        for ((k, v) in theirs) { all.remove(k); all[k] = v }
        return all.entries.toList().takeLast(MAX_PER_SONG).associate { it.toPair() }
    }
}
