package com.opentune

import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import com.opentune.data.account.AccountStore
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.WelcomeState
import com.opentune.ui.AppRoot
import com.opentune.ui.welcome.WelcomeScreen
import com.opentune.ui.Links
import com.opentune.ui.PlayerViewModel
import com.opentune.ui.components.Opening
import com.opentune.ui.components.HomeShellConfig
import com.opentune.ui.components.OpeningHomeShell
import com.opentune.ui.home.shellSectionsFor
import com.opentune.ui.components.OpeningReveal
import com.opentune.ui.theme.OpenTuneTheme
import com.opentune.ui.theme.rememberArtworkSeed
import com.opentune.ui.player.HeldInPictureInPicture
import com.opentune.ui.player.PictureInPicture
import com.opentune.ui.player.PictureInPictureContent
import com.opentune.ui.player.PipHost
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged

class MainActivity : ComponentActivity(), PipHost {
    /** The restored page has posted its first frame; the starting window may go. */
    @Volatile private var restoreFrameReady = false
    override fun attachBaseContext(newBase: android.content.Context) {
        super.attachBaseContext(com.opentune.ui.theme.AppLanguages.wrap(newBase))
    }

    /** The small window's Previous, Play or Pause, and Next; only this app's own broadcasts reach it. */
    private val pipControls = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: Intent) {
            if (intent.action != PictureInPicture.ACTION) return
            when (PictureInPicture.Control.of(intent.getIntExtra(PictureInPicture.EXTRA_CONTROL, -1))) {
                PictureInPicture.Control.PREVIOUS -> playerVm.skipPrevious()
                PictureInPicture.Control.PLAY -> if (!playerVm.isPlaying.value) playerVm.togglePlayPause()
                PictureInPicture.Control.PAUSE -> if (playerVm.isPlaying.value) playerVm.togglePlayPause()
                PictureInPicture.Control.NEXT -> playerVm.skipNext()
                null -> Unit
            }
        }
    }

    /** The last shape the small window was given, kept for a song without video so it doesn't jump. */
    private var pipAspect: android.util.Rational? = null

    /** What the small window would be told now: the picture's shape and place, the buttons, whether Home goes into it. */
    private fun pipSpec(): PictureInPicture.Spec {
        val vm = playerVm
        val videoMode = vm.videoMode.value
        val aspect = PictureInPicture.aspect(if (videoMode) com.opentune.ui.player.videoAspect(vm.player.videoSize.value) else 0f)
            ?: pipAspect ?: PictureInPicture.aspect(16f / 9f)
        pipAspect = aspect
        val song = vm.currentSong.value
        return PictureInPicture.Spec(
            aspect = aspect,
            sourceRect = PictureInPicture.bounds.value,
            playing = vm.isPlaying.value,
            hasNext = vm.hasNext.value,
            autoEnter = PictureInPicture.autoEnter(
                allowed = PictureInPicture.allowed.value,
                videoMode = videoMode,
                playerShowsVideo = PictureInPicture.showing.value.isNotEmpty(),
                playing = vm.isPlaying.value,
                inWindow = PictureInPicture.active.value,
            ),
            title = song?.title,
            subtitle = song?.artist,
        )
    }

    override fun enterPictureInPicture(): Boolean {
        if (!PictureInPicture.isAllowed(this)) return false
        return runCatching { enterPictureInPictureMode(PictureInPicture.params(this, pipSpec())) }
            .onFailure { com.opentune.data.DebugLog.w("MainActivity", "Picture-in-picture refused", it) }
            .getOrDefault(false)
    }

    /** Keeps Android told what the small window should be, as the song, its picture and its play state change. */
    @OptIn(kotlinx.coroutines.FlowPreview::class)
    private fun watchPictureInPicture() {
        val vm = playerVm
        val song = kotlinx.coroutines.flow.combine(vm.videoMode, vm.isPlaying, vm.hasNext, vm.player.videoSize, vm.currentSong) { a, b, c, d, e -> listOf(a, b, c, d, e?.videoId, e?.title) }
        val pip = kotlinx.coroutines.flow.combine(
            PictureInPicture.allowed, PictureInPicture.active, PictureInPicture.showing,
            // Its place moves with every frame of a drag or an easing: told once it settles.
            PictureInPicture.bounds.debounce(PIP_BOUNDS_SETTLE_MS),
        ) { a, b, c, d -> listOf(a, b, c.isNotEmpty(), d) }
        lifecycleScope.launch {
            kotlinx.coroutines.flow.combine(song, pip) { a, b -> a + b }
                .distinctUntilChanged()
                .collect {
                    // Only where the window exists at all: elsewhere Android refuses the call.
                    if (!PictureInPicture.allowed.value) return@collect
                    runCatching { setPictureInPictureParams(PictureInPicture.params(this@MainActivity, pipSpec())) }
                        .onFailure { com.opentune.data.DebugLog.w("MainActivity", "Couldn't update picture-in-picture", it) }
                }
        }
    }

    /** Home pressed: before Android 12 (which goes in on its own, see PictureInPicture.params), into the small window while a video plays in the player. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && pipSpec().autoEnter) enterPictureInPicture()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        // Out of it by expanding: the app shows again as it was. Swiped away: the activity
        // stops as when leaving the app, and the music plays on as it does then.
        PictureInPicture.setActive(isInPictureInPictureMode)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(pipControls) }
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        com.opentune.playback.AppOnScreen.shown.value = false
        com.opentune.ui.components.GlassPerformance.unwatch(this)
        com.opentune.ui.FrameWatch.unwatch(this)
        if (!isChangingConfigurations) com.opentune.ui.settings.SeasonalIcon.leftScreen(this)
        // Off the screen, the app can be closed at any moment: a like or a playlist change made
        // just before was still waiting for its save, and was lost.
        Thread { com.opentune.data.Core.flush() }.start()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Before anything else: the splash hands over to the opening mark under it.
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            // A return after the process was closed while away: the system
            // starting window is already up and the opening never plays on a
            // return, so hold that window only until the restored page's
            // first frame is ready to land under it, hard-capped so a slow
            // mount can never trap the return on the mark.
            com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.RESTORE)
            val deadline = android.os.SystemClock.uptimeMillis() + RESTORE_SPLASH_CAP_MS
            splash.setKeepOnScreenCondition {
                !restoreFrameReady && android.os.SystemClock.uptimeMillis() < deadline
            }
            window.decorView.post { window.decorView.post { restoreFrameReady = true } }
        }
        splash.setOnExitAnimationListener { provider ->
            // Leaving, the splash puts the theme's own bar colours back over the page's.
            com.opentune.ui.theme.splashesGone.intValue++
            // A short fade over the same mark in the same place: only the seam goes.
            provider.view.animate().alpha(0f).setDuration(90).withEndAction { provider.remove(); com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.SPLASH_GONE) }.start()
        }
        // Beside the first frame, not before it: these ask the phone's own service, which on a busy
        // phone answers late. The language's region is read here, before the next line changes it.
        val languageRegion = java.util.Locale.getDefault().country
        Thread({
            val country = com.opentune.data.UserCountry.quick(applicationContext, languageRegion)
            com.opentune.data.innertube.Innertube.regionOverride = country
            val season = com.opentune.data.Seasons.at(java.time.LocalDate.now().monthValue, country)
            com.opentune.ui.components.SeasonNow.country = country
            com.opentune.ui.components.SeasonNow.known = true
            runOnUiThread { com.opentune.ui.components.SeasonNow.auto = season }
        }, "startup-country")
            .apply { isDaemon = true }.start()
        java.util.Locale.setDefault(resources.configuration.locales[0])
        enableEdgeToEdge()
        com.opentune.ui.components.GlassPerformance.init(this)
        // The small window's buttons: a receiver no other app can send to.
        androidx.core.content.ContextCompat.registerReceiver(
            this, pipControls, android.content.IntentFilter(PictureInPicture.ACTION),
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        PictureInPicture.setAllowed(PictureInPicture.isAllowed(this))
        PictureInPicture.setActive(isInPictureInPictureMode)
        // Opened afresh, not turned or restored: counts toward the tips that wait for a later launch.
        if (savedInstanceState == null) com.opentune.data.tips.Tips.opened()
        // The opening holds heavy work behind the mark; a link, a restore or a due
        // welcome skips it: the welcome comes first, with no mark over it. So does
        // a warm relaunch in a process that already played it (back out, tap the
        // icon again): the opening is a cold start's, never a return's.
        val opens = savedInstanceState == null && !Opening.played && intent?.action == Intent.ACTION_MAIN &&
                AppSettings.ui.value.openingAnimation && !AppSettings.ui.value.reduceAnimation
        // A new install's welcome plays the mark itself, over its own page, and opens the gate as
        // it lands: the start-up work waits for it there too.
        val chosenSeason = AppSettings.ui.value.openingSeason
        val openingSeason: (() -> com.opentune.data.Season?)? =
            if (chosenSeason == com.opentune.data.settings.OpeningSeason.LOGO) null else ({ com.opentune.ui.components.SeasonNow.opening(chosenSeason) })
        val openingPlays = opens && AppSettings.ui.value.welcome != WelcomeState.DUE
        if (opens) com.opentune.data.OpeningGate.begin() else com.opentune.data.OpeningGate.skip()
        // Watching the small window reads the player view model; when the opening
        // plays that waits until the app has composed under the mark (below), so
        // the first frame is the mark alone.
        if (!openingPlays) watchPictureInPicture()
        if (savedInstanceState == null) receive(intent)
        // An older Android or a phone short of memory: Lite mode, once, before the first frame.
        if (!AppSettings.ui.value.liteChecked) {
            val memory = getSystemService(android.app.ActivityManager::class.java)
            val info = android.app.ActivityManager.MemoryInfo().also { memory?.getMemoryInfo(it) }
            val slow = android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q ||
                    memory?.isLowRamDevice == true || info.totalMem in 1 until LITE_MEMORY_BYTES
            AppSettings.updateUi { (if (slow) com.opentune.data.settings.liteModeApplied(it, true) else it).copy(liteChecked = true) }
        }
        setContent {
            // The whole app: at once below, or in chunks after landing onto the shell. Defining
            // it here composes nothing: the player view model and the refresh-rate
            // effect are only created when this is called.
            val appContent: @androidx.compose.runtime.Composable (mountStage: Int) -> Unit = { mountStage ->
                val vm: PlayerViewModel = viewModel()
                val theme by AppSettings.theme.collectAsState()
                val ui by AppSettings.ui.collectAsState()
                // Battery saver holds the screen at 60 Hz while OpenTune is open; otherwise as chosen.
                val saver = ui.performanceProfile == com.opentune.data.settings.PerformanceProfile.BATTERY_SAVER
                LaunchedEffect(ui.highRefreshRate, ui.refreshRateHz, saver) {
                    if (saver) preferRefreshRate(true, 60) else preferRefreshRate(ui.highRefreshRate, ui.refreshRateHz)
                }
                val song by vm.currentSong.collectAsState()
                val inPip by PictureInPicture.active.collectAsState()
                OpenTuneTheme(theme, artworkSeed = rememberArtworkSeed(song?.thumbnailUrl)) {
                    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        // In the small window only the picture shows; the app is kept just as it was underneath.
                        HeldInPictureInPicture(inPip, inWindow = { isInPictureInPictureMode }) {
                            androidx.compose.foundation.layout.Box {
                                // More than two releases behind, the app is only its update screen until it's updated.
                                val required by com.opentune.data.UpdateLock.required.collectAsState()
                                val behind by com.opentune.data.UpdateLock.behind.collectAsState()
                                LaunchedEffect(required) { if (required != null && vm.isPlaying.value) vm.togglePlayPause() }
                                if (required != null) com.opentune.ui.settings.UpdateRequiredScreen(required!!, behind) else {
                                    // A fresh install's welcome comes first; Home, built after it, starts from the picks.
                                    com.opentune.ui.welcome.WelcomeThenApp(
                                        due = ui.welcome == WelcomeState.DUE,
                                        reduceMotion = ui.reduceAnimation,
                                        welcome = { onLastStep -> WelcomeScreen(onDone = {}, onLastStep = onLastStep) },
                                    ) { stage -> AppRoot(vm, minOf(stage, mountStage)) }
                                }
                                // The floating hosts mount last, with the
                                // rest of the final chunk: nothing they show
                                // can be needed before the page under them.
                                if (mountStage >= com.opentune.ui.MOUNT_HOSTS) {
                                    com.opentune.ui.account.ConfirmPairing()
                                    com.opentune.ui.account.ConfirmWatch()
                                    com.opentune.ui.connect.ConnectKnocks()
                                }
                            }
                        }
                        if (inPip) {
                            val videoMode by vm.videoMode.collectAsState()
                            val videoSize by vm.player.videoSize.collectAsState()
                            val output = PictureInPicture.output
                            PictureInPictureContent(
                                song?.thumbnailUrl,
                                videoMode = videoMode,
                                picture = if (output != null) ({ com.opentune.ui.player.VideoSurface(output, videoSize, Modifier.matchParentSize()) }) else null,
                            )
                        }
                    }
                }
            }
            if (!openingPlays) {
                appContent(Int.MAX_VALUE)
            } else {
                // One opening over the Home shell, decoupled from the
                // app's mount. Frame one is the mark over the shell —
                // top bar, greeting, shelves and dock in their final
                // geometry, static, no collectors — beneath the
                // reveal's opaque field. The settle starts on a short
                // wall-clock deadline from process start, never on app
                // readiness, and nothing else takes the main thread
                // before it. After landing on the shell the app mounts
                // beneath it in chunks — root, pages, chrome, hosts —
                // one chunk per presented frame, so no single
                // composition can freeze the landed shell for seconds
                // and a slow mount still cannot delay the animation,
                // which is already done. The shell covers the partial
                // app and takes its touches until the last chunk has
                // presented; only then does it lift and the gate open,
                // which keeps Home's sections and the publish freeze
                // releasing at gate-open exactly as before. The system
                // bars follow the field actually on screen: white
                // icons on the black opening, then the theme
                // background's own contrast once the shell is there.
                // The shell's shape, read once from what is already known
                // before the first frame: the settings and the
                // configuration as they stand, the hour, and the
                // account's first name where it is already on the phone.
                // Nothing here collects or waits; a configuration that
                // lands during the dive changes the real page, and the
                // shell is replaced by it whole at the lift.
                val shell = remember {
                    val ui = AppSettings.ui.value
                    val runtime = com.opentune.data.config.RemoteConfig.state.value
                    val on = runtime.sections.filter { it.enabled }.map { it.id }.toSet()
                    val hour = java.util.Calendar.getInstance()
                        .get(java.util.Calendar.HOUR_OF_DAY)
                    val greeting = when (hour) {
                        in 5..11 -> "Good morning"
                        in 12..16 -> "Good afternoon"
                        in 17..21 -> "Good evening"
                        else -> "Late night"
                    }
                    val firstName = AccountStore.account.value?.name
                        ?.substringBefore(' ')?.trim()?.takeIf { it.isNotBlank() }
                    val config = HomeShellConfig(
                        poster = ui.pageLayout ==
                                com.opentune.data.settings.PageLayout.POSTER,
                        materialLook = ui.materialLook,
                        streaks = ui.homeStreaks,
                        speedDial = ui.speedDial && "speed-dial" in on,
                        daylist = ui.homeDaylist,
                        quickPicks = "quick-picks" in on,
                        mixes = "mixes" in on,
                        recommendations = "recommendations" in on,
                        liteMode = ui.liteMode,
                        podcasts = ui.podcasts,
                        speedDialTitle = runtime.title("speed-dial", "Speed dial"),
                        quickPicksTitle = runtime.title("quick-picks", "Quick picks"),
                        mixesTitle = runtime.title("mixes", "Made for you today"),
                        hideDockLabels = ui.hideDockLabels,
                    )
                    val dockTabs = buildList {
                        add("Home")
                        if (ui.radioTab) add("Radio")
                        if (ui.podcasts) add("Podcasts")
                        add("Library")
                    }
                    ShellShape(greeting, firstName, config, dockTabs)
                }
                var mountStage by remember { mutableStateOf(0) }
                var mountComplete by remember { mutableStateOf(false) }
                var overlayDone by remember { mutableStateOf(false) }
                LaunchedEffect(Unit) {
                    withFrameNanos { }
                    com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.FIRST_FRAME)
                }
                LaunchedEffect(overlayDone) {
                    if (!overlayDone) return@LaunchedEffect
                    // Each chunk composes, then presents two frames of
                    // its own before the next chunk takes the thread:
                    // frames and input keep their turn between chunks
                    // instead of the whole mount landing as one block.
                    val chunks = listOf(
                        com.opentune.ui.MOUNT_ROOT to com.opentune.data.OpeningTrace.MOUNT_ROOT,
                        com.opentune.ui.MOUNT_PAGES to com.opentune.data.OpeningTrace.MOUNT_PAGES,
                        com.opentune.ui.MOUNT_CHROME to com.opentune.data.OpeningTrace.MOUNT_CHROME,
                        com.opentune.ui.MOUNT_HOSTS to com.opentune.data.OpeningTrace.MOUNT_HOSTS,
                    )
                    for ((stage, mark) in chunks) {
                        mountStage = stage
                        repeat(2) { withFrameNanos { } }
                        com.opentune.data.OpeningTrace.mark(mark)
                    }
                    com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.APP_MOUNTED)
                    com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.APP_READY)
                    mountComplete = true
                    com.opentune.data.OpeningGate.open()
                    com.opentune.data.OpeningTrace.mark(com.opentune.data.OpeningTrace.GATE_OPEN)
                    com.opentune.data.OpeningTrace.logSummary()
                    watchPictureInPicture()
                }
                val theme by AppSettings.theme.collectAsState()
                OpenTuneTheme(theme) {
                    val background = MaterialTheme.colorScheme.background
                    com.opentune.ui.theme.SystemBars(
                        if (overlayDone) background else androidx.compose.ui.graphics.Color.Black,
                    )
                    Box(modifier = Modifier.fillMaxSize()) {
                        if (mountStage >= com.opentune.ui.MOUNT_ROOT) appContent(mountStage)
                        if (!mountComplete) {
                            // The shell holds the landed page over the
                            // mounting app and swallows touches meant
                            // for a page that is not whole yet.
                            Box(
                                Modifier.fillMaxSize().pointerInput(Unit) {
                                    awaitPointerEventScope {
                                        while (true) awaitPointerEvent().changes.forEach { it.consume() }
                                    }
                                },
                            ) {
                                // The wave runs only once the reveal has landed
                                // and the shell is the page on screen: covered
                                // by the reveal it would spend frames the
                                // dive needs, and at the lift the shell (and
                                // its wave) leaves composition whole.
                                OpeningShellHost(shell, wave = overlayDone)
                            }
                        }
                        if (!overlayDone) {
                            OpeningReveal(
                                onDive = {},
                                onDone = {
                                    Opening.played = true
                                    overlayDone = true
                                },
                                settleAtElapsedMs = com.opentune.data.OpeningTrace.processStartElapsedMs + SETTLE_HOLD_MS,
                                gateOwnedByCaller = true,
                                season = openingSeason,
                            )
                        }
                    }
                }
            }
        }
    }

    /**
     * With the device volume bar hidden (a player choice), the volume keys move
     * the music volume without Android's panel, but only while the big player
     * is open. The choice counts only while the player's own volume slider is
     * shown too, so one volume control is always on screen; the player's
     * slider follows the keys on its own.
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (silentVolumeKey(keyCode)) {
            val direction = if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) {
                android.media.AudioManager.ADJUST_RAISE
            } else {
                android.media.AudioManager.ADJUST_LOWER
            }
            // No FLAG_SHOW_UI: the volume moves, the panel stays away.
            getSystemService(android.media.AudioManager::class.java)
                ?.adjustStreamVolume(android.media.AudioManager.STREAM_MUSIC, direction, 0)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (silentVolumeKey(keyCode)) return true
        return super.onKeyUp(keyCode, event)
    }

    /** The same PlayerViewModel the content uses; its playerOpen flag gates the keys. */
    private val playerVm by lazy { androidx.lifecycle.ViewModelProvider(this)[PlayerViewModel::class.java] }

    /** True for a volume key press the app should take silently: the setting on, the player's slider shown, the big player open. */
    private fun silentVolumeKey(keyCode: Int): Boolean {
        if (keyCode != android.view.KeyEvent.KEYCODE_VOLUME_UP && keyCode != android.view.KeyEvent.KEYCODE_VOLUME_DOWN) return false
        val ui = AppSettings.ui.value
        return ui.hideDeviceVolumeBar && !ui.hideVolumeBar && playerVm.playerOpen.value
    }

    override fun onStart() {
        super.onStart()
        // Turned on or off for the app in Settings while away.
        PictureInPicture.setAllowed(PictureInPicture.isAllowed(this))
        com.opentune.playback.AppOnScreen.shown.value = true
        // From here, not with the process: one started for the car or a background job has no screen to hold up.
        com.opentune.data.HangWatch.start()
        com.opentune.data.AppInUse.started.value = true
        com.opentune.ui.components.GlassPerformance.watch(this)
        com.opentune.ui.FrameWatch.watch(this)
        // Behind the store lane, like the welcome and Connect in OpenTuneApp:
        // on a cold start onStart beats the lane, and each of these read a
        // store that had not landed — the history sync saw a signed-out
        // account and quietly did nothing for the session, the profile check
        // likewise, and the add-on refresh fetched the catalog against an
        // empty installed list and lost the time it recorded. Once the lane
        // has landed this runs at once, as before, on every start. The
        // waiter itself runs on the lane's thread, so it hops back to the
        // main thread before touching anything lifecycle-bound; if this
        // activity is gone by then, the next start registers again and
        // runs at once.
        com.opentune.data.Core.afterStartup {
            lifecycleScope.launch {
                com.opentune.data.history.AccountHistory.syncSoon()
                // The process may have started in the background, offline (after an update, say).
                AccountStore.ensureProfile()
                lifecycleScope.launchWhenStarted {
                    com.opentune.data.addons.AddonRefresh.refresh()
                }
            }
        }
        // Whether this version is still allowed to run (UpdateLock), at most once an hour.
        lifecycleScope.launch { com.opentune.data.UpdateLock.refresh(this@MainActivity) }
        // Playlist changes that couldn't reach YouTube Music last time try again.
        if (com.opentune.data.library.PlaylistSync.pending.value.isNotEmpty()) com.opentune.data.library.PlaylistSync.flush()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // The activity's intent is the latest one handed to it, so nothing
        // later (a recreate, say) re-reads the link the app first opened with.
        setIntent(intent)
        receive(intent)
    }

    private fun receive(intent: Intent?) {
        // Brought back from Recents, Android hands back the intent the task
        // was first opened with: a link or share already dealt with, not a
        // new one. Acting on it again replayed the song, page or pairing.
        if (intent != null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        if (!com.opentune.ui.account.PairingLinks.receive(intent)) Links.receive(intent)
    }

    /**
     * With [on] (high performance mode), asks for a fast refresh rate at the
     * screen's current resolution, so scrolling and animation run at 90 or
     * 120 Hz on phones that otherwise hold apps at 60: the mode nearest [hz],
     * or the fastest one when [hz] is 0. Without it the system decides.
     */
    private fun preferRefreshRate(on: Boolean, hz: Int) {
        // The language-wrapped context can come without a display of its own: then the window's.
        @Suppress("DEPRECATION")
        val display = runCatching { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay }.getOrNull()
            ?: runCatching { window.decorView.display ?: windowManager.defaultDisplay }.getOrNull() ?: return
        val now = display.mode
        val modes = display.supportedModes
            .filter { it.physicalWidth == now.physicalWidth && it.physicalHeight == now.physicalHeight }
        // Only 60, 90 and 120 Hz are offered; 0, saved by older versions, is 60 like a new install.
        val offered = modes.filter { it.refreshRate.roundToInt() in com.opentune.ui.settings.OFFERED_RATES }.ifEmpty { modes }
        val want = if (hz <= 0) 60 else hz
        val best = if (!on) null else offered.minByOrNull { kotlin.math.abs(it.refreshRate - want) }
        val id = best?.modeId ?: 0
        if (window.attributes.preferredDisplayModeId != id) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = id }
        }
    }
}

