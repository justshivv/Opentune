package com.opentune.desktop

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.sun.jna.Pointer
import java.awt.Cursor
import java.awt.GraphicsEnvironment
import java.awt.MouseInfo
import java.awt.Toolkit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import kotlin.math.min

/** The mini player's two shapes: a slim strip, or the cover on its own as a square. */
internal enum class MiniMode { COMPACT, ARTWORK }

/** A rectangle on the desktop, in the window system's units (what Compose calls dp for a window). */
internal data class Area(val x: Float, val y: Float, val width: Float, val height: Float) {
    val right: Float get() = x + width
    val bottom: Float get() = y + height

    /** How much of [o] this covers, as an area; 0 when they don't meet. */
    fun overlap(o: Area): Float {
        val w = min(right, o.right) - max(x, o.x)
        val h = min(bottom, o.bottom) - max(y, o.y)
        return if (w > 0f && h > 0f) w * h else 0f
    }
}

/**
 * What the mini player keeps between launches: its shape, where it was ([x] and [y] are the
 * window's top-left corner; null until it has been placed once), its size in each shape, and
 * whether it stays above other windows.
 */
internal data class MiniState(
    val mode: MiniMode = MiniMode.COMPACT,
    val x: Float? = null,
    val y: Float? = null,
    val compactWidth: Float = MiniLayout.COMPACT_WIDTH,
    val artworkSide: Float = MiniLayout.ARTWORK_SIDE,
    val pinned: Boolean = true,
)

/**
 * The mini player's sizes and where it goes on the screen, as plain arithmetic so it can be
 * tested without a display. [margin] is the clear border a see-through window keeps round the
 * card for its shadow: the window is the card plus that much on every side.
 */
internal object MiniLayout {
    const val COMPACT_WIDTH = 360f
    const val COMPACT_HEIGHT = 96f
    const val SEARCH_HEIGHT = 236f
    const val COMPACT_MIN = 300f
    const val COMPACT_MAX = 560f
    const val ARTWORK_SIDE = 300f
    const val ARTWORK_MIN = 220f
    const val ARTWORK_MAX = 520f
    /** How far from the screen's corner it first opens. */
    const val EDGE = 24f

    /** The card's width and height in [s]'s shape, within the limits. */
    fun card(s: MiniState): Pair<Float, Float> = when (s.mode) {
        MiniMode.COMPACT -> s.compactWidth.coerceIn(COMPACT_MIN, COMPACT_MAX) to COMPACT_HEIGHT
        MiniMode.ARTWORK -> s.artworkSide.coerceIn(ARTWORK_MIN, ARTWORK_MAX).let { it to it }
    }

    /** The window's width and height: the card and its margin, plus the search drawer when open in compact mode. */
    fun window(s: MiniState, margin: Float, searchOpen: Boolean = false): Pair<Float, Float> = card(s).let { (w, h) ->
        val extra = if (searchOpen && s.mode == MiniMode.COMPACT) SEARCH_HEIGHT else 0f
        w + 2 * margin to h + extra + 2 * margin
    }

    /** The window's place on the desktop, or null before it has one. */
    fun bounds(s: MiniState, margin: Float, searchOpen: Boolean = false): Area? {
        val x = s.x ?: return null
        val y = s.y ?: return null
        val (w, h) = window(s, margin, searchOpen)
        return Area(x, y, w, h)
    }

    /** [s] with its sizes inside the limits, as read back from a file that may hold anything. */
    fun sane(s: MiniState): MiniState = s.copy(
        compactWidth = s.compactWidth.takeIf { it.isFinite() }?.coerceIn(COMPACT_MIN, COMPACT_MAX) ?: COMPACT_WIDTH,
        artworkSide = s.artworkSide.takeIf { it.isFinite() }?.coerceIn(ARTWORK_MIN, ARTWORK_MAX) ?: ARTWORK_SIDE,
        x = s.x?.takeIf { it.isFinite() },
        y = s.y?.takeIf { it.isFinite() },
    )

    /**
     * [from] made [dx] wider and [dy] taller by a drag on its edge: the strip only grows wider
     * (its height is fixed), the cover stays square and follows the larger of the two.
     */
    fun resized(from: MiniState, dx: Float, dy: Float): MiniState = when (from.mode) {
        MiniMode.COMPACT -> from.copy(compactWidth = (from.compactWidth + dx).coerceIn(COMPACT_MIN, COMPACT_MAX))
        MiniMode.ARTWORK -> from.copy(artworkSide = (from.artworkSide + max(dx, dy)).coerceIn(ARTWORK_MIN, ARTWORK_MAX))
    }

