package com.opentune.widget

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.opentune.data.model.Song
import com.opentune.data.recognize.Recognized
import com.opentune.data.recognize.Recognizer
import com.opentune.data.settings.AppSettings
import com.opentune.i18n.Tr
import com.opentune.lyrics.FloatingLyrics
import com.opentune.ui.theme.OpenTuneTheme
import kotlin.math.abs
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * "What's this song?" without leaving the app on screen: a small card over it that listens,
 * then shows what it heard. Opening NepTune to listen sent YouTube (or whatever was playing
 * a video) to the background, where it paused, and the recogniser then heard nothing.
 *
 * Started from the Quick Settings tile, the home-screen widget and the icon's shortcut when
 * [usable]; otherwise those open the app listening, as before.
 *
 * The order matters. Android lets an app in the background use the microphone only from a
 * `microphone` foreground service started while the app has a window on screen; an overlay
 * window counts (the system treats a uid with a visible non-toast window as visible). So the
 * card goes up first, and only once it has been drawn is [RecognizeOverlayService] started,
 * which goes foreground and then starts [Recognizer], the same engine the app's own page
 * uses. If Android still refuses, the card says so and offers to open the app instead.
 *
 * It never asks for audio focus, so the app below keeps playing; it never starts NepTune's
 * player unless Play is tapped. The window can't take focus and is the card's size, so
 * touches beside it reach the app below.
 */
object RecognizeOverlay {
    /** What the card shows. */
    internal sealed interface Card {
        /** [late]: listening for a while now, so the hint changes. */
        data class Listening(val late: Boolean = false) : Card
        data class Found(val song: Recognized, val liked: Boolean = false, val finding: Boolean = false, val note: String? = null) : Card
        data object NoMatch : Card
        /** [openApp]: the microphone couldn't be had from here, so the app is offered instead. */
        data class Failed(val reason: String, val openApp: Boolean) : Card
    }

    /** The recogniser behind the card; tests put in their own. */
    internal interface Engine {
        val state: StateFlow<Recognizer.State>
        fun start(context: Context)
        fun cancel()
        suspend fun match(song: Recognized): Song?
    }

    private object AppEngine : Engine {
        override val state get() = Recognizer.state
        override fun start(context: Context) = Recognizer.start(context)
        override fun cancel() = Recognizer.cancel()
        override suspend fun match(song: Recognized) = Recognizer.match(song)
    }

    internal var engine: Engine = AppEngine

    /** Plays a song in NepTune, only when the card's Play is tapped; tests put in their own. */
    internal var player: suspend (Context, Song) -> Unit = ::playHere

    private val _card = MutableStateFlow<Card?>(null)
    internal val card: StateFlow<Card?> = _card
    private val level = MutableStateFlow(0f)

    private val handler = Handler(Looper.getMainLooper())
    private val scope = MainScope()
    private var app: Context? = null
    private var window: WindowManager? = null
    internal var frame: OverlayFrame? = null
        private set
    internal var params: WindowManager.LayoutParams? = null
        private set
    private var owner: OverlayOwner? = null
    private var drawn = false
    private var attempts = 0
    private var listening = false
    private var held = false
    private var watching: Job? = null
    private val autoClose = Runnable { dismiss() }
    private val timeout = Runnable { timedOut() }

    /** Whether the app may draw over others ("Display over other apps"). */
    fun allowed(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** Whether the microphone permission has been given (it can only be asked for in the app). */
    fun micGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Whether the tile, widget and shortcut listen in the card rather than opening the app. */
    fun usable(context: Context): Boolean = AppSettings.ui.value.recognizeOverApps && allowed(context) && micGranted(context)

    /** Puts the card up and listens. False if the card couldn't go up; the caller opens the app instead. */
    fun show(context: Context): Boolean {
        val app = context.applicationContext
        if (!allowed(app)) return false
        this.app = app
        if (frame == null && !add(app)) return false
        listen()
        return true
    }

    /** Stops listening, if it is, and takes the card away. */
    fun cancel() = dismiss()

    /** Takes the card away; listening, if it still is, stops with it. */
    fun dismiss() {
        handler.removeCallbacks(autoClose)
        handler.removeCallbacks(timeout)
        handler.removeCallbacksAndMessages(RETRY)
        watching?.cancel()
        watching = null
        val wasListening = _card.value is Card.Listening
        stopListening(cancelEngine = wasListening)
        _card.value = null
        remove()
    }

    private fun listen() {
        handler.removeCallbacks(autoClose)
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, LISTEN_TIMEOUT_MS)
        level.value = 0f
        attempts = 0
        _card.value = Card.Listening()
        val frame = frame ?: return
        whenDrawn(frame) { startMic() }
    }

