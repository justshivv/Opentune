package com.opentune.ui.welcome

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.clearAndSetSemantics
import com.opentune.data.Welcome
import com.opentune.ui.MOUNT_CHROME
import com.opentune.ui.MOUNT_HOSTS
import com.opentune.ui.MOUNT_ROOT
import com.opentune.ui.theme.SystemBars

/**
 * The [welcome] while it's [due], then the [app]. On the welcome's last step, where everything
 * Home starts from has been chosen, the app is built out of sight beneath it a part at a time
 * (see AppRoot's mount stages), each once the page has been left alone for a moment ([quiet]):
 * right after an install that takes long enough to see, and there nobody waits for it. What
 * shows itself over any page (questions, tips) is left for after. The parts not yet there as the
 * welcome ends are built the same way under the still page, which only then fades.
 */
@Composable
internal fun WelcomeThenApp(
    due: Boolean,
    reduceMotion: Boolean,
    /** Told whether the welcome is on its last step. */
    welcome: @Composable (onLastStep: (Boolean) -> Unit) -> Unit,
    quiet: suspend () -> Unit = { Welcome.awaitQuiet(QUIET_MS) },
    app: @Composable (mountStage: Int) -> Unit,
) {
    var over by remember { mutableStateOf(due) }
    var lastStep by remember { mutableStateOf(false) }
    var stage by remember { mutableIntStateOf(if (due) 0 else MOUNT_HOSTS) }
    val shown = remember { Animatable(if (due) 1f else 0f) }
    LaunchedEffect(due, lastStep) {
        if (due) {
            // Asked for again in Settings: it comes up over the page, which is then taken down.
            // So is one built already when the reader goes back a step, to choose again.
            over = true
            shown.animateTo(1f, tween(if (reduceMotion) 160 else 320))
            if (!lastStep) stage = 0
            else for (next in MOUNT_ROOT..MOUNT_CHROME) {
                if (stage >= next) continue
                quiet()
                stage = next
                repeat(2) { withFrameNanos { } }
            }
        } else if (over) {
            for (next in MOUNT_ROOT..MOUNT_HOSTS) {
                if (stage >= next) continue
                stage = next
                repeat(2) { withFrameNanos { } }
            }
            shown.animateTo(0f, tween(if (reduceMotion) 120 else 260))
            over = false
            lastStep = false
            Welcome.appIsUp()
        }
    }
    Box(Modifier.fillMaxSize()) {
        // The app sets the system bars for its own pages; until it's there, they follow the welcome.
        if (stage < MOUNT_ROOT) SystemBars(MaterialTheme.colorScheme.background)
        // Under the welcome a screen reader doesn't find it either.
        else Box(if (over) Modifier.fillMaxSize().clearAndSetSemantics { } else Modifier.fillMaxSize()) { app(stage) }
        if (over) {
            Box(
                Modifier.fillMaxSize()
                    .graphicsLayer { alpha = shown.value }
                    .pointerInput(due) {
                        awaitPointerEventScope {
                            while (true) {
                                val touch = awaitPointerEvent(PointerEventPass.Initial)
                                // On its way out, it takes no more touches and lets none through to a half-built page.
                                if (due) Welcome.touched() else touch.changes.forEach { it.consume() }
                            }
                        }
                    },
            ) { welcome { lastStep = it } }
        }
    }
}

/** How long the last step is left alone before a part of the app is built under it. */
private const val QUIET_MS = 600L
