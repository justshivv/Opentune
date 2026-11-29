package com.opentune.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Display
import android.view.DisplayCutout
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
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
import com.opentune.R
import com.opentune.data.DebugLog
import com.opentune.ui.theme.AppLanguages
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Measured front-camera / notch geometry used to position the floating pill cleanly around the lens. */
data class CutoutGeometry(
    val hasCutout: Boolean,
    val cutoutWidthPx: Int,
    val cutoutHeightPx: Int,
    val cutoutTopPx: Int,
    val cutoutCenterXPx: Int,
    val screenWidthPx: Int,
    val density: Float,
) {
    val cutoutWidthDp: Float get() = cutoutWidthPx / density
    val cutoutHeightDp: Float get() = cutoutHeightPx / density
    val cutoutTopDp: Float get() = cutoutTopPx / density
    val screenWidthDp: Float get() = screenWidthPx / density
}

/** Snapshot of active playback rendered inside the floating notch mini-player. */
data class NotchOverlayState(
    val mediaId: String? = null,
    val title: String = "",
    val artist: String = "",
    val artworkUrl: String? = null,
    val isPlaying: Boolean = false,
    val isBuffering: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val hasPrevious: Boolean = true,
    val hasNext: Boolean = true,
    val expanded: Boolean = false,
) {
    val hasActiveMedia: Boolean
        get() = !mediaId.isNullOrBlank() && (title.isNotBlank() || artist.isNotBlank())
}

/** User interactions dispatched from [NotchPlayerOverlay] to the Media3 controller in [NotchOverlayService]. */
data class NotchOverlayActions(
    val onToggleExpanded: () -> Unit,
    val onCollapse: () -> Unit,
    val onDismiss: () -> Unit,
    val onOpenPlayer: () -> Unit,
    val onTogglePlayPause: () -> Unit,
    val onPrevious: () -> Unit,
    val onNext: () -> Unit,
    val onSeekTo: (Long) -> Unit,
)

/**
 * Custom lifecycle/state owner attached to a [ComposeView] hosted directly inside [WindowManager]
 * so Jetpack Compose animations and [StateFlow] collection run outside an Activity with deterministic
 * teardown (`Lifecycle.State.DESTROYED` + [ViewModelStore.clear]).
 */
private class OverlayLifecycleOwner : LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val viewModelStore: ViewModelStore = ViewModelStore()
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private var attached = false

    fun attach() {
        if (!attached) {
            savedStateController.performAttach()
            savedStateController.performRestore(null)
            attached = true
        }
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun detach() {
        val current = lifecycleRegistry.currentState
        if (current != Lifecycle.State.DESTROYED && current != Lifecycle.State.INITIALIZED) {
            if (current.isAtLeast(Lifecycle.State.RESUMED)) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
            }
            if (lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
            }
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        } else if (current == Lifecycle.State.INITIALIZED) {
            lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        }
        viewModelStore.clear()
    }
}

/**
 * Manages the [WindowManager] overlay window, front-camera cutout alignment, screen-capture
 * protection (`FLAG_SECURE` + external/virtual display detection), full-screen/immersive hiding,
 * and leak-free Jetpack Compose lifecycle cleanup for the Dynamic Notch Mini-Player.
 */