    /** Starts the microphone service; the card is on screen by now, so Android allows it. */
    private fun startMic() {
        val app = app ?: return
        if (_card.value !is Card.Listening) return
        attempts++
        val started = runCatching {
            app.startService(Intent(app, RecognizeOverlayService::class.java).setAction(RecognizeOverlayService.ACTION_LISTEN))
        }.getOrNull() != null
        if (!started) micRefused()
    }

    /** From the service: it went foreground and the recogniser is listening. */
    internal fun onListening() {
        if (_card.value !is Card.Listening) {
            // Cancelled while the service was starting.
            engine.cancel()
            app?.let { stopService(it) }
            return
        }
        listening = true
        watching?.cancel()
        watching = scope.launch {
            engine.state.collect { s ->
                when (s) {
                    is Recognizer.State.Listening -> {
                        level.value = s.level
                        val late = s.seconds > LATE_SECONDS
                        if ((_card.value as? Card.Listening)?.late != late) _card.value = Card.Listening(late)
                    }
                    is Recognizer.State.Found -> result(Card.Found(s.song))
                    Recognizer.State.NotFound -> result(Card.NoMatch)
                    is Recognizer.State.Failed -> result(Card.Failed(s.reason, openApp = false))
                    // Stopped somewhere else (the app's own page).
                    Recognizer.State.Idle -> if (_card.value is Card.Listening) dismiss()
                }
            }
        }
    }

    /** From the service, or a start that threw: Android didn't let it use the microphone yet. */
    internal fun micRefused() {
        if (_card.value !is Card.Listening) return
        if (attempts < MAX_ATTEMPTS) {
            // The card may not have been counted as on screen yet: once more, a moment later.
            handler.postAtTime({ startMic() }, RETRY, android.os.SystemClock.uptimeMillis() + RETRY_MS)
        } else {
            handler.removeCallbacks(timeout)
            _card.value = Card.Failed(Tr.t("Android didn't let NepTune listen over this app"), openApp = true)
            scheduleClose()
        }
    }

    private fun result(card: Card) {
        handler.removeCallbacks(timeout)
        watching?.cancel()
        watching = null
        stopListening(cancelEngine = false)
        _card.value = card
        scheduleClose()
    }

    private fun timedOut() {
        if (_card.value !is Card.Listening) return
        watching?.cancel()
        watching = null
        stopListening(cancelEngine = true)
        _card.value = Card.NoMatch
        scheduleClose()
    }

    private fun stopListening(cancelEngine: Boolean) {
        if (cancelEngine && listening) engine.cancel()
        listening = false
        level.value = 0f
        app?.let { stopService(it) }
    }

    private fun stopService(app: Context) {
        runCatching { app.stopService(Intent(app, RecognizeOverlayService::class.java)) }
    }

    /** Taken away a while after a result, though not while a finger is on it. */
    private fun scheduleClose() {
        handler.removeCallbacks(autoClose)
        val card = _card.value ?: return
        if (held || card is Card.Listening) return
        handler.postDelayed(autoClose, if (card is Card.Found) FOUND_STAYS_MS else MISSED_STAYS_MS)
    }

    internal fun hold(down: Boolean) {
        held = down
        if (down) handler.removeCallbacks(autoClose) else scheduleClose()
    }

    fun tryAgain() {
        if (frame == null) return
        listen()
    }

    /** Plays the song in NepTune: only now does anything start the player. */
    internal fun play() {
        val found = _card.value as? Card.Found ?: return
        if (found.finding) return
        val app = app ?: return
        _card.value = found.copy(finding = true, note = null)
        scope.launch {
            val song = runCatching { engine.match(found.song) }.getOrNull()
            if (song == null) {
                (_card.value as? Card.Found)?.let { _card.value = it.copy(finding = false, note = Tr.t("Couldn't find it to play")) }
                return@launch
            }
            runCatching { player(app, song) }
            dismiss()
        }
    }

    /** Opens the app at its recogniser page, with this song on it. */
    internal fun open() {
        val app = app ?: return
        RecognizeLaunch.showFound = _card.value is Card.Found
        runCatching { app.startActivity(RecognizeLaunch.intent(app)) }
        dismiss()
    }

    /** Opens the app listening, when the microphone can't be had from here. */
    internal fun openListening() {
        val app = app ?: return
        RecognizeLaunch.showFound = false
        dismiss()
        runCatching { app.startActivity(RecognizeLaunch.intent(app)) }
    }

    internal fun like() {
        val found = _card.value as? Card.Found ?: return
        val liked = !found.liked
        _card.value = found.copy(liked = liked)
        scope.launch {
            val song = runCatching { engine.match(found.song) }.getOrNull() ?: return@launch
            runCatching { com.opentune.data.library.LibraryStore.setLiked(song, liked) }
        }
    }

