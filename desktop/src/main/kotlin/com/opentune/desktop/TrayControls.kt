package com.opentune.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import com.opentune.ui.theme.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.opentune.data.model.Song
import java.awt.BasicStroke
import java.awt.Graphics2D
import java.awt.GraphicsEnvironment
import java.awt.Point
import java.awt.Polygon
import java.awt.RenderingHints
import java.awt.SystemTray
import java.awt.TrayIcon
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.event.WindowEvent
import java.awt.event.WindowFocusListener
import java.awt.geom.RoundRectangle2D
import java.awt.image.BufferedImage
import javax.swing.SwingUtilities

/**
 * Installs direct 1-click playback controls in the Windows/OS System Tray:
 *   [ |◀ ]  [ ▶ / ❚❚ ]  [ ▶| ]  [ OpenTune ]
 *
 * Left-click on any media icon immediately triggers Previous, Play/Pause, or Next in a single click.
 * Left-click on the OpenTune icon shows the main window.
 * Right-click on any icon opens a crisp, HiDPI Compose dark popup menu (avoiding AWT's broken
 * HiDPI PopupMenu rendering on Windows).
 */
@Composable
fun DirectTaskbarTray(
    mainVisible: Boolean,
    miniVisible: Boolean,
    currentSong: Song?,
    playing: Boolean,
    onToggleMain: () -> Unit,
    onShowMain: () -> Unit,
    onToggleMini: () -> Unit,
    onQuit: () -> Unit,
) {
    if (!SystemTray.isSupported()) return

    var menuAnchor by remember { mutableStateOf<Point?>(null) }

    val icons = remember {
        TrayIconSet(
            app = renderAppTrayIcon(),
            prev = renderPrevIcon(),
            play = renderPlayIcon(),
            pause = renderPauseIcon(),
            next = renderNextIcon(),
        )
    }

    val trayHolder = remember { arrayOfNulls<TrayIcon>(4) }

    DisposableEffect(Unit) {
        val tray = SystemTray.getSystemTray()

        fun makeIcon(image: BufferedImage, tooltip: String, onLeftClick: () -> Unit): TrayIcon {
            return TrayIcon(image, tooltip).apply {
                isImageAutoSize = true
                addMouseListener(object : MouseAdapter() {
                    override fun mouseReleased(e: MouseEvent) {
                        when (e.button) {
                            MouseEvent.BUTTON1 -> {
                                menuAnchor = null
                                onLeftClick()
                            }
                            MouseEvent.BUTTON3 -> {
                                val pt = Point(e.xOnScreen, e.yOnScreen)
                                SwingUtilities.invokeLater { menuAnchor = pt }
                            }
                        }
                    }
                })
            }
        }

        // Windows inserts new TrayIcons to the LEFT of existing ones in the notification area.
        // Adding [App, Next, Play/Pause, Prev] yields left-to-right: [ |◀ ] [ ▶ ] [ ▶| ] [ OpenTune ].
        val appIcon = makeIcon(icons.app, "OpenTune") { onShowMain() }
        val nextIcon = makeIcon(icons.next, "Next") { Player.next() }
        val playPauseIcon = makeIcon(if (playing) icons.pause else icons.play, "Play / Pause") { Player.toggle() }
        val prevIcon = makeIcon(icons.prev, "Previous") { Player.previous() }

        val list = listOf(appIcon, nextIcon, playPauseIcon, prevIcon)
        list.forEachIndexed { idx, ti ->
            trayHolder[idx] = ti
            runCatching { tray.add(ti) }
        }

        onDispose {
            list.forEach { ti -> runCatching { tray.remove(ti) } }
            for (i in trayHolder.indices) trayHolder[i] = null
        }
    }

    LaunchedEffect(playing, currentSong) {
        val appIcon = trayHolder[0]
        val playPauseIcon = trayHolder[2]
        appIcon?.toolTip = currentSong?.let { "OpenTune — ${it.title}" } ?: "OpenTune"
        playPauseIcon?.image = if (playing) icons.pause else icons.play
        playPauseIcon?.toolTip = when {
            currentSong == null -> "Play / Pause"
            playing -> "Pause: ${currentSong.title}"
            else -> "Play: ${currentSong.title}"
        }
    }

    val anchor = menuAnchor
    if (anchor != null) {
        TrayPopupMenuWindow(
            anchorScreenPx = anchor,
            mainVisible = mainVisible,
            miniVisible = miniVisible,
            currentSong = currentSong,
            onToggleMain = {
                menuAnchor = null
                onToggleMain()
            },
            onToggleMini = {
                menuAnchor = null
                onToggleMini()
            },
            onQuit = {
                menuAnchor = null
                onQuit()
            },
            onDismiss = { menuAnchor = null },
        )
    }
}