class NotchOverlayManager(
    private val serviceContext: Context,
    private val actions: NotchOverlayActions,
    private val onVisibilityChanged: () -> Unit = {},
) {
    private val windowManager = serviceContext.getSystemService(WindowManager::class.java)
    private val displayManager = serviceContext.getSystemService(DisplayManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _state = MutableStateFlow(NotchOverlayState())
    val state: StateFlow<NotchOverlayState> = _state.asStateFlow()

    private val _cutout = MutableStateFlow(measureCutout(insetsCutout = null))
    val cutout: StateFlow<CutoutGeometry> = _cutout.asStateFlow()

    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    private var rootContainer: FrameLayout? = null
    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var landscape: Boolean = isLandscape(serviceContext.resources.configuration)
    private var screenInteractive: Boolean = true
    private var externalDisplayActive: Boolean = detectExternalOrVirtualDisplay()
    private var portraitImmersive: Boolean = false
    private var requestedVisible: Boolean = false
    private var isWidened: Boolean = false
    private var pendingDetachRunnable: Runnable? = null
    private var pendingShowRunnable: Runnable? = null
    private var displayListenerRegistered: Boolean = false
    private var released: Boolean = false

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = refreshExternalDisplayState()
        override fun onDisplayRemoved(displayId: Int) = refreshExternalDisplayState()
        override fun onDisplayChanged(displayId: Int) = refreshExternalDisplayState()
    }

    init {
        displayManager?.let { dm ->
            runCatching {
                dm.registerDisplayListener(displayListener, mainHandler)
                displayListenerRegistered = true
            }.onFailure { error ->
                DebugLog.w(TAG, "Failed to register DisplayListener", error)
            }
        }
    }

    val isShowing: Boolean
        get() = rootContainer != null && _visible.value && !portraitImmersive

    fun updateState(newState: NotchOverlayState) {
        val expandedChanged = _state.value.expanded != newState.expanded
        _state.value = newState
        if (expandedChanged && rootContainer != null) {
            applyLayoutParams(expanded = newState.expanded)
        }
    }

    fun setExpanded(expanded: Boolean) {
        if (_state.value.expanded == expanded) return
        _state.value = _state.value.copy(expanded = expanded)
        if (rootContainer != null) {
            applyLayoutParams(expanded = expanded)
        }
    }

    fun setScreenInteractive(interactive: Boolean) {
        if (screenInteractive == interactive) return
        screenInteractive = interactive
        if (!interactive) {
            collapseIfExpanded()
            detachWindow()
            setVisibleInternal(false)
        } else if (requestedVisible && canAttachWindow()) {
            attachWindow()
        }
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        val nowLandscape = isLandscape(newConfig)
        landscape = nowLandscape
        if (nowLandscape) {
            collapseIfExpanded()
            portraitImmersive = false
            detachWindow()
            setVisibleInternal(false)
        } else {
            refreshCutout(insetsCutout = null)
            if (requestedVisible && canAttachWindow()) {
                if (rootContainer == null) {
                    attachWindow()
                } else {
                    applyLayoutParams(expanded = _state.value.expanded)
                }
            }
        }
    }

    fun show() {
        if (released) return
        requestedVisible = true
        landscape = isLandscape(serviceContext.resources.configuration)
        externalDisplayActive = detectExternalOrVirtualDisplay()
        if (!canAttachWindow()) return
        cancelPendingDetach()
        if (rootContainer != null) {
            if (!portraitImmersive) {
                setVisibleInternal(true)
            }
            applyLayoutParams(expanded = _state.value.expanded)
            return
        }
        attachWindow()
    }

    fun hide(immediate: Boolean = false, onHidden: (() -> Unit)? = null) {
        requestedVisible = false
        collapseIfExpanded()
        cancelPendingDetach()
        cancelPendingShow()
        val container = rootContainer
        if (container == null) {
            setVisibleInternal(false)
            onHidden?.invoke()
            return
        }
        if (immediate || portraitImmersive) {
            setVisibleInternal(false)
            detachWindow()
            onHidden?.invoke()
            return
        }
        setVisibleInternal(false)
        val detachTask = Runnable {
            pendingDetachRunnable = null
            if (!requestedVisible && !_visible.value) {
                detachWindow()
                onHidden?.invoke()
            }
        }
        pendingDetachRunnable = detachTask
        mainHandler.postDelayed(detachTask, EXIT_DETACH_FALLBACK_MS)
    }

    /** Tears down the overlay window, cancels pending callbacks, and unregisters system listeners. */
    fun release() {
        if (released) return
        released = true
        requestedVisible = false
        if (displayListenerRegistered) {
            runCatching { displayManager?.unregisterDisplayListener(displayListener) }
                .onFailure { error -> DebugLog.w(TAG, "Failed to unregister DisplayListener", error) }
            displayListenerRegistered = false
        }
        cancelPendingDetach()
        cancelPendingShow()
        mainHandler.removeCallbacksAndMessages(null)
        collapseIfExpanded()
        setVisibleInternal(false)
        detachWindow()
    }

    private fun canAttachWindow(): Boolean =
        !released &&
            screenInteractive &&
            !landscape &&
            !externalDisplayActive &&
            _state.value.hasActiveMedia &&
            Settings.canDrawOverlays(serviceContext)

    private fun refreshExternalDisplayState() {
        val active = detectExternalOrVirtualDisplay()
        if (active == externalDisplayActive) return
        externalDisplayActive = active
        if (active) {
            collapseIfExpanded()
            detachWindow()
            setVisibleInternal(false)
        } else if (requestedVisible && canAttachWindow()) {
            attachWindow()
        }
    }

    private fun detectExternalOrVirtualDisplay(): Boolean {
        val dm = displayManager ?: return false
        val presentationDisplays = runCatching {
            dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION)
        }.getOrDefault(emptyArray())
        if (presentationDisplays.any { it.state != Display.STATE_OFF }) {
            return true
        }
        val allDisplays = runCatching { dm.displays }.getOrDefault(emptyArray())
        return allDisplays.any { display ->
            display.displayId != Display.DEFAULT_DISPLAY &&
                display.state != Display.STATE_OFF &&
                ((display.flags and Display.FLAG_PRESENTATION) != 0 ||
                    (display.flags and Display.FLAG_PRIVATE) != 0)
        }
    }

    private fun collapseIfExpanded() {
        if (_state.value.expanded) {
            _state.value = _state.value.copy(expanded = false)
        }
    }

    private fun setVisibleInternal(value: Boolean) {
        if (_visible.value == value) return
        _visible.value = value
        onVisibilityChanged()
    }

    private fun cancelPendingDetach() {
        pendingDetachRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingDetachRunnable = null
    }

    private fun cancelPendingShow() {
        pendingShowRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShowRunnable = null
    }

    private fun onExitAnimationFinished() {
        // Keep the non-touchable window attached while suppressed by portrait immersive mode so
        // WindowInsets callbacks continue delivering status-bar restoration events.
        if (portraitImmersive && requestedVisible && canAttachWindow()) {
            return
        }
        if (!_visible.value && rootContainer != null) {
            val pending = pendingDetachRunnable
            cancelPendingDetach()
            if (pending != null) {
                pending.run()
            } else {
                detachWindow()
            }
        }
    }

    private fun onWidenedChanged(widened: Boolean) {
        if (isWidened == widened) return
        isWidened = widened
        if (rootContainer != null) {
            applyLayoutParams(expanded = _state.value.expanded)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachWindow() {
        if (released) return
        val wm = windowManager ?: return
        if (!canAttachWindow()) return
        refreshCutout(insetsCutout = null)
        portraitImmersive = false
        setVisibleInternal(false)

        val themedContext = ContextThemeWrapper(
            AppLanguages.wrap(serviceContext),
            R.style.Theme_OpenTune,
        )
        val owner = OverlayLifecycleOwner()

        val container = FrameLayout(themedContext).apply {
            clipChildren = false
            clipToPadding = false
            setViewTreeLifecycleOwner(owner)
            setViewTreeViewModelStoreOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_OUTSIDE && _state.value.expanded) {
                    actions.onCollapse()
                    true
                } else {
                    false
                }
            }
            setOnApplyWindowInsetsListener { view, insets ->
                handleWindowInsets(insets)
                view.onApplyWindowInsets(insets)
            }
        }

        val compose = ComposeView(themedContext).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setContent {
                val overlayState by state.collectAsState()
                val geometry by cutout.collectAsState()
                val isVisible by visible.collectAsState()
                NotchPlayerOverlay(
                    state = overlayState,
                    cutout = geometry,
                    visible = isVisible,
                    actions = actions,
                    onWidenedChanged = ::onWidenedChanged,
                    onExitAnimationFinished = ::onExitAnimationFinished,
                )
            }
        }
        container.addView(
            compose,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val params = buildLayoutParams(expanded = _state.value.expanded)
        owner.attach()
        val added = runCatching {
            wm.addView(container, params)
            true
        }.onFailure { error ->
            DebugLog.w(TAG, "Failed to add notch overlay window", error)
            container.setOnTouchListener(null)
            container.setOnApplyWindowInsetsListener(null)
            container.removeAllViews()
            container.setViewTreeLifecycleOwner(null)
            container.setViewTreeViewModelStoreOwner(null)
            container.setViewTreeSavedStateRegistryOwner(null)
            owner.detach()
        }.getOrDefault(false)

        if (!added) return

        lifecycleOwner = owner
        rootContainer = container
        container.requestApplyInsets()

        cancelPendingShow()
        val showTask = Runnable {
            pendingShowRunnable = null
            if (rootContainer === container && requestedVisible && !portraitImmersive && canAttachWindow()) {
                setVisibleInternal(true)
            }
        }
        pendingShowRunnable = showTask
        mainHandler.post(showTask)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun detachWindow() {
        cancelPendingDetach()
        cancelPendingShow()
        isWidened = false
        portraitImmersive = false
        val container = rootContainer
        rootContainer = null
        if (container != null) {
            container.setOnTouchListener(null)
            container.setOnApplyWindowInsetsListener(null)
            runCatching {
                if (container.isAttachedToWindow) {
                    windowManager?.removeViewImmediate(container)
                }
            }.onFailure { error ->
                DebugLog.w(TAG, "Failed to remove notch overlay window", error)
            }
            container.removeAllViews()
            container.setViewTreeLifecycleOwner(null)
            container.setViewTreeViewModelStoreOwner(null)
            container.setViewTreeSavedStateRegistryOwner(null)
        }
        lifecycleOwner?.detach()
        lifecycleOwner = null
    }

    private fun buildLayoutParams(expanded: Boolean): WindowManager.LayoutParams {
        val geometry = _cutout.value
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_SECURE
        if (portraitImmersive) {
            flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else if (expanded) {
            flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        }

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            x = computeHorizontalOffsetPx(geometry, expanded)
            y = computeVerticalOffsetPx(geometry)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            title = WINDOW_TITLE
        }
    }

    private fun applyLayoutParams(expanded: Boolean) {
        val container = rootContainer ?: return
        val wm = windowManager ?: return
        val updated = buildLayoutParams(expanded)
        if (container.isAttachedToWindow) {
            runCatching { wm.updateViewLayout(container, updated) }
                .onFailure { error -> DebugLog.w(TAG, "Failed to update overlay layout", error) }
        }
    }

    private fun computeHorizontalOffsetPx(geometry: CutoutGeometry, expanded: Boolean): Int {
        if (expanded || isWidened || !geometry.hasCutout) return 0
        val screenCenterX = geometry.screenWidthPx / 2
        val rawOffset = geometry.cutoutCenterXPx - screenCenterX
        val estimatedHalfPillPx = ((geometry.cutoutWidthDp + 128f) * 0.5f * geometry.density).roundToInt()
        val edgeMarginPx = (8f * geometry.density).roundToInt()
        val maxOffset = (screenCenterX - estimatedHalfPillPx - edgeMarginPx).coerceAtLeast(0)
        return rawOffset.coerceIn(-maxOffset, maxOffset)
    }

    private fun computeVerticalOffsetPx(geometry: CutoutGeometry): Int {
        val minTopPx = (3f * geometry.density).roundToInt()
        if (!geometry.hasCutout) {
            return (8f * geometry.density).roundToInt()
        }
        val pillHeightPx = ((geometry.cutoutHeightDp + 6f).coerceIn(34f, 42f) * geometry.density).roundToInt()
        val centeredOnCutout = geometry.cutoutTopPx + (geometry.cutoutHeightPx - pillHeightPx) / 2
        return centeredOnCutout.coerceAtLeast(minTopPx)
    }

    private fun handleWindowInsets(insets: WindowInsets) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            refreshCutout(insets.displayCutout)
        }
        val immersiveNow = isStatusBarHidden(insets)
        val immersiveChanged = immersiveNow != portraitImmersive
        if (immersiveChanged) {
            portraitImmersive = immersiveNow
            if (immersiveNow) {
                collapseIfExpanded()
                setVisibleInternal(false)
            } else if (requestedVisible && canAttachWindow()) {
                setVisibleInternal(true)
            }
        }
        if (rootContainer != null) {
            applyLayoutParams(expanded = _state.value.expanded)
        }
    }

    @Suppress("DEPRECATION")
    private fun isStatusBarHidden(insets: WindowInsets): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return !insets.isVisible(WindowInsets.Type.statusBars())
        }
        return insets.stableInsetTop > 0 && insets.systemWindowInsetTop == 0
    }

    private fun refreshCutout(insetsCutout: DisplayCutout?) {
        val measured = measureCutout(insetsCutout)
        if (measured != _cutout.value) {
            _cutout.value = measured
        }
    }

    private fun measureCutout(insetsCutout: DisplayCutout?): CutoutGeometry {
        val density = serviceContext.resources.displayMetrics.density.coerceAtLeast(1f)
        val screenWidthPx = resolveScreenWidthPx()
        val displayCutout = insetsCutout ?: resolveWindowMetricsCutout()
        val topRect = displayCutout?.let { extractTopCutoutRect(it, density) }

        if (topRect != null && topRect.width() > 0 && topRect.height() > 0) {
            return CutoutGeometry(
                hasCutout = true,
                cutoutWidthPx = topRect.width(),
                cutoutHeightPx = topRect.height(),
                cutoutTopPx = topRect.top.coerceAtLeast(0),
                cutoutCenterXPx = topRect.centerX().coerceIn(0, screenWidthPx),
                screenWidthPx = screenWidthPx,
                density = density,
            )
        }

        // Safe fallback for notchless screens or devices that do not report a top DisplayCutout.
        val fallbackHeightPx = (32f * density).roundToInt()
        val fallbackTopPx = (8f * density).roundToInt()
        return CutoutGeometry(
            hasCutout = false,
            cutoutWidthPx = 0,
            cutoutHeightPx = fallbackHeightPx,
            cutoutTopPx = fallbackTopPx,
            cutoutCenterXPx = screenWidthPx / 2,
            screenWidthPx = screenWidthPx,
            density = density,
        )
    }

    private fun resolveScreenWidthPx(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager?.currentWindowMetrics?.bounds?.width()?.takeIf { it > 0 }?.let { return it }
        }
        return serviceContext.resources.displayMetrics.widthPixels.coerceAtLeast(1)
    }

    private fun resolveWindowMetricsCutout(): DisplayCutout? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return windowManager?.currentWindowMetrics?.windowInsets?.displayCutout
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return rootContainer?.rootWindowInsets?.displayCutout
        }
        return null
    }

    private fun extractTopCutoutRect(cutout: DisplayCutout, density: Float): Rect? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val top = cutout.boundingRectTop
            if (top.width() > 0 && top.height() > 0) return top
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val maxTopThresholdPx = (24f * density).roundToInt()
            return cutout.boundingRects.firstOrNull { rect ->
                rect.top <= maxTopThresholdPx && rect.width() > 0 && rect.height() > 0
            }
        }
        return null
    }

    private fun isLandscape(config: Configuration): Boolean =
        config.orientation == Configuration.ORIENTATION_LANDSCAPE

    private companion object {
        const val TAG = "NotchOverlayManager"
        const val WINDOW_TITLE = "OpenTuneNotchOverlay"
        const val EXIT_DETACH_FALLBACK_MS = 320L
    }
}