    private suspend fun playHere(context: Context, song: Song) {
        val connection = com.opentune.playback.PlayerConnection(context.applicationContext)
        connection.connect()
        connection.play(song, "Found by listening")
        // Kept until it's playing, so the commands reach the player before the connection goes.
        withTimeoutOrNull(8_000) { connection.isPlaying.first { it } }
        connection.disconnect()
    }

    /** Runs [block] once [view] has been drawn, so the window is on screen; or after a while regardless. */
    private fun whenDrawn(view: View, block: () -> Unit) {
        if (drawn) { block(); return }
        var done = false
        val go = Runnable {
            if (done || frame !== view) return@Runnable
            done = true
            drawn = true
            block()
        }
        view.viewTreeObserver.addOnDrawListener(object : ViewTreeObserver.OnDrawListener {
            override fun onDraw() {
                view.post { view.viewTreeObserver.removeOnDrawListener(this) }
                handler.postDelayed(go, SETTLE_MS)
            }
        })
        handler.postDelayed(go, DRAW_FALLBACK_MS)
    }

    private fun moving(): Boolean = AppSettings.ui.value.let { !it.reduceAnimation && !it.liteMode }

    @SuppressLint("ClickableViewAccessibility")
    private fun add(app: Context): Boolean {
        val wm = app.getSystemService(WindowManager::class.java) ?: return false
        val context = com.opentune.ui.theme.AppLanguages.wrap(app)
        val metrics = app.resources.displayMetrics
        val density = metrics.density
        val width = minOf(metrics.widthPixels - (24 * density).toInt(), (420 * density).toInt())
        val saved = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val lp = overlayParams(width).apply {
            x = (metrics.widthPixels - width) / 2
            y = saved.getInt("y", (40 * density).toInt()).coerceIn(0, (metrics.heightPixels - (160 * density).toInt()).coerceAtLeast(0))
        }
        val owner = OverlayOwner()
        val frame = OverlayFrame(
            context,
            onMove = { dy ->
                lp.y = (lp.y + dy).coerceIn(0, (metrics.heightPixels - (frame?.height ?: 0)).coerceAtLeast(0))
                frame?.let { f -> runCatching { wm.updateViewLayout(f, lp) } }
            },
            onMoved = { saved.edit { putInt("y", lp.y) } },
            onSwipedAway = { dismiss() },
            onHold = ::hold,
            moving = ::moving,
        )
        val compose = ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent { CardContent() }
        }
        frame.addView(compose, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        owner.attach(frame)
        frame.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                owner.destroy()
                // Taken away by Android (the permission withdrawn): stop as if closed.
                if (this@RecognizeOverlay.frame === v) dismiss()
            }
        })
        if (runCatching { wm.addView(frame, lp) }.isFailure) {
            owner.destroy()
            return false
        }
        if (moving()) {
            compose.alpha = 0f
            compose.translationY = -12 * density
            compose.animate().alpha(1f).translationY(0f).setDuration(220).start()
        }
        window = wm
        params = lp
        this.owner = owner
        this.frame = frame
        drawn = false
        return true
    }

    private fun remove() {
        val frame = frame ?: return
        val wm = window
        this.frame = null
        params = null
        owner = null
        drawn = false
        held = false
        val child = frame.getChildAt(0)
        if (moving() && child != null && frame.isAttachedToWindow) {
            child.animate().alpha(0f).setDuration(150).withEndAction { runCatching { wm?.removeView(frame) } }.start()
        } else {
            runCatching { wm?.removeView(frame) }
        }
    }

    @Composable
    private fun CardContent() {
        val theme by AppSettings.theme.collectAsState()
        val ui by AppSettings.ui.collectAsState()
        val showing by _card.collectAsState()
        OpenTuneTheme(theme) {
            showing?.let {
                RecognizeCard(
                    it,
                    level = { level.value },
                    still = ui.reduceAnimation || ui.liteMode,
                    actions = actions,
                )
            }
        }
    }

    private val actions = RecognizeCardActions(
        onCancel = ::cancel,
        onClose = ::dismiss,
        onPlay = ::play,
        onOpen = ::open,
        onLike = ::like,
        onAgain = ::tryAgain,
        onOpenApp = ::openListening,
    )

    /** The card's window: over other apps, never focused, touches beside it going to the app below. */
    internal fun overlayParams(width: Int): WindowManager.LayoutParams =
        FloatingLyrics.overlayParams(Gravity.TOP or Gravity.START, touchable = true).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            this.width = width
            height = WindowManager.LayoutParams.WRAP_CONTENT
            title = "NepTune: What's this song?"
        }

    // The in-app hint offering "Display over other apps".
    private const val HINT_DISMISSED = "hint_dismissed"

    fun hintDismissed(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(HINT_DISMISSED, false)

    fun dismissHint(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit { putBoolean(HINT_DISMISSED, true) }

    /** For tests: back to no card, no window, the app's own engine and player. */
    @androidx.annotation.VisibleForTesting
    internal fun reset() {
        dismiss()
        engine = AppEngine
        player = ::playHere
        app = null
    }

    private const val PREFS = "recognize_overlay"
    private val RETRY = Any()
    private const val MAX_ATTEMPTS = 2
    private const val RETRY_MS = 400L
    private const val SETTLE_MS = 150L
    private const val DRAW_FALLBACK_MS = 800L
    private const val LATE_SECONDS = 8f
    internal const val LISTEN_TIMEOUT_MS = 30_000L
    internal const val FOUND_STAYS_MS = 15_000L
    internal const val MISSED_STAYS_MS = 8_000L
}

/**
 * What a ComposeView outside an activity needs: a lifecycle, saved state and a store for view
 * models, resumed while the card is up and destroyed (its view models cleared) when it goes.
 */
internal class OverlayOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val saved = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val viewModelStore = ViewModelStore()
    override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry

    fun attach(view: View) {
        saved.performAttach()
        saved.performRestore(null)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        view.setViewTreeLifecycleOwner(this)
        view.setViewTreeViewModelStoreOwner(this)
        view.setViewTreeSavedStateRegistryOwner(this)
    }

    fun destroy() {
        if (registry.currentState == Lifecycle.State.DESTROYED) return
        if (registry.currentState.isAtLeast(Lifecycle.State.CREATED)) registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        viewModelStore.clear()
    }
}

