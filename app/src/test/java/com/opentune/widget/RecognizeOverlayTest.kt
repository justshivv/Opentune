package com.opentune.widget

import android.Manifest
import android.app.Application
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Looper
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.findViewTreeViewModelStoreOwner
import androidx.test.core.app.ApplicationProvider
import com.opentune.MainActivity
import com.opentune.R
import com.opentune.data.model.Song
import com.opentune.data.recognize.Recognized
import com.opentune.data.recognize.Recognizer
import com.opentune.data.settings.AppSettings
import com.opentune.playback.PlaybackService
import com.opentune.ui.LauncherShortcuts
import java.time.Duration
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSettings

/**
 * "What's this song?" from outside the app: with "Display over other apps" allowed, the tile,
 * widget and shortcut put up the card and start its microphone service, opening no activity;
 * without, they open the app as before. The card listens once per Listen, never asks for audio
 * focus or starts the player, and goes (service stopped, window removed) when cancelled, when
 * it times out, and a while after a result or no match.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RecognizeOverlayTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val engine = FakeEngine()
    private var plays = 0

    private val song = Recognized("Lanterns Over Kestrel Bay", "The Marrow Hours", "Saltwater Radio", null, null)

    @Before fun setUp() {
        AppSettings.init(app)
        // Nothing turns forever, so time can be moved on quickly; the still card is drawn too.
        AppSettings.updateUi { it.copy(reduceAnimation = true, recognizeOverApps = true) }
        RecognizeOverlay.engine = engine
        RecognizeOverlay.player = { _, _ -> plays++ }
        allowOverlay(true)
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
    }

    @After fun tearDown() {
        RecognizeOverlay.reset()
        idle()
    }

    // ---- Entry points ----

    @Test fun theTileWithPermissionPutsUpTheCardAndOpensNoActivity() {
        val tile = Robolectric.buildService(RecognizeTileService::class.java).create().get()
        tile.onClick()
        assertNotNull("the card is up", RecognizeOverlay.frame)
        assertNull("no activity opened", shadowOf(app).nextStartedActivity)
        idle(1_000)
        assertListenServiceStarted()
    }

    // Robolectric's tile can open an activity only by Intent, which Android 14 replaced: Android 11 here.
    @Config(sdk = [30])
    @Test fun theTileWithoutPermissionOpensTheAppListeningAsBefore() {
        allowOverlay(false)
        Robolectric.buildService(RecognizeTileService::class.java).create().get().onClick()
        assertOpenedTheAppListening()
        assertNull(RecognizeOverlay.frame)
        idle(1_000)
        assertNull("no microphone service", shadowOf(app).nextStartedService)
    }

    @Config(sdk = [30])
    @Test fun withoutTheMicrophonePermissionTheAppOpensToAskForIt() {
        shadowOf(app).denyPermissions(Manifest.permission.RECORD_AUDIO)
        Robolectric.buildService(RecognizeTileService::class.java).create().get().onClick()
        assertOpenedTheAppListening()
        assertNull(RecognizeOverlay.frame)
    }

    @Config(sdk = [30])
    @Test fun withTheSettingOffTheAppOpensAsBefore() {
        AppSettings.updateUi { it.copy(recognizeOverApps = false) }
        Robolectric.buildService(RecognizeTileService::class.java).create().get().onClick()
        assertOpenedTheAppListening()
        assertNull(RecognizeOverlay.frame)
    }

    @Test fun theWidgetWithPermissionPutsUpTheCard() {
        val manager = shadowOf(AppWidgetManager.getInstance(app))
        val id = manager.createWidget(RecognizeWidget::class.java, R.layout.widget_recognize)
        RecognizeWidget().onUpdate(app, AppWidgetManager.getInstance(app), intArrayOf(id))
        assertTrue("a tap is a broadcast to the widget", shadowOf(RecognizeWidget.tap(app)).isBroadcast)
        // What the tap sends, delivered.
        RecognizeWidget().onReceive(app, Intent(app, RecognizeWidget::class.java).setAction(RecognizeWidget.ACTION_TAP))
        assertNotNull(RecognizeOverlay.frame)
        assertNull(shadowOf(app).nextStartedActivity)
        idle(1_000)
        assertListenServiceStarted()
    }

    @Test fun theWidgetWithoutPermissionOpensTheAppAsBefore() {
        allowOverlay(false)
        val tap = shadowOf(RecognizeWidget.tap(app))
        assertTrue(tap.isActivity)
        assertEquals(RecognizeLaunch.ACTION, tap.savedIntent.action)
        assertEquals(MainActivity::class.java.name, tap.savedIntent.component?.className)
        // A widget drawn while it was allowed, tapped after it was withdrawn: the app, still.
        RecognizeWidget().onReceive(app, Intent(app, RecognizeWidget::class.java).setAction(RecognizeWidget.ACTION_TAP))
        assertOpenedTheAppListening()
        assertNull(RecognizeOverlay.frame)
    }

    @Test fun theShortcutWithPermissionPutsUpTheCardAndGoes() {
        val intent = LauncherShortcuts.intentFor(app, RecognizeLaunch.ACTION)
        assertEquals(RecognizeShortcutActivity::class.java.name, intent.component?.className)
        val activity = Robolectric.buildActivity(RecognizeShortcutActivity::class.java, intent).create().get()
        assertTrue(activity.isFinishing)
        assertNotNull(RecognizeOverlay.frame)
        assertNull(shadowOf(app).nextStartedActivity)
        idle(1_000)
        assertListenServiceStarted()
    }

    @Test fun theShortcutWithoutPermissionOpensTheAppAsBefore() {
        allowOverlay(false)
        val intent = LauncherShortcuts.intentFor(app, RecognizeLaunch.ACTION)
        val activity = Robolectric.buildActivity(RecognizeShortcutActivity::class.java, intent).create().get()
        assertTrue(activity.isFinishing)
        assertNull(RecognizeOverlay.frame)
        val opened = shadowOf(activity).nextStartedActivity
        assertEquals(MainActivity::class.java.name, opened.component?.className)
        assertEquals(RecognizeLaunch.ACTION, opened.action)
    }

    @Test fun theOtherShortcutsStillOpenTheApp() {
        assertEquals(MainActivity::class.java.name, LauncherShortcuts.intentFor(app, com.opentune.ui.Links.ACTION_SEARCH).component?.className)
    }

    // ---- The window ----

    @Test fun theWindowFloatsOverOtherAppsWithoutTakingFocusOrTheTouchesBesideIt() {
        assertTrue(RecognizeOverlay.show(app))
        val lp = RecognizeOverlay.params!!
        assertEquals(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, lp.type)
        assertTrue("never focused", lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        assertTrue("touches outside go to the app below", lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
        assertEquals("the card itself takes touches", 0, lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        assertEquals(0, lp.flags and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)
        // Only as big as the card: the screen beside it isn't the window's.
        assertTrue(lp.width in 1 until app.resources.displayMetrics.widthPixels)
        assertEquals(WindowManager.LayoutParams.WRAP_CONTENT, lp.height)

        val frame = RecognizeOverlay.frame!!
        idle()
        assertTrue(frame.isAttachedToWindow)
        val owner = frame.findViewTreeLifecycleOwner()!!
        assertEquals(Lifecycle.State.RESUMED, owner.lifecycle.currentState)
        val model = ViewModelProvider(frame.findViewTreeViewModelStoreOwner()!!)[Probe::class.java]

        RecognizeOverlay.dismiss()
        idle()
        assertFalse(frame.isAttachedToWindow)
        assertEquals(Lifecycle.State.DESTROYED, owner.lifecycle.currentState)
        assertTrue("view models cleared with the window", model.cleared)
    }

    @Test fun theMicrophoneServiceStartsOnlyOnceTheCardHasBeenUp() {
        assertTrue(RecognizeOverlay.show(app))
        assertNull("not before the card is on screen", shadowOf(app).nextStartedService)
        idle(1_000)
        assertListenServiceStarted()
    }

    // ---- Listening ----

    @Test fun aResultShowsThenTheCardGoesAWhileLaterButNotWhileHeld() {
        val service = listen()
        val shadow = shadowOf(service.get())
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, service.get().foregroundServiceType)
        val notification = shadow.lastForegroundNotification
        assertEquals("Listening for a song…", notification.extras.getString(NotificationCompat.EXTRA_TITLE))
        assertEquals("Stop", notification.actions.single().title.toString())
        assertEquals(1, engine.starts)
        assertTrue(RecognizeOverlay.card.value is RecognizeOverlay.Card.Listening)

        engine.state.value = Recognizer.State.Found(song)
        idle()
        assertTrue("the microphone service stops with the result", shadow.isStoppedBySelf)
        assertEquals(RecognizeOverlay.Card.Found(song), RecognizeOverlay.card.value)
        assertNotNull(RecognizeOverlay.frame)

        // A finger on it keeps it.
        RecognizeOverlay.hold(true)
        idle(RecognizeOverlay.FOUND_STAYS_MS * 2)
        assertNotNull(RecognizeOverlay.frame)
        RecognizeOverlay.hold(false)
        idle(RecognizeOverlay.FOUND_STAYS_MS + 100)
        assertNull("gone a while after the result", RecognizeOverlay.frame)
        assertNull(RecognizeOverlay.card.value)

        assertEquals("listened once", 1, engine.starts)
        assertNothingElseTouched()
    }

    @Test fun noMatchOffersTryAgainThenGoes() {
        val service = listen()
        engine.state.value = Recognizer.State.NotFound
        idle()
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertEquals(RecognizeOverlay.Card.NoMatch, RecognizeOverlay.card.value)
        idle(RecognizeOverlay.MISSED_STAYS_MS + 100)
        assertNull(RecognizeOverlay.frame)
        assertNothingElseTouched()
    }

    @Test fun tryAgainListensOnceMore() {
        listen()
        engine.state.value = Recognizer.State.NotFound
        idle()
        drainStartedServices()
        RecognizeOverlay.tryAgain()
        idle()
        val again = assertListenServiceStarted()
        Robolectric.buildService(RecognizeOverlayService::class.java, again).create().startCommand(0, 2)
        idle()
        assertEquals("once per listen", 2, engine.starts)
        assertTrue(RecognizeOverlay.card.value is RecognizeOverlay.Card.Listening)
    }

    @Test fun cancellingStopsListeningTheServiceAndTheWindow() {
        listen()
        RecognizeOverlay.cancel()
        idle()
        assertEquals(1, engine.cancels)
        assertNull(RecognizeOverlay.frame)
        assertEquals(RecognizeOverlayService::class.java.name, shadowOf(app).nextStoppedService?.component?.className)
        assertNothingElseTouched()
    }

    @Test fun theNotificationsStopDoesTheSame() {
        listen()
        Robolectric.buildService(RecognizeOverlayService::class.java, Intent(app, RecognizeOverlayService::class.java).setAction(RecognizeOverlayService.ACTION_STOP))
            .create().startCommand(0, 3)
        idle()
        assertEquals(1, engine.cancels)
        assertNull(RecognizeOverlay.frame)
    }

    @Test fun listeningTooLongTimesOut() {
        val service = listen()
        idle(RecognizeOverlay.LISTEN_TIMEOUT_MS + 100)
        assertEquals("the microphone let go", 1, engine.cancels)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertEquals(RecognizeOverlay.Card.NoMatch, RecognizeOverlay.card.value)
        idle(RecognizeOverlay.MISSED_STAYS_MS + 100)
        assertNull(RecognizeOverlay.frame)
    }

    @Test fun whenAndroidRefusesTheMicrophoneNothingIsRecordedAndTheAppIsOffered() {
        assertTrue(RecognizeOverlay.show(app))
        idle(1_000)
        repeat(2) { attempt ->
            val started = assertListenServiceStarted()
            val controller = Robolectric.buildService(RecognizeOverlayService::class.java, started).create()
            shadowOf(controller.get()).setThrowInStartForeground(SecurityException("Starting FGS with type microphone requires permissions"))
            controller.startCommand(0, attempt + 1)
            idle(1_000)
        }
        assertEquals("never recorded", 0, engine.starts)
        val card = RecognizeOverlay.card.value as RecognizeOverlay.Card.Failed
        assertTrue(card.openApp)
        RecognizeOverlay.openListening()
        assertOpenedTheAppListening()
        assertNull(RecognizeOverlay.frame)
    }

    @Test fun playStartsThePlayerOnlyWhenTapped() {
        listen()
        engine.state.value = Recognizer.State.Found(song)
        idle()
        assertEquals(0, plays)
        RecognizeOverlay.play()
        idle()
        assertEquals(1, plays)
        assertEquals(listOf(song), engine.matched)
        assertNull("the card goes once it plays", RecognizeOverlay.frame)
    }

    @Test fun openShowsTheSongInTheApp() {
        listen()
        engine.state.value = Recognizer.State.Found(song)
        idle()
        RecognizeOverlay.open()
        assertOpenedTheAppListening()
        assertTrue("the app's page shows the song instead of listening again", RecognizeLaunch.takeShowFound())
        assertEquals("the result is kept for the app's page", 0, engine.cancels)
        assertEquals(0, plays)
    }

    // ---- Helpers ----

    /** The card up, its service started and gone foreground. */
    private fun listen(): ServiceController<RecognizeOverlayService> {
        assertTrue(RecognizeOverlay.show(app))
        idle(1_000)
        val started = assertListenServiceStarted()
        val controller = Robolectric.buildService(RecognizeOverlayService::class.java, started).create().startCommand(0, 1)
        idle()
        return controller
    }

    private fun assertListenServiceStarted(): Intent {
        val started = shadowOf(app).nextStartedService
        assertNotNull("the microphone service was started", started)
        assertEquals(ComponentName(app, RecognizeOverlayService::class.java), started.component)
        assertEquals(RecognizeOverlayService.ACTION_LISTEN, started.action)
        return started
    }

    private fun drainStartedServices(): List<Intent> = generateSequence { shadowOf(app).nextStartedService }.toList()

    private fun assertOpenedTheAppListening() {
        val opened = shadowOf(app).nextStartedActivity
        assertNotNull("the app opened", opened)
        assertEquals(MainActivity::class.java.name, opened.component?.className)
        assertEquals(RecognizeLaunch.ACTION, opened.action)
    }

    /** No audio focus asked for or given up (the app below keeps playing), and the player left alone. */
    private fun assertNothingElseTouched() {
        val audio = shadowOf(app.getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        assertNull("no audio focus asked for", audio.lastAudioFocusRequest)
        assertNull("no audio focus given up", audio.lastAbandonedAudioFocusRequest)
        assertNull(audio.lastAbandonedAudioFocusListener)
        assertEquals("the player wasn't started", 0, plays)
        val services = drainStartedServices().mapNotNull { it.component?.className }
        assertFalse(PlaybackService::class.java.name in services)
    }

    private fun allowOverlay(allowed: Boolean) = ShadowSettings.setCanDrawOverlays(allowed)

    private fun idle(ms: Long = 0) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        shadowOf(Looper.getMainLooper()).idle()
    }

    class Probe : ViewModel() {
        var cleared = false
        override fun onCleared() { cleared = true }
    }

    private class FakeEngine : RecognizeOverlay.Engine {
        override val state = MutableStateFlow<Recognizer.State>(Recognizer.State.Idle)
        var starts = 0
        var cancels = 0
        val matched = mutableListOf<Recognized>()

        override fun start(context: Context) {
            starts++
            state.value = Recognizer.State.Listening(0.4f, 1f)
        }

        override fun cancel() {
            cancels++
            state.value = Recognizer.State.Idle
        }

        override suspend fun match(song: Recognized): Song {
            matched += song
            return Song("kestrel0001", song.title, song.artist, null)
        }
    }
}