    /**
     * [s] somewhere it can be seen: where it was, when that's still on a screen, moved just far
     * enough to be wholly on the screen it overlaps most (the first screen, the main one, when
     * it overlaps none, as after a monitor was unplugged); in the main screen's bottom-right
     * corner the first time. [screens] are the screens' work areas, the main one first.
     */
    fun placed(s: MiniState, screens: List<Area>, margin: Float, searchOpen: Boolean = false): MiniState {
        val main = screens.firstOrNull() ?: return s
        val (w, h) = window(s, margin, searchOpen)
        val at = bounds(s, margin, searchOpen) ?: return s.copy(x = main.right - EDGE - w + margin, y = main.bottom - EDGE - h + margin)
        val screen = screens.maxByOrNull { it.overlap(at) }?.takeIf { it.overlap(at) > 0f } ?: main
        return s.copy(x = clamp(at.x, screen.x, screen.right - w), y = clamp(at.y, screen.y, screen.bottom - h))
    }

    /**
     * The other shape, its corner nearest the screen's edge kept where it was (so a player
     * parked bottom-right grows up and to the left), then kept on the screen.
     */
    fun toggled(s: MiniState, screens: List<Area>, margin: Float, searchOpen: Boolean = false): MiniState {
        val next = s.copy(mode = if (s.mode == MiniMode.COMPACT) MiniMode.ARTWORK else MiniMode.COMPACT)
        val before = bounds(s, margin, searchOpen) ?: return placed(next, screens, margin, searchOpen)
        val (w, h) = window(next, margin, searchOpen)
        val screen = screens.maxByOrNull { it.overlap(before) }
        val right = screen != null && before.x + before.width / 2 > screen.x + screen.width / 2
        val bottom = screen != null && before.y + before.height / 2 > screen.y + screen.height / 2
        return placed(next.copy(x = if (right) before.right - w else before.x, y = if (bottom) before.bottom - h else before.y), screens, margin, searchOpen)
    }

    /** [v] between [lo] and [hi]; [lo] when the window is bigger than the room. */
    private fun clamp(v: Float, lo: Float, hi: Float) = if (hi < lo) lo else v.coerceIn(lo, hi)
}

/** The mini player's saved state, in a preferences file of its own (~/.opentune/prefs/mini.properties). */
internal class MiniPrefs(private val prefs: android.content.SharedPreferences) {
    fun load(): MiniState = runCatching {
        MiniLayout.sane(
            MiniState(
                mode = runCatching { MiniMode.valueOf(prefs.getString("mode", MiniMode.COMPACT.name)!!) }.getOrDefault(MiniMode.COMPACT),
                x = if (prefs.contains("x")) prefs.getFloat("x", 0f) else null,
                y = if (prefs.contains("y")) prefs.getFloat("y", 0f) else null,
                compactWidth = prefs.getFloat("compact_width", MiniLayout.COMPACT_WIDTH),
                artworkSide = prefs.getFloat("artwork_side", MiniLayout.ARTWORK_SIDE),
                pinned = prefs.getBoolean("pinned", true),
            ),
        )
    }.getOrDefault(MiniState())

    fun save(s: MiniState) {
        runCatching {
            val e = prefs.edit()
                .putString("mode", s.mode.name)
                .putFloat("compact_width", s.compactWidth)
                .putFloat("artwork_side", s.artworkSide)
                .putBoolean("pinned", s.pinned)
            if (s.x != null && s.y != null) e.putFloat("x", s.x).putFloat("y", s.y) else e.remove("x").remove("y")
            e.apply()
        }
    }

    /** Whether opening the mini player puts the main window away (minimised), as a picture-in-picture does. */
    var minimiseApp: Boolean
        get() = runCatching { prefs.getBoolean("minimise_app", true) }.getOrDefault(true)
        set(on) { runCatching { prefs.edit().putBoolean("minimise_app", on).apply() } }
}

/**
 * The mini player: a small window of its own over everything else, with the song, play and
 * pause, skip, and a line to seek along (see [MiniPlayer] for what it shows). It only drives
 * [Player], as the main window's bar does, so the media keys and the system's media controls
 * carry on as they are.
 *
 * Opened from the top bar's button, Ctrl+Shift+M or the tray. Opening it minimises the main
 * window (a setting); "Back to NepTune" brings that back and closes the mini player. With the
 * main window closed into the tray, the mini player stays; without a tray, closing the main
 * window while the mini player is open only hides it, and closing the mini player then brings
 * the main window back, so the music never stops because a window closed.
 */
