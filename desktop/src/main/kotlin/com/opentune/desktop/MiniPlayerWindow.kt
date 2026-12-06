package com.opentune.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DragIndicator
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.opentune.data.model.Song
import java.awt.MouseInfo
import java.awt.Toolkit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared state for desktop fork enhancements: System Tray visibility and the floating Mini Player.
 */
object DesktopForkState {
    private const val PREFS_NAME = "opentune_desktop_fork"
    private const val KEY_MINIMIZE_TO_TRAY = "minimize_to_tray"

    private val prefs by lazy { appContext.getSharedPreferences(PREFS_NAME, 0) }

    private val _mainVisible = MutableStateFlow(true)
    val mainVisible: StateFlow<Boolean> = _mainVisible.asStateFlow()

    private val _miniVisible = MutableStateFlow(false)
    val miniVisible: StateFlow<Boolean> = _miniVisible.asStateFlow()

    private val _minimizeToTray = MutableStateFlow(true)
    val minimizeToTray: StateFlow<Boolean> = _minimizeToTray.asStateFlow()

    fun init() {
        _minimizeToTray.value = prefs.getBoolean(KEY_MINIMIZE_TO_TRAY, true)
    }

    fun showMain() {
        _mainVisible.value = true
        DesktopWindow.window?.let { w ->
            w.isVisible = true
            w.extendedState = java.awt.Frame.NORMAL
            w.toFront()
            w.requestFocus()
        }
    }

    fun hideMainToTray() {
        _mainVisible.value = false
    }

    fun toggleMain() {
        if (_mainVisible.value) hideMainToTray() else showMain()
    }

    fun showMini() {
        _miniVisible.value = true
    }

    fun hideMini() {
        _miniVisible.value = false
    }

    fun toggleMini() {
        _miniVisible.value = !_miniVisible.value
    }

    fun setMinimizeToTray(enabled: Boolean) {
        _minimizeToTray.value = enabled
        prefs.edit().putBoolean(KEY_MINIMIZE_TO_TRAY, enabled).apply()
    }
}

private val MINI_WIDTH = 380.dp
private val MINI_HEIGHT_COMPACT = 132.dp
private val MINI_HEIGHT_SEARCH = 348.dp

/**
 * Compact, always-on-top floating music widget with playback controls and an instant song search bar.
 */
