package com.opentune.ui.cast

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import com.opentune.cast.Cast
import com.opentune.cast.MusicAssistant
import com.opentune.cast.MusicAssistant.HandOffPrompt.Action
import com.opentune.ui.theme.Text

/** The prompt belongs to the active receiver, even if the device picker is already closed. */
@Composable
internal fun CastHandOffDialog() {
    val session by Cast.session.collectAsState()
    val speaker = session?.receiver as? MusicAssistant ?: return
    key(speaker) {
        val pending by speaker.handOffPrompt.collectAsState()
        val prompt = pending
        if (prompt != null) {
            HandOffDecision(prompt.action) { confirm -> speaker.answerHandOff(prompt, confirm) }
        }
    }
}

@Composable
internal fun HandOffDecision(action: Action, answer: (Boolean) -> Unit) {
    val cancel = { answer(false) }
    AlertDialog(
        onDismissRequest = cancel,
        title = { Text(if (action == Action.RETRY) "Couldn't cast this song" else "This track can't be cast") },
        text = {
            Text(
                when (action) {
                    Action.PLAY_NEXT -> "Telegram audio can only play on this device. Start the next available track from the beginning?"
                    Action.NONE -> "Telegram audio can only play on this device. There are no more tracks to cast. Your queue is paused."
                    Action.RETRY -> "Your queue is paused. Try again from the same position?"
                },
            )
        },
        confirmButton = {
            if (action == Action.NONE) {
                TextButton(onClick = cancel) { Text("OK") }
            } else {
                TextButton(onClick = { answer(true) }) {
                    Text(if (action == Action.PLAY_NEXT) "Play next available" else "Retry")
                }
            }
        },
        dismissButton = {
            if (action != Action.NONE) TextButton(onClick = cancel) { Text("Cancel") }
        },
    )
}