internal object MiniWindow {
    private val prefs by lazy { MiniPrefs(appContext.getSharedPreferences("mini", android.content.Context.MODE_PRIVATE)) }

    private val _open = MutableStateFlow(false)
    val open: StateFlow<Boolean> = _open.asStateFlow()

    private val _searchOpen = MutableStateFlow(false)
    val searchOpen: StateFlow<Boolean> = _searchOpen.asStateFlow()
    /** Saved y-coordinate before moving up to make room for the compact search drawer. */
    private var preSearchY: Float? = null

    private val _state by lazy { MutableStateFlow(prefs.load()) }
    val state: StateFlow<MiniState> get() = _state.asStateFlow()

    private val _minimiseApp by lazy { MutableStateFlow(prefs.minimiseApp) }
    val minimiseApp: StateFlow<Boolean> get() = _minimiseApp.asStateFlow()

    fun setMinimiseApp(on: Boolean) {
        _minimiseApp.value = on
        prefs.minimiseApp = on
    }

    /**
     * Whether the window is see-through, with its own rounded corners and shadow drawn round
     * the card. On Windows only when the main window already is (Mica or Acrylic chosen, on
     * Direct3D, and its start settled): a see-through window needs Direct3D there, and stalled or
     * closed the app on some computers, which [WindowsFrame] guards against. Otherwise it's an
     * ordinary square window, with Windows 11 rounding its corners.
     */
    val seeThrough: Boolean by lazy { if (WindowsFrame.isWindows) WindowsFrame.transparent else true }

    /** The clear border round the card, for its shadow, when the window is see-through. */
    val margin: Dp get() = if (seeThrough) 10.dp else 0.dp

    fun show() {
        if (_open.value) { bringToFront(); return }
        _state.value = MiniLayout.placed(_state.value, screens(), margin.value)
        _open.value = true
    }

    fun close() {
        closeSearch()
        _open.value = false
    }

    fun toggleSearch() {
        if (_searchOpen.value) closeSearch() else openSearch()
    }

    private fun openSearch() {
        if (_searchOpen.value) return
        val before = _state.value
        preSearchY = before.y
        _searchOpen.value = true
        if (before.mode == MiniMode.COMPACT) {
            // Move up if the drawer would extend past the bottom of the screen.
            _state.value = MiniLayout.placed(before, screens(), margin.value, searchOpen = true)
        }
    }

    fun closeSearch() {
        if (!_searchOpen.value) return
        _searchOpen.value = false
        val restoreY = preSearchY
        preSearchY = null
        val cur = _state.value
        if (restoreY != null && cur.mode == MiniMode.COMPACT) {
            _state.value = MiniLayout.placed(cur.copy(y = restoreY), screens(), margin.value, searchOpen = false)
        }
    }

    fun toggle() = if (_open.value) close() else show()

    /** Back to the main window: shown, restored and in front; the mini player closes. */
    fun backToApp() {
        close()
        DesktopWindow.bringToFront()
    }

    fun togglePin() = update { it.copy(pinned = !it.pinned) }

    fun toggleMode() {
        preSearchY = null
        update { MiniLayout.toggled(it, screens(), margin.value, searchOpen = _searchOpen.value) }
    }

    fun onDragged(x: Float, y: Float) {
        preSearchY = null
        update { it.copy(x = x, y = y) }
    }

    /** Changes the state; saved unless [save] is false (while a drag is still going). */
    fun update(save: Boolean = true, change: (MiniState) -> MiniState) {
        _state.value = change(_state.value)
        if (save) {
            val toSave = preSearchY?.let { _state.value.copy(y = it) } ?: _state.value
            prefs.save(toSave)
        }
    }

    /** The screens' work areas (the screen less the taskbar or Dock), the main screen first. */
    fun screens(): List<Area> = runCatching {
        if (GraphicsEnvironment.isHeadless()) return emptyList()
        val env = GraphicsEnvironment.getLocalGraphicsEnvironment()
        val main = env.defaultScreenDevice
        env.screenDevices.sortedByDescending { it == main }.map { d ->
            val gc = d.defaultConfiguration
            val b = gc.bounds
            val i = Toolkit.getDefaultToolkit().getScreenInsets(gc)
            Area((b.x + i.left).toFloat(), (b.y + i.top).toFloat(), (b.width - i.left - i.right).toFloat(), (b.height - i.top - i.bottom).toFloat())
        }
    }.getOrDefault(emptyList())