/**
 * The card's window. Dragged up or down, the window follows the finger; swiped sideways past
 * a third of its width (or flung), the card goes. Taps reach the buttons as usual; a finger
 * anywhere on it holds off the card's going by itself.
 */
@SuppressLint("ViewConstructor")
internal class OverlayFrame(
    context: Context,
    private val onMove: (dy: Int) -> Unit,
    private val onMoved: () -> Unit,
    private val onSwipedAway: () -> Unit,
    private val onHold: (Boolean) -> Unit,
    private val moving: () -> Boolean,
) : FrameLayout(context) {
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val fling = ViewConfiguration.get(context).scaledMinimumFlingVelocity * 6
    private var downX = 0f
    private var downY = 0f
    private var lastY = 0f
    private var axis = 0 // 0 none yet, 1 sideways, 2 up and down
    private var velocity: VelocityTracker? = null

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> onHold(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> onHold(false)
        }
        return super.dispatchTouchEvent(e)
    }

    override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> down(e)
            MotionEvent.ACTION_MOVE -> {
                track(e)
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                if (abs(dx) > slop || abs(dy) > slop) {
                    axis = if (abs(dx) > abs(dy)) 1 else 2
                    lastY = e.rawY
                    return true
                }
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        val card = getChildAt(0) ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> down(e)
            MotionEvent.ACTION_MOVE -> {
                track(e)
                val dx = e.rawX - downX
                val dy = e.rawY - downY
                if (axis == 0 && (abs(dx) > slop || abs(dy) > slop)) {
                    axis = if (abs(dx) > abs(dy)) 1 else 2
                    lastY = e.rawY
                }
                when (axis) {
                    1 -> {
                        card.translationX = dx
                        card.alpha = (1f - abs(dx) / width.coerceAtLeast(1)).coerceIn(0.2f, 1f)
                    }
                    2 -> {
                        onMove((e.rawY - lastY).toInt())
                        lastY = e.rawY
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                track(e)
                velocity?.computeCurrentVelocity(1000)
                val vx = velocity?.xVelocity ?: 0f
                velocity?.recycle()
                velocity = null
                val dx = e.rawX - downX
                when {
                    axis == 1 && e.actionMasked == MotionEvent.ACTION_UP && (abs(dx) > width / 3f || (abs(vx) > fling && vx * dx > 0)) -> {
                        val to = if (dx > 0) width.toFloat() else -width.toFloat()
                        if (moving()) card.animate().translationX(to).alpha(0f).setDuration(160).withEndAction(onSwipedAway).start()
                        else onSwipedAway()
                    }
                    axis == 1 -> {
                        if (moving()) card.animate().translationX(0f).alpha(1f).setDuration(180).start()
                        else { card.translationX = 0f; card.alpha = 1f }
                    }
                    axis == 2 -> onMoved()
                }
                axis = 0
            }
        }
        return true
    }

    private fun down(e: MotionEvent) {
        downX = e.rawX
        downY = e.rawY
        lastY = e.rawY
        axis = 0
        velocity?.recycle()
        velocity = VelocityTracker.obtain()
        track(e)
    }

    private fun track(e: MotionEvent) {
        val v = velocity ?: return
        // Raw coordinates: the window itself moves under the finger.
        val copy = MotionEvent.obtain(e)
        copy.setLocation(e.rawX, e.rawY)
        v.addMovement(copy)
        copy.recycle()
    }
}
