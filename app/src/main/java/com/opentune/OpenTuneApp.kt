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

    override fun onCreate() {
        super.onCreate()
        // First, so a crash anywhere after this is kept for Export diagnostics.
        com.opentune.data.CrashLog.install(this)
        // The listener's country for YouTube's suggestions, also when the app starts from
        // Android Auto or the widget and the activity (which sets it again) never opens.
        com.opentune.data.innertube.Innertube.regionOverride = com.opentune.data.UserCountry.quick(this)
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
        // The phone asks the person before letting a device into their Connect group.
        com.opentune.data.connect.Connect.answersKnocks = true
        // Tips at first use: which were seen, and none while the welcome is up.
        com.opentune.data.tips.Tips.init(this)
        com.opentune.data.tips.Tips.welcoming = {
            com.opentune.data.settings.AppSettings.ui.value.welcome == com.opentune.data.settings.WelcomeState.DUE
        }
        // Settings › Equalizer › Each output its own: follows the output from now on.
        com.opentune.playback.OutputEqualizer.start(this)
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
        // Last session's Home, shown at once and refreshed in the background.
        // Kept under the country and language it was made for: opened somewhere else, Home is fetched afresh.
        MusicRepository.init(this)?.let { saved ->
            ScreenCache.put(com.opentune.ui.home.homeCacheKey(locale = MusicRepository.savedHomeLocale ?: MusicRepository.homeLocale()), saved, at = MusicRepository.homeSavedAt)
        }
        // After history, library, downloads and account: they tell an existing user from a new one.
        com.opentune.data.Welcome.settle(this)
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // The phone's language changed: follow it, when the app is set to.
        com.opentune.i18n.Tr.use(this, com.opentune.ui.theme.AppLanguages.selected(this).tag)
        com.opentune.ui.LauncherShortcuts.update(this)
    }
}