    /** The window, while it's open. */
    @Volatile internal var window: java.awt.Window? = null

    private fun bringToFront() = java.awt.EventQueue.invokeLater {
        val w = window ?: return@invokeLater
        (w as? java.awt.Frame)?.let { if (it.extendedState and java.awt.Frame.ICONIFIED != 0) it.extendedState = it.extendedState and java.awt.Frame.ICONIFIED.inv() }
        w.toFront()
        w.requestFocus()
    }

    /**
     * Windows 11's own rounded corners on the plain (not see-through) window, through DWM as
     * [WindowsFrame] asks for them on the main window. Nothing elsewhere, or if DWM refuses.
     */
    fun roundCorners(handle: Long) {
        if (!WindowsFrame.isWindows11 || seeThrough || handle == 0L) return
        runCatching {
            WindowsFrame.api?.dwm?.DwmSetWindowAttribute(Pointer(handle), DWMWA_WINDOW_CORNER_PREFERENCE, intArrayOf(DWMWCP_ROUND), 4)
        }.onFailure { System.err.println("OpenTune: mini player corners not rounded: $it") }
    }

    /**
     * The mini player's own keys: Space plays or pauses, the arrows seek five seconds (with
     * Ctrl, or ⌘ on a Mac, they skip), up and down change the volume, Escape or Ctrl+Shift+M closes it.
     */
    fun handleKey(e: KeyEvent, onClose: () -> Unit = ::close): Boolean {
        if (e.type != KeyEventType.KeyDown) return false
        val mod = if (DesktopWindow.isMac) e.isMetaPressed else e.isCtrlPressed
        if (mod && e.key == Key.K) {
            toggleSearch()
            return true
        }
        if (_searchOpen.value) {
            if (e.key == Key.Escape) {
                closeSearch()
                return true
            }
            return false
        }
        when {
            mod && e.isShiftPressed && e.key == Key.M -> onClose()
            mod && e.key == Key.DirectionRight -> Player.next()
            mod && e.key == Key.DirectionLeft -> Player.previous()
            e.isAltPressed || mod -> return false
            e.key == Key.Spacebar -> Player.toggle()
            e.key == Key.DirectionRight -> Player.seekBy(SEEK_MS)
            e.key == Key.DirectionLeft -> Player.seekBy(-SEEK_MS)
            e.key == Key.DirectionUp -> Player.setVolume(Player.volume.value + 0.05)
            e.key == Key.DirectionDown -> Player.setVolume(Player.volume.value - 0.05)
            e.key == Key.Escape -> onClose()
            else -> return false
        }
        return true
    }

    private const val SEEK_MS = 5_000L
    private const val DWMWA_WINDOW_CORNER_PREFERENCE = 33
    private const val DWMWCP_ROUND = 2
}

/**
 * The mini player's window, while it's open: placed where it was left, above other windows
 * while pinned. [appShown] is whether the main window is showing (not closed into the tray);
 * [keepsRunning] whether the app carries on in the tray with no window; [showApp] shows the main
 * window again. Belongs inside `application { }`, beside the main window.
 */