@Composable
internal fun MiniPlayerWindow(
    onOpenMain: () -> Unit,
    onClose: () -> Unit,
) {
    val initialPos = remember {
        val screen = runCatching { Toolkit.getDefaultToolkit().screenSize }.getOrNull()
        if (screen != null) {
            WindowPosition((screen.width - 410).coerceAtLeast(24).dp, (screen.height - 210).coerceAtLeast(24).dp)
        } else {
            WindowPosition.PlatformDefault
        }
    }
    val windowState = rememberWindowState(size = DpSize(MINI_WIDTH, MINI_HEIGHT_COMPACT), position = initialPos)

    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<Song>>(emptyList()) }
    var searchError by remember { mutableStateOf<String?>(null) }

    val expanded = query.isNotBlank() && (searching || results.isNotEmpty() || searchError != null)
    LaunchedEffect(expanded) {
        val targetHeight = if (expanded) MINI_HEIGHT_SEARCH else MINI_HEIGHT_COMPACT
        if (windowState.size.height != targetHeight) {
            windowState.size = DpSize(MINI_WIDTH, targetHeight)
        }
    }

    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed.length < 2) {
            results = emptyList()
            searchError = null
            searching = false
            return@LaunchedEffect
        }
        delay(350)
        searching = true
        searchError = null
        val found = withContext(Dispatchers.IO) { runCatching { Pages.search(trimmed) } }
        searching = false
        found.onSuccess { list ->
            results = list.take(6)
            if (list.isEmpty()) searchError = "No results"
        }.onFailure {
            results = emptyList()
            searchError = "Search failed"
        }
    }

    Window(
        onCloseRequest = onClose,
        title = "OpenTune Mini",
        icon = rememberLogo(Logo.APP),
        state = windowState,
        alwaysOnTop = true,
        undecorated = true,
        transparent = true,
        resizable = false,
    ) {
        val scope = rememberCoroutineScope()
        val queue by Player.queue.collectAsState()
        val index by Player.index.collectAsState()
        val playing by Player.playing.collectAsState()
        val loading by Player.loading.collectAsState()
        val song = queue.getOrNull(index)
        var progress by remember { mutableFloatStateOf(0f) }

        LaunchedEffect(song?.videoId, playing) {
            while (true) {
                val dur = Player.durationMs()
                val pos = Player.positionMs()
                progress = if (dur > 0) (pos.toFloat() / dur.toFloat()).coerceIn(0f, 1f) else 0f
                delay(500)
            }
        }

        fun playFirstMatch() {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) return
            if (results.isNotEmpty()) {
                Player.playAll(results, 0)
                query = ""
                results = emptyList()
                return
            }
            scope.launch {
                searching = true
                searchError = null
                val found = withContext(Dispatchers.IO) { runCatching { Pages.search(trimmed) } }
                searching = false
                found.onSuccess { list ->
                    if (list.isNotEmpty()) {
                        Player.playAll(list, 0)
                        query = ""
                        results = emptyList()
                    } else {
                        searchError = "No results"
                    }
                }.onFailure {
                    searchError = "Search failed"
                }
            }
        }

        val dragModifier = Modifier.pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val startWin = window.location
                val startPtr = MouseInfo.getPointerInfo()?.location ?: return@awaitEachGesture
                drag(down.id) {
                    val now = MouseInfo.getPointerInfo()?.location ?: return@drag
                    window.setLocation(startWin.x + now.x - startPtr.x, startWin.y + now.y - startPtr.y)
                }
            }
        }

        DesktopTheme {
            val shape = RoundedCornerShape(18.dp)
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(4.dp)
                    .clip(shape)
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f), shape),
                shape = shape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
                shadowElevation = 8.dp,
            ) {
                Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp)) {
                    // Top bar: drag handle + current track + controls + expand/close
                    Row(
                        modifier = Modifier.fillMaxWidth().then(dragModifier),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.DragIndicator,
                            contentDescription = "Drag",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        if (song != null) {
                            Artwork(song.thumbnailUrl, Modifier.size(38.dp), RoundedCornerShape(8.dp))
                        } else {
                            Box(
                                Modifier.size(38.dp).clip(RoundedCornerShape(8.dp))
                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Rounded.MusicNote, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                song?.title ?: "OpenTune Mini",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                song?.artist ?: "Type a song below...",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        MiniIconButton(Icons.Rounded.SkipPrevious, "Previous", enabled = song != null, onClick = Player::previous)
                        Box(
                            Modifier
                                .padding(horizontal = 2.dp)
                                .size(32.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = if (song != null) 1f else 0.35f))
                                .clickable(enabled = song != null, onClick = Player::toggle),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (loading) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.onPrimary)
                            } else {
                                Icon(
                                    if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                    if (playing) "Pause" else "Play",
                                    tint = MaterialTheme.colorScheme.onPrimary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                        MiniIconButton(Icons.Rounded.SkipNext, "Next", enabled = song != null, onClick = Player::next)
                        MiniIconButton(Icons.Rounded.OpenInFull, "Open full app", onClick = onOpenMain)
                        MiniIconButton(Icons.Rounded.Close, "Close mini player", onClick = onClose)
                    }

                    // Thin progress line
                    Spacer(Modifier.height(6.dp))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(CircleShape)
                            .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)),
                    ) {
                        Box(
                            Modifier
                                .fillMaxWidth(progress)
                                .height(3.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primary),
                        )
                    }

                    // Instant search bar
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(34.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.85f))
                            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            Icons.Rounded.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            if (query.isEmpty()) {
                                Text(
                                    "Type a song and press Enter...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodySmall.copy(color = MaterialTheme.colorScheme.onSurface),
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .onPreviewKeyEvent { ev ->
                                        if (ev.type == KeyEventType.KeyDown && (ev.key == Key.Enter || ev.key == Key.NumPadEnter)) {
                                            playFirstMatch()
                                            true
                                        } else if (ev.type == KeyEventType.KeyDown && ev.key == Key.Escape) {
                                            query = ""
                                            results = emptyList()
                                            true
                                        } else {
                                            false
                                        }
                                    },
                            )
                        }
                        if (searching) {
                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.8.dp)
                        } else if (query.isNotEmpty()) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "Clear",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp).clickable {
                                    query = ""
                                    results = emptyList()
                                    searchError = null
                                },
                            )
                        }
                    }

                    // Search results list
                    if (expanded) {
                        Spacer(Modifier.height(6.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                        if (searchError != null && results.isEmpty()) {
                            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                                Text(searchError!!, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                itemsIndexed(results, key = { i, s -> "${s.videoId}-$i" }) { idx, item ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable {
                                                Player.playAll(results, idx)
                                                query = ""
                                                results = emptyList()
                                            }
                                            .padding(horizontal = 6.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Artwork(item.thumbnailUrl, Modifier.size(30.dp), RoundedCornerShape(6.dp))
                                        Spacer(Modifier.width(8.dp))
                                        Column(Modifier.weight(1f)) {
                                            Text(item.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(item.artist, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MiniIconButton(icon: ImageVector, description: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier
            .size(28.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 0.9f else 0.3f),
            modifier = Modifier.size(18.dp),
        )
    }
}