private data class TrayIconSet(
    val app: BufferedImage,
    val prev: BufferedImage,
    val play: BufferedImage,
    val pause: BufferedImage,
    val next: BufferedImage,
)

@Composable
private fun TrayPopupMenuWindow(
    anchorScreenPx: Point,
    mainVisible: Boolean,
    miniVisible: Boolean,
    currentSong: Song?,
    onToggleMain: () -> Unit,
    onToggleMini: () -> Unit,
    onQuit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val menuWidth = 256
    val menuHeight = if (currentSong != null) 212 else 160

    val pos = remember(anchorScreenPx, menuHeight) {
        computeMenuPosition(anchorScreenPx, menuWidth, menuHeight)
    }
    val state = rememberWindowState(
        position = WindowPosition(pos.first.dp, pos.second.dp),
        size = DpSize(menuWidth.dp, menuHeight.dp),
    )

    Window(
        onCloseRequest = onDismiss,
        state = state,
        title = "OpenTune Menu",
        undecorated = true,
        transparent = true,
        resizable = false,
        alwaysOnTop = true,
        focusable = true,
    ) {
        DisposableEffect(window) {
            val focusListener = object : WindowFocusListener {
                override fun windowGainedFocus(e: WindowEvent?) = Unit
                override fun windowLostFocus(e: WindowEvent?) {
                    onDismiss()
                }
            }
            window.addWindowFocusListener(focusListener)
            SwingUtilities.invokeLater {
                window.toFront()
                window.requestFocus()
            }
            onDispose { window.removeWindowFocusListener(focusListener) }
        }

        DesktopTheme {
            val shape = RoundedCornerShape(14.dp)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(shape)
                    .border(1.dp, Color.White.copy(alpha = 0.14f), shape)
                    .onPreviewKeyEvent { ev ->
                        if (ev.type == KeyEventType.KeyDown && ev.key == Key.Escape) {
                            onDismiss()
                            true
                        } else {
                            false
                        }
                    },
                color = Color(0xFF18181E),
                shape = shape,
                tonalElevation = 8.dp,
            ) {
                Column(
                    modifier = Modifier.padding(vertical = 8.dp, horizontal = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    if (currentSong != null) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text(
                                text = currentSong.title,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            if (currentSong.artist.isNotBlank()) {
                                Text(
                                    text = currentSong.artist,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.65f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 4.dp, horizontal = 4.dp),
                            color = Color.White.copy(alpha = 0.10f),
                        )
                    }

                    TrayMenuRow(
                        icon = if (mainVisible) Icons.Rounded.VisibilityOff else Icons.Rounded.OpenInFull,
                        label = if (mainVisible) "Hide to tray" else "Open OpenTune",
                        onClick = onToggleMain,
                    )
                    TrayMenuRow(
                        icon = Icons.Rounded.PictureInPictureAlt,
                        label = if (miniVisible) "Hide Mini Player" else "Floating Mini Player",
                        onClick = onToggleMini,
                    )

                    HorizontalDivider(
                        modifier = Modifier.padding(vertical = 4.dp, horizontal = 4.dp),
                        color = Color.White.copy(alpha = 0.10f),
                    )

                    TrayMenuRow(
                        icon = Icons.Rounded.Close,
                        label = "Quit",
                        tint = Color(0xFFFF6B6B),
                        onClick = onQuit,
                    )
                }
            }
        }
    }
}