@Composable
internal fun MiniPlayerWindow(appShown: Boolean, keepsRunning: Boolean, showApp: () -> Unit) {
    val open by MiniWindow.open.collectAsState()
    if (!open) return
    val s by MiniWindow.state.collectAsState()
    val searchOpen by MiniWindow.searchOpen.collectAsState()
    val margin = MiniWindow.margin.value
    // Read when closing, not when the window was made: the actions below are made once, so a
    // drag in progress isn't restarted by the window drawing again.
    val appShownNow by rememberUpdatedState(appShown)
    val keepsRunningNow by rememberUpdatedState(keepsRunning)
    val showAppNow by rememberUpdatedState(showApp)
    val close: () -> Unit = remember {
        {
            MiniWindow.close()
            // With no tray to come back from, the main window comes back rather than leaving music with no window.
            if (!appShownNow && !keepsRunningNow) showAppNow()
        }
    }
    val (w, h) = MiniLayout.window(s, margin, searchOpen)
    val state = rememberWindowState(position = WindowPosition((s.x ?: 0f).dp, (s.y ?: 0f).dp), size = DpSize(w.dp, h.dp))
    LaunchedEffect(w, h) { state.size = DpSize(w.dp, h.dp) }
    LaunchedEffect(s.x, s.y) { if (s.x != null && s.y != null) state.position = WindowPosition(s.x!!.dp, s.y!!.dp) }
    Window(
        onCloseRequest = close,
        state = state,
        title = "NepTune mini player",
        icon = rememberLogo(Logo.APP),
        undecorated = true,
        transparent = MiniWindow.seeThrough,
        resizable = false,
        alwaysOnTop = s.pinned,
        onKeyEvent = { e -> MiniWindow.handleKey(e, close) },
    ) {
        MiniWindow.window = window
        androidx.compose.runtime.DisposableEffect(Unit) { onDispose { if (MiniWindow.window === window) MiniWindow.window = null } }
        LaunchedEffect(Unit) {
            // The handle exists once the window is on screen; then the main window steps aside.
            var tries = 0
            while (!(window.isDisplayable && window.windowHandle != 0L) && tries++ < 20) kotlinx.coroutines.delay(100)
            MiniWindow.roundCorners(window.windowHandle)
            if (MiniWindow.minimiseApp.value && appShown) DesktopWindow.minimize()
        }
        val actions = remember {
            MiniActions(
                toggleMode = MiniWindow::toggleMode,
                togglePin = MiniWindow::togglePin,
                toggleSearch = MiniWindow::toggleSearch,
                backToApp = MiniWindow::backToApp,
                close = close,
                drag = Modifier.miniMove({ window }, MiniWindow::toggleMode) {
                    val at = window.location
                    MiniWindow.onDragged(at.x.toFloat(), at.y.toFloat())
                },
                resize = { cursor ->
                    Modifier.miniResize(
                        { dx, dy, from -> MiniWindow.update(save = false) { MiniLayout.resized(from, dx, dy) } },
                        { MiniWindow.update { MiniLayout.placed(it, MiniWindow.screens(), MiniWindow.margin.value, searchOpen = MiniWindow.searchOpen.value) } },
                        cursor,
                    )
                },
            )
        }
        val shown = rememberMiniInfo()
        DesktopTheme(artworkSeed = rememberArtworkSeed(shown.song?.thumbnailUrl)) {
            Box(Modifier.fillMaxSize().padding(MiniWindow.margin)) {
                MiniPlayer(shown, s.mode, s.pinned, actions, seeThrough = MiniWindow.seeThrough, searchOpen = searchOpen, onCloseSearch = MiniWindow::closeSearch)
            }
        }
    }
}

/**
 * Moves the window with the pointer from wherever this is pressed and dragged (put it behind
 * the controls, so they keep their own presses); a double click calls [onDoubleClick].
 * [onMoved] runs once a drag ends.
 */
internal fun Modifier.miniMove(window: () -> java.awt.Window?, onDoubleClick: () -> Unit, onMoved: () -> Unit): Modifier = pointerInput(Unit) {
    var lastAt = 0L
    var lastWhere = Offset.Zero
    awaitEachGesture {
        val down = awaitFirstDown()
        val twice = down.uptimeMillis - lastAt <= viewConfiguration.doubleTapTimeoutMillis &&
            (down.position - lastWhere).getDistance() <= viewConfiguration.touchSlop
        if (twice) {
            lastAt = 0L
            down.consume()
            onDoubleClick()
            return@awaitEachGesture
        }
        lastAt = down.uptimeMillis
        lastWhere = down.position
        val w = window() ?: return@awaitEachGesture
        val from = w.location
        val pointer = MouseInfo.getPointerInfo()?.location ?: return@awaitEachGesture
        var moved = false
        drag(down.id) {
            val now = MouseInfo.getPointerInfo()?.location ?: return@drag
            if (now.x != pointer.x || now.y != pointer.y) {
                w.setLocation(from.x + now.x - pointer.x, from.y + now.y - pointer.y)
                moved = true
            }
        }
        if (moved) onMoved()
    }
}

/**
 * A grip that resizes the window: [onDrag] gets how far the pointer has gone since the press and
 * the state the drag started from; [onEnd] runs when it's let go. Shows the resize pointer.
 */
internal fun Modifier.miniResize(onDrag: (dx: Float, dy: Float, from: MiniState) -> Unit, onEnd: () -> Unit, cursor: Int = Cursor.SE_RESIZE_CURSOR): Modifier =
    pointerHoverIcon(PointerIcon(Cursor(cursor))).pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val start = MouseInfo.getPointerInfo()?.location ?: return@awaitEachGesture
            val from = MiniWindow.state.value
            drag(down.id) { change ->
                change.consume()
                val now = MouseInfo.getPointerInfo()?.location ?: return@drag
                onDrag((now.x - start.x).toFloat(), (now.y - start.y).toFloat(), from)
            }
            onEnd()
        }
    }
