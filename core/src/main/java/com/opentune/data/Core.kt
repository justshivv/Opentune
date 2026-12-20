package com.opentune.data

import android.app.Application
import com.opentune.data.account.AccountStore
import com.opentune.data.autoeq.AutoEq
import com.opentune.data.covers.AlbumCovers
import com.opentune.data.download.Downloads
import com.opentune.data.history.History
import com.opentune.data.innertube.InnerTubeXResolver
import com.opentune.data.innertube.UpgradedTracks
import com.opentune.data.lastfm.LastFm
import com.opentune.data.library.LibraryStore
import com.opentune.data.listenbrainz.ListenBrainz
import com.opentune.data.settings.AppSettings
import com.opentune.data.subsonic.Subsonic
import com.opentune.playback.QueueStore

/** Starts the shared services, in the order they depend on each other. */
object Core {
    /**
     * [phone] is false on the TV and the watch, which leave out what only the phone does:
     * new-release alerts, update checks and usage counts. Every form that can play lossless
     * keeps the audio add-on catalog fresh (see [usesAudioAddons]); a watch has no add-ons.
     */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun init(app: Application, phone: Boolean = true, form: String = if (phone) "phone" else "tv") {
        // Media3's warnings and errors (a failed load, a decoder that won't
        // start) into the app's own log as well as logcat, for "Copy log".
        androidx.media3.common.util.Log.setLogger(object : androidx.media3.common.util.Log.Logger {
            private val system = androidx.media3.common.util.Log.Logger.DEFAULT
            override fun d(tag: String, message: String, throwable: Throwable?) = system.d(tag, message, throwable)
            override fun i(tag: String, message: String, throwable: Throwable?) = system.i(tag, message, throwable)
            override fun w(tag: String, message: String, throwable: Throwable?) {
                AppLog.add('W', tag, message, throwable)
                system.w(tag, message, throwable)
            }
            override fun e(tag: String, message: String, throwable: Throwable?) {
                AppLog.add('E', tag, message, throwable)
                system.e(tag, message, throwable)
            }
        })
        AppSettings.init(app)
        DataPolicy.init(app)
        com.opentune.data.config.RemoteConfig.init(app)
        com.opentune.data.addons.AddonStore.init(app)
        com.opentune.data.addons.AddonOutput.init(app)
        com.opentune.data.addons.AddonStore.onChanged = com.opentune.data.lossless.ExternalStreams::retryLookups
        // Lossless comes from the audio add-ons on the TV as well as on the phone: both keep
        // the catalog fresh, so the TV is not left with none. A watch has no add-ons.
        History.init(app)
        LoudnessStore.init(app)
        com.opentune.data.local.LocalLoudness.init(app)
        UpgradedTracks.init(app)
        QueueStore.init(app)
        com.opentune.data.connect.Connect.init(app, form)
        Subsonic.init(app)
        // Only where the app set a Telegram client (the phone); a no-op elsewhere.
        com.opentune.data.telegram.Telegram.init(app)
        com.opentune.data.config.HomeDismissals.init(app)
        if (phone) com.opentune.data.UpdateLock.init(app)
        // Spotify sign-in is gone; drop any tokens an earlier version kept.
        app.deleteSharedPreferences("spotify")
        // The waveform seek bar is gone; drop the waveforms an earlier version saved.
        java.io.File(app.filesDir, "waveforms").takeIf { it.exists() }?.let { dir -> Thread { dir.deleteRecursively() }.start() }
        com.opentune.data.library.ResumePoints.init(app)
        com.opentune.data.spotify.SpotifyWebPlayer.init(app)
        LibraryStore.init(app)
        Downloads.init(app)
        com.opentune.data.lyrics.LyricsDisk.init(app)
        AccountStore.init(app, KeystoreSealer("opentune.account.session"))
        com.opentune.data.library.LibraryCache.init(app)
        // After library and account: it sends playlist changes still waiting, when signed in.
        com.opentune.data.library.PlaylistSync.init(app)
        // After the account and the followed artists: it keeps them in step with YouTube Music's subscriptions.
        InnerTubeXResolver.init(app)
        // Behind the opening gate: nothing Home's first frame reads is in here
        // (see the table with this change). The fallback runs it anyway when no
        // opening plays in this process (a service or widget start), capped.
        val deferred = {
            // Not on a watch: nothing there reads the kept covers, and at every start it went through the
            // whole library's (a hash and a file each) and fetched the missing ones at full size.
            if (form != "watch") com.opentune.data.library.LibraryArtwork.init(app)
            // On a watch a little after it opens: the whole liked list, page by page, took the CPU from its first screens.
            com.opentune.data.library.LikedSync.init(startAfterMs = if (form == "watch") 20_000 else 0)
            com.opentune.data.lyrics.LyricsTranslator.init(app)
            if (usesAudioAddons(form)) com.opentune.data.addons.AddonRefreshWorker.schedule(app)
            com.opentune.data.history.ListenedCollections.init(app)
            com.opentune.data.covers.ArtistPhotos.init(app)
            com.opentune.data.metadata.ArtistGenres.init(app)
            com.opentune.data.history.MixSnapshots.init(app)
            com.opentune.data.reco.HomeEngagement.init(app)
            com.opentune.data.together.Together.init(app)
            LastFm.init(app)
            ListenBrainz.init(app)
            com.opentune.data.discord.DiscordRpc.init(app)
            com.opentune.cast.MaServer.init(app)
            com.opentune.cast.RecentCasts.init(app)
            com.opentune.data.reco.TasteModel.init(app)
            com.opentune.data.reco.ListeningHabits.init(app)
            com.opentune.data.reco.SongTraitStore.init(app)
            com.opentune.data.reco.PlaylistListens.init(app)
            com.opentune.data.audiobooks.Audiobooks.init(app)
            com.opentune.data.radio.Radio.init(app)
            com.opentune.data.podcasts.Podcasts.init(app)
            com.opentune.data.innertube.VideoAvailability.init(app)
            AlbumCovers.init(app)
            com.opentune.data.spotify.SpotifySync.init(app)
            AutoEq.init(app)
            com.opentune.data.lossless.SaavnMatches.init(app)
            com.opentune.playback.PreloadPlanner.init(app)
            com.opentune.data.download.DownloadedLists.init(app)
            if (phone) { com.opentune.data.releases.NewReleases.init(app); com.opentune.data.UpdateCheck.init(app); com.opentune.data.UpdateCheck.schedule(app); com.opentune.data.Usage.init(app) }
            if (phone) com.opentune.data.download.SmartDownloads.init(app)
            if (phone) com.opentune.data.releases.ArtistSync.init(app)
        }
        OpeningGate.afterOpening(deferred)
        // Safety for a background start with no opening to release the gate;
        // when an opening plays, begin() re-arms this tied to the animation,
        // so deferred work never lands in the middle of it.
        OpeningGate.armFallback(8_000)
    }

    /**
     * Whether this form reads the audio add-on catalog: every form that can stream lossless.
     * The watch has no add-ons, so it is the one left out.
     */
    internal fun usesAudioAddons(form: String): Boolean = form != "watch"

    /**
     * Saves at once what's still waiting for its save (each store waits a moment
     * after a change, so a run of changes is written once): the app is leaving
     * the screen or the player is closing, and the process may go any moment.
     */
    fun flush() {
        LibraryStore.flush()
        History.flush()
        com.opentune.data.history.ListenedCollections.flush()
        Downloads.flush()
        com.opentune.data.telegram.Telegram.flush()
        com.opentune.data.settings.AppSettings.flush()
    }
}