@Composable
private fun TrayMenuRow(
    icon: ImageVector,
    label: String,
    tint: Color = Color.White,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(9.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = tint.copy(alpha = 0.9f),
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Converts a physical/AWT screen click coordinate into logical Compose dp coordinates
 * placed cleanly above the taskbar and clamped inside the display bounds.
 */
private fun computeMenuPosition(anchor: Point, widthDp: Int, heightDp: Int): Pair<Int, Int> {
    val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
    val gd = ge.screenDevices.firstOrNull { it.defaultConfiguration.bounds.contains(anchor) }
        ?: ge.defaultScreenDevice
    val gc = gd.defaultConfiguration
    val bounds = gc.bounds
    val scaleX = gc.defaultTransform.scaleX.takeIf { it > 0.0 } ?: 1.0
    val scaleY = gc.defaultTransform.scaleY.takeIf { it > 0.0 } ?: 1.0

    // Note: in modern JBR on Windows, MouseEvent.xOnScreen is already in logical user-space coordinates
    // matching gc.bounds, while some setups report device pixels outside gc.bounds. Handle both cleanly.
    val inBounds = bounds.contains(anchor)
    val ax = if (inBounds) anchor.x else (anchor.x / scaleX).toInt()
    val ay = if (inBounds) anchor.y else (anchor.y / scaleY).toInt()

    val minX = bounds.x + 8
    val maxX = (bounds.x + bounds.width - widthDp - 8).coerceAtLeast(minX)
    val minY = bounds.y + 8
    val maxY = (bounds.y + bounds.height - heightDp - 48).coerceAtLeast(minY)

    val x = (ax - widthDp / 2).coerceIn(minX, maxX)
    // Open below the click when the tray lives in a top bar (macOS / Linux top panel), otherwise above it.
    val inTopHalf = ay < bounds.y + bounds.height / 2
    val rawY = if (inTopHalf) ay + 14 else ay - heightDp - 14
    val y = rawY.coerceIn(minY, maxY)
    return x to y
}

// ---- High-DPI crisp vector tray icons (64x64) ----------------------------------

private fun newTrayCanvas(draw: (Graphics2D, Int) -> Unit): BufferedImage {
    val s = 64
    val img = BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB)
    val g = img.createGraphics()
    g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
    g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
    g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE)
    draw(g, s)
    g.dispose()
    return img
}

private fun renderPrevIcon(): BufferedImage = newTrayCanvas { g, _ ->
    g.color = java.awt.Color.WHITE
    // Left vertical bar
    g.fill(RoundRectangle2D.Double(10.0, 12.0, 8.0, 40.0, 3.0, 3.0))
    // Left-pointing triangle
    val tri = Polygon(
        intArrayOf(52, 52, 22),
        intArrayOf(12, 52, 32),
        3,
    )
    g.fillPolygon(tri)
}

private fun renderPlayIcon(): BufferedImage = newTrayCanvas { g, _ ->
    g.color = java.awt.Color.WHITE
    val tri = Polygon(
        intArrayOf(16, 16, 52),
        intArrayOf(10, 54, 32),
        3,
    )
    g.fillPolygon(tri)
}

private fun renderPauseIcon(): BufferedImage = newTrayCanvas { g, _ ->
    g.color = java.awt.Color.WHITE
    g.fill(RoundRectangle2D.Double(14.0, 11.0, 12.0, 42.0, 4.0, 4.0))
    g.fill(RoundRectangle2D.Double(38.0, 11.0, 12.0, 42.0, 4.0, 4.0))
}

private fun renderNextIcon(): BufferedImage = newTrayCanvas { g, _ ->
    g.color = java.awt.Color.WHITE
    // Right-pointing triangle
    val tri = Polygon(
        intArrayOf(12, 12, 42),
        intArrayOf(12, 52, 32),
        3,
    )
    g.fillPolygon(tri)
    // Right vertical bar
    g.fill(RoundRectangle2D.Double(46.0, 12.0, 8.0, 40.0, 3.0, 3.0))
}

private fun renderAppTrayIcon(): BufferedImage = newTrayCanvas { g, s ->
    // Rounded black tile matching OpenTune's icon
    g.color = java.awt.Color(0x0A, 0x0A, 0x0C)
    g.fill(RoundRectangle2D.Double(2.0, 2.0, (s - 4).toDouble(), (s - 4).toDouble(), 16.0, 16.0))

    // Crisp white waveform bars
    g.color = java.awt.Color.WHITE
    g.stroke = BasicStroke(5.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
    val bars = listOf(
        15 to 12,
        23 to 24,
        32 to 34,
        41 to 22,
        49 to 12,
    )
    val cy = s / 2
    for ((x, h) in bars) {
        val half = h / 2
        g.drawLine(x, cy - half, x, cy + half)
    }
}