/**
 * The shell, collecting the saved Home's snapshot and nothing else. The
 * decode publishes once, off the main thread, while the dive is over
 * the shell; that one publish recomposes this host alone — the reveal
 * beside it is not recomposed, and nothing animates — and the shell's
 * sections take the saved shelves' titles and counts. Where no saved
 * Home lands, the shell keeps the configuration's shape throughout.
 */
@androidx.compose.runtime.Composable
private fun OpeningShellHost(shell: ShellShape, wave: Boolean) {
    val seed by com.opentune.data.MusicRepository.homeSeedSnapshot.collectAsState()
    // Read once: the opening is over long before the setting could change.
    val reduced = remember { AppSettings.ui.value.reduceAnimation }
    val sections = remember(seed, shell) {
        shellSectionsFor(seed, shell.config, shell.firstName)
    }
    OpeningHomeShell(
        greeting = shell.greeting,
        firstName = shell.firstName,
        config = shell.config,
        sections = sections,
        dockTabs = shell.dockTabs,
        // Reduced animation never reaches here (the opening itself is
        // skipped then); Lite mode is honoured inside the shell.
        wave = wave && !reduced,
    )
}

/** What the opening shell is made of, read once before its first frame. */
private class ShellShape(
    val greeting: String,
    val firstName: String?,
    val config: HomeShellConfig,
    val dockTabs: List<String>,
)

/** Longest the mark stands motionless before the settle: a wall-clock hold from process start, so a slow first frame settles at once instead of adding to it. */
private const val SETTLE_HOLD_MS = 400L

/** How long the picture's place has to hold still before Android is told it (where the small window grows from). */
private const val PIP_BOUNDS_SETTLE_MS = 150L

/** Phones with less memory than this start in Lite mode: about 3 GB, the low end today. */
private const val LITE_MEMORY_BYTES = 3_300_000_000L

/** Longest a return may hold the starting window waiting for its first frame. */
private const val RESTORE_SPLASH_CAP_MS = 900L
