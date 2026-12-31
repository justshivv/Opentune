package com.opentune

import android.app.Application
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.crossfade
import com.opentune.data.Http
import com.opentune.data.MusicRepository
import com.opentune.data.subsonic.Subsonic
import com.opentune.ui.ScreenCache
import okio.Path.Companion.toOkioPath

class OpenTuneApp : Application(), SingletonImageLoader.Factory {
    /**
     * Artwork on the app's shared HTTP client (warm connections to Google's
     * image hosts), a fifth of memory for decoded images and 100 MB on disk,
     * with a short cross-fade as each one lands.
     */
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                // The same picture asked for several times at once is downloaded once.
                add(com.opentune.ui.components.OneFetchPerImage())
                // A station's small favicon becomes a square cover rather than a stretched blur.
                add(com.opentune.ui.components.StationLogos())
                add(OkHttpNetworkFetcherFactory(callFactory = { Http.client }))
                add(coil3.svg.SvgDecoder.Factory())
                add(coil3.map.Mapper<String, String> { data, _ -> com.opentune.data.library.LibraryArtwork.local(data) })
                // Else a downloaded song's own cover, saved with its file, so lists show it offline too.
                add(coil3.map.Mapper<String, String> { data, _ ->
                    if (data.startsWith("https://") || data.startsWith("http://")) com.opentune.data.download.Downloads.artForArtwork(data) else null
                })
                // A cover on your own server is stored without credentials; sign it here.
                add(coil3.map.Mapper<String, String> { data, _ -> if (Subsonic.isCoverRef(data)) Subsonic.resolveCover(data) else null })
            }
            .memoryCache { MemoryCache.Builder().maxSizePercent(context, 0.2).build() }
            .diskCache {
                DiskCache.Builder()
                    .directory(context.cacheDir.resolve("image_cache").toOkioPath())
                    .maxSizeBytes(100L * 1024 * 1024)
                    .build()
            }
            .crossfade(200)
            .build()

    /**
     * The system is choosing which background processes to close: hand back
     * every cache that can be rebuilt (decoded artwork, loaded pages, widget
     * covers) so this process is a smaller, later victim while paused and
     * locked. Nothing here is state: the queue, settings and navigation live
     * elsewhere and are untouched.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            ScreenCache.clear()
            com.opentune.widget.HubWidgets.trimCovers()
            SingletonImageLoader.get(this).memoryCache?.clear()
        }
    }

    override fun onCreate() {
        super.onCreate()
        // First, so a crash anywhere after this is kept for Export diagnostics.
        com.opentune.data.CrashLog.install(this)
        // The listener's country for YouTube's suggestions, also when the app starts from
        // Android Auto or the widget and the activity (which sets it again) never opens.
        // Two telephony calls are not first-frame work: they land beside it, and the
        // activity asks again itself, for a language changed since.
        Thread({ com.opentune.data.innertube.Innertube.regionOverride = com.opentune.data.UserCountry.quick(this) }, "startup-country")
            .apply { isDaemon = true }.start()
        // The home-screen widget follows the shared player service.
        com.opentune.data.AppHooks.onPlayerChanged = { context, player ->
            com.opentune.widget.NowPlayingWidget.refresh(context, player)
            com.opentune.lyrics.LyricsOutside.onPlayer(player)
        }
        // The notification's covers through the app's image cache, shared with the player's.
        com.opentune.playback.PlaybackHooks.sessionArtwork = { SessionArtwork(it) }
        com.opentune.data.AppHooks.onPlayerStopped = { context ->
            com.opentune.widget.NowPlayingWidget.stopped(context)
            com.opentune.lyrics.LyricsOutside.onPlayer(null)
        }
        java.util.Locale.setDefault(com.opentune.ui.theme.AppLanguages.wrap(this).resources.configuration.locales[0])
        // The words on every screen, in the chosen language (the phone's own when none is chosen).
        com.opentune.i18n.Tr.use(this, com.opentune.ui.theme.AppLanguages.selected(this).tag)
        // Telegram as a music source runs on TDLib, which only the phone app carries, and only a
        // build with the library in it (see third_party/tdlib): without it Telegram shows as unavailable.
        if (com.opentune.telegram.TdlibPresence.packaged(this)) {
            com.opentune.data.telegram.Telegram.clientFactory = { com.opentune.telegram.TdlTelegramClient() }
        }
        com.opentune.data.Core.init(this)
        // The first screen's colours, beside its layout rather than in the middle of it.
        com.opentune.ui.theme.EarlyScheme.start(
            com.opentune.data.settings.AppSettings.theme.value,
            systemDark = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                    android.content.res.Configuration.UI_MODE_NIGHT_YES,
        )
        // Tips at first use: which were seen, and none while the welcome is up.
        // Kept here, not deferred: MainActivity counts this launch before the
        // gate opens, and an init landing after that count would overwrite it
        // from preferences, so the launch-gated tip would never advance and a
        // tip dismissed meanwhile would come back when init reloads the seen set.
        com.opentune.data.tips.Tips.init(this)
        com.opentune.data.tips.Tips.welcoming = {
            com.opentune.data.settings.AppSettings.ui.value.welcome == com.opentune.data.settings.WelcomeState.DUE
        }
        // Settings › Equalizer › Each output its own: follows the output from
        // now on. Registering the route callbacks is not first-frame work; it
        // starts beside it, and starting applies the current output's curve,
        // so nothing plays with the wrong one beyond that moment.
        Thread({ com.opentune.playback.OutputEqualizer.start(this) }, "startup-equalizer")
            .apply { isDaemon = true }.start()
        // After the gate, and after the store lane: the phone asks the person
        // before letting a device into their Connect group. Setting this is
        // also what restarts Connect's session, which is why it must wait for
        // Connect's own init on the lane: the player attaches while the app
        // mounts, before the group is read, and that attach alone would leave
        // Connect silent for the session. This setter restarts it with both
        // the group and the player present.
        com.opentune.data.OpeningGate.afterOpening {
            com.opentune.data.Core.afterStartup { com.opentune.data.connect.Connect.answersKnocks = true }
        }
        // The welcome is settled after the gate and after the store lane, so
        // history, library, downloads, account and followed artists have all
        // landed before anyone is judged new or existing. Posted to the main
        // thread, where every other settings write happens. A fresh install
        // therefore shows the opening first and the welcome at landing; an
        // existing user is settled to seen and never sees either change.
        com.opentune.data.OpeningGate.afterOpening {
            com.opentune.data.Core.afterStartup {
                android.os.Handler(android.os.Looper.getMainLooper()).post { com.opentune.data.Welcome.settle(this) }
            }
        }
        // Behind the opening gate, one task each (registered after Core's, so
        // they run after its deferred work): icons, shortcuts and widgets
        // wait for the mark, and none of them lands as one burst at landing.
        // A launcher icon that's no longer offered (Kitty, Chef, Ember) becomes Classic.
        com.opentune.data.OpeningGate.afterOpening { com.opentune.ui.settings.retireAppIcons(this) }
        // The icon's long-press shortcuts, published again only for a new version or language.
        com.opentune.data.OpeningGate.afterOpening { com.opentune.ui.LauncherShortcuts.update(this) }
        // The "What's this song?" widget's tap: the card over other apps, or the app, as allowed now.
        com.opentune.data.OpeningGate.afterOpening { com.opentune.widget.RecognizeWidget.refresh(this) }
        // Lyrics on widgets and floating over other apps; each does nothing until turned on.
        com.opentune.data.OpeningGate.afterOpening { com.opentune.lyrics.FloatingLyrics.install(this) }
        com.opentune.data.OpeningGate.afterOpening {
            com.opentune.lyrics.LyricsOutside.install(this, com.opentune.widget.WidgetLyrics, com.opentune.lyrics.FloatingLyrics)
        }
        // Spotify's personal song radio, when Spotify is connected; the cookie stays with the WebView.
        com.opentune.data.spotify.SpotifyWebPlayer.account = {
            if (com.opentune.ui.spotify.SpotifyConnection.connected.value) com.opentune.ui.spotify.SpotifyConnection.cookie() else null
        }
        // Last session's Home, decoded off the main thread and shown at once
        // while the fresh one loads. Kept under the country and language it
        // was made for: opened somewhere else, Home is fetched afresh. When
        // the decode lands before Home's loader exists, the seed goes to the
        // screen cache as before; when the loader already started, the
        // repository publishes the seed through homeMore instead, so the
        // shelves are never lost between the two and never shown twice.
        MusicRepository.init(this) { saved, locale, savedAt, cacheable ->
            if (saved != null && cacheable) {
                ScreenCache.put(com.opentune.ui.home.homeCacheKey(locale = locale ?: MusicRepository.homeLocale()), saved, at = savedAt)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // The phone's language changed: follow it, when the app is set to.
        com.opentune.i18n.Tr.use(this, com.opentune.ui.theme.AppLanguages.selected(this).tag)
        com.opentune.ui.LauncherShortcuts.update(this)
    }
}
