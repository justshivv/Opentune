package com.opentune.data

import android.app.Application
import android.content.Context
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
        AppLog.keepIn(app.noBackupFilesDir)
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
        // Before the first frame, only what that frame itself reads, what a
        // later start would lose for the whole session, and assignments too
        // cheap to move: settings (theme, icon, opening), the update lock
        // MainActivity's first composition collects (a locked build must
        // never flash Home first), and three directory assignments whose
        // absence is not a default but a loss (the saved queue would read
        // as none for a service start; Spotify picks would mint an
        // unpersisted device id and miss the kept session; a stream's
        // loudness kept before its store was read would be saved over
        // every one kept before).
        // Asked first: reading the settings may write them.
        val savedSettings = app.getSharedPreferences("settings", Context.MODE_PRIVATE).all.isNotEmpty()
        AppSettings.init(app)
        // Before the lane below makes the stores' files, whose absence is what tells a new install.
        if (phone) Welcome.settleIfNew(app, savedSettings)
        if (phone) com.opentune.data.UpdateLock.init(app)
        QueueStore.init(app)
        com.opentune.data.spotify.SpotifyWebPlayer.init(app)
        // A file assignment and a read queued on its own thread (see above).
        com.opentune.playback.StreamLoudness.init(app)
        // Everything that reads a store off disk runs on one background
        // lane, started now so it races the splash and the opening instead
        // of standing in front of the first frame. One lane, in dependency
        // order, so a weak phone's storage is never thrashed by parallel
        // decodes; each store publishes through its StateFlow, so screens
        // composed meanwhile fill in as it lands. The reader table with
        // this change proves each move: what reads it first, what it reads
        // before init, and what brings it back.
        startStoreLane(app, phone, form)
        // Behind the opening gate, one task each: the gate releases them one
        // per main-looper turn in registration order, so landing never pays
        // the whole backlog as one burst. Nothing Home's first composition
        // reads is in here (see the table with this change); the playback-
        // adjacent ones go first, so a tap at landing finds them ready.
        // Only the phone has an opening to wait for: on the TV and the watch
        // the gate is skipped at the end of this init, and a phone process
        // that starts in the background (a service or widget start) opens it
        // from the playback service or the capped fallback there.
        OpeningGate.afterOpening { InnerTubeXResolver.init(app) }
        // Only where the app set a Telegram client (the phone); a no-op
        // elsewhere. The app sets that client synchronously in its own
        // onCreate, before the gate can open, so the order still holds.
        OpeningGate.afterOpening { com.opentune.data.telegram.Telegram.init(app) }
        // PlaylistSync and NewReleases are on the store lane instead of
        // here: the first must not flush before library and account are
        // read, and the welcome decision after the gate reads the followed
        // artists NewReleases loads.
        OpeningGate.afterOpening { com.opentune.data.lyrics.LyricsDisk.init(app) }
        // Not on a watch: nothing there reads the kept covers, and at every start it went through the
        // whole library's (a hash and a file each) and fetched the missing ones at full size.
        OpeningGate.afterOpening { if (form != "watch") com.opentune.data.library.LibraryArtwork.init(app) }
        // On a watch a little after it opens: the whole liked list, page by page, took the CPU from its first screens.
        // After the stores: compared with a library not read yet, every song unliked elsewhere came back.
        OpeningGate.afterOpening { afterStartup { com.opentune.data.library.LikedSync.init(startAfterMs = if (form == "watch") 20_000 else 0) } }
        OpeningGate.afterOpening { com.opentune.data.lyrics.LyricsTranslator.init(app) }
        OpeningGate.afterOpening { if (usesAudioAddons(form)) com.opentune.data.addons.AddonRefreshWorker.schedule(app) }
        OpeningGate.afterOpening { com.opentune.data.history.ListenedCollections.init(app) }
        OpeningGate.afterOpening { com.opentune.data.covers.ArtistPhotos.init(app) }
        OpeningGate.afterOpening { com.opentune.data.metadata.ArtistGenres.init(app) }
        OpeningGate.afterOpening { com.opentune.data.history.MixSnapshots.init(app) }
        OpeningGate.afterOpening { com.opentune.data.reco.HomeEngagement.init(app) }
        OpeningGate.afterOpening { com.opentune.data.together.Together.init(app) }
        OpeningGate.afterOpening { LastFm.init(app) }
        OpeningGate.afterOpening { ListenBrainz.init(app) }
        OpeningGate.afterOpening { com.opentune.data.discord.DiscordRpc.init(app) }
        // On a thread of its own: it opens its token with the phone's keystore, which can take long to answer.
        OpeningGate.afterOpening { Thread({ step { com.opentune.cast.MaServer.init(app) } }, "startup-ma").apply { isDaemon = true }.start() }
        OpeningGate.afterOpening { com.opentune.cast.RecentCasts.init(app) }
        OpeningGate.afterOpening { com.opentune.data.reco.TasteModel.init(app) }
        OpeningGate.afterOpening { com.opentune.data.reco.ListeningHabits.init(app) }
        OpeningGate.afterOpening { com.opentune.data.reco.SongTraitStore.init(app) }
        OpeningGate.afterOpening { com.opentune.data.reco.PlaylistListens.init(app) }
        OpeningGate.afterOpening { com.opentune.data.audiobooks.Audiobooks.init(app) }
        OpeningGate.afterOpening { com.opentune.data.radio.Radio.ensure(app) }
        OpeningGate.afterOpening { com.opentune.data.podcasts.Podcasts.init(app) }
        OpeningGate.afterOpening { com.opentune.data.innertube.VideoAvailability.init(app) }
        OpeningGate.afterOpening { AlbumCovers.init(app) }
        OpeningGate.afterOpening { com.opentune.data.spotify.SpotifySync.init(app) }
        OpeningGate.afterOpening { AutoEq.init(app) }
        OpeningGate.afterOpening { com.opentune.data.lossless.SaavnMatches.init(app) }
        OpeningGate.afterOpening { com.opentune.playback.PreloadPlanner.init(app) }
        OpeningGate.afterOpening { com.opentune.data.download.DownloadedLists.init(app) }
        if (phone) OpeningGate.afterOpening { com.opentune.data.UpdateCheck.init(app) }
        if (phone) OpeningGate.afterOpening { com.opentune.data.UpdateCheck.schedule(app) }
        if (phone) OpeningGate.afterOpening { com.opentune.data.Usage.init(app) }
        if (phone) OpeningGate.afterOpening { com.opentune.data.download.SmartDownloads.init(app) }
        // After the stores too: with the followed artists not read yet, each one looked unfollowed here,
        // and was unsubscribed from on YouTube Music.
        if (phone) OpeningGate.afterOpening { afterStartup { com.opentune.data.releases.ArtistSync.init(app) } }
        // How the app was closed the last times, for "Copy log".
        if (phone) OpeningGate.afterOpening { AppExits.note(app) }
        // One-off cleanups of what earlier versions kept; nothing reads either.
        // Spotify sign-in is gone; drop any tokens an earlier version kept.
        OpeningGate.afterOpening { app.deleteSharedPreferences("spotify") }
        // The waveform seek bar is gone; drop the waveforms an earlier version saved.
        OpeningGate.afterOpening {
            java.io.File(app.filesDir, "waveforms").takeIf { it.exists() }?.let { dir -> Thread { dir.deleteRecursively() }.start() }
        }
        if (phone) {
            // A launch reaches begin()/skip() moments after this; the
            // fallback is only for a start that never shows the opening.
            // Four seconds is generous for the activity to arrive on a weak
            // phone, and a background start that plays opens the gate from
            // the playback service at once instead of waiting even that.
            OpeningGate.armFallback(4_000)
        } else {
            // No opening ever plays on the TV or the watch, so nothing here
            // may wait for one: the gate opens now and its queue still runs
            // one task per turn, after the first frame (see OpeningGate).
            OpeningGate.skip()
        }
    }

    // ---- The store lane ---------------------------------------------------
    // One background thread reading every store the first frame does not
    // need, in the order they depend on each other. Completion is a latch
    // other startup work can wait on without blocking a frame: Home's
    // first load waits (bounded) for the account, so it never fetches as a
    // guest and then again signed in; the welcome decision and Connect's
    // knock answering register with [afterStartup], so neither can judge
    // or restart from stores that have not landed yet.

    private val laneStarted = java.util.concurrent.atomic.AtomicBoolean(false)
    private val accountReady = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val startupDone = kotlinx.coroutines.CompletableDeferred<Unit>()
    private val startupWaiters = mutableListOf<() -> Unit>()

    /** Runs [work] once every store on the lane has landed, or at once if they have. */
    fun afterStartup(work: () -> Unit) {
        val now = synchronized(startupWaiters) {
            if (startupDone.isCompleted) true else {
                startupWaiters += work
                false
            }
        }
        if (now) runCatching(work).onFailure { DebugLog.w("Core", "Startup work failed", it) }
    }

    /**
     * Waits until the account store has landed (its cookie is what Home's
     * first load is made with). Returns at once when the lane never
     * started, so a caller outside a full app start never waits on it.
     */
    internal suspend fun awaitAccountReady() {
        if (laneStarted.get()) accountReady.await()
    }

    /** Waits until every store on the lane has landed; at once when the lane never started. */
    internal suspend fun awaitStartup() {
        if (laneStarted.get()) startupDone.await()
    }

    private fun startStoreLane(app: Application, phone: Boolean, form: String) {
        if (!laneStarted.compareAndSet(false, true)) return
        Thread({
            // Cheap preference reads first, so the covers, banners and
            // data policy Home collects are right before the heavy decodes.
            step { Subsonic.init(app) }
            step { com.opentune.data.config.HomeDismissals.init(app) }
            step { DataPolicy.init(app) }
            step { com.opentune.data.config.RemoteConfig.init(app) }
            step { UpgradedTracks.init(app) }
            // The account before Home's load can be made as a guest; the
            // latch opens even if the read fails, so Home is never held
            // hostage by it (its own account watch reloads on a late
            // sign-in publish either way).
            try {
                AccountStore.init(app, KeystoreSealer("opentune.account.session"))
            } catch (e: Throwable) {
                // A store that will not read leaves its signed-out default;
                // the lane and the latch carry on. Kept in the log: a silent
                // signed-out start is otherwise impossible to tell from one.
                DebugLog.w("Core", "Account store could not be read", e)
            } finally {
                accountReady.complete(Unit)
            }
            step { History.init(app) }
            step { LibraryStore.init(app) }
            // After the library: the download index takes its artist lines
            // from it. After the account: the library cache keys its pages
            // by the signed-in owner.
            step { Downloads.init(app) }
            step { com.opentune.data.library.LibraryCache.init(app) }
            // Connect's group secret is sealed in the keystore; reading it
            // here keeps that off the first frame. Attaching the player
            // before this lands is safe only because the app answers
            // knocks after startup (see OpenTuneApp), and that setter
            // restarts the session with the group and player now present.
            step { com.opentune.data.connect.Connect.init(app, form) }
            // Lossless comes from the audio add-ons on the TV as well as on
            // the phone: both keep the catalog fresh, so the TV is not left
            // with none. A watch has no add-ons.
            step {
                com.opentune.data.addons.AddonStore.init(app)
                com.opentune.data.addons.AddonOutput.init(app)
                com.opentune.data.addons.AddonStore.onChanged = com.opentune.data.lossless.ExternalStreams::retryLookups
                // A lossless lookup made before the catalog landed missed
                // with no add-ons to ask and would never retry on its own:
                // init does not fire onChanged, so ask again now.
                com.opentune.data.lossless.ExternalStreams.retryLookups()
            }
            step { LoudnessStore.init(app) }
            step { com.opentune.data.local.LocalLoudness.init(app) }
            step { com.opentune.data.library.ResumePoints.init(app) }
            // After library and account: it sends playlist changes still
            // waiting, when signed in.
            step { com.opentune.data.library.PlaylistSync.init(app) }
            if (phone) step { com.opentune.data.releases.NewReleases.init(app) }
            val waiters = synchronized(startupWaiters) {
                startupDone.complete(Unit)
                startupWaiters.toList().also { startupWaiters.clear() }
            }
            waiters.forEach { runCatching(it).onFailure { e -> DebugLog.w("Core", "Startup work failed", e) } }
        }, "startup-stores").apply { isDaemon = true }.start()
    }

    /** One store on the lane: a failure leaves its default and never stops the rest. */
    private fun step(work: () -> Unit) {
        runCatching(work).onFailure { DebugLog.w("Core", "A store could not be read at startup", it) }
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
        // While the store lane is still reading, the flows hold their
        // empty defaults: flushing then could write an empty index over
        // the one being read. Nothing the person changed can be waiting
        // yet either, so only settings go out.
        if (!startupDone.isCompleted) {
            com.opentune.data.settings.AppSettings.flush()
            return
        }
        LibraryStore.flush()
        History.flush()
        com.opentune.data.history.ListenedCollections.flush()
        Downloads.flush()
        com.opentune.data.telegram.Telegram.flush()
        com.opentune.data.settings.AppSettings.flush()
        // Last: it may wait a moment for a figure being worked out.
        com.opentune.playback.StreamLoudness.flush()
    }
}
