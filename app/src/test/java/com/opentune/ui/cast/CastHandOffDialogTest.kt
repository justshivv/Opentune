package com.opentune.ui.cast

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.opentune.cast.MusicAssistant.HandOffPrompt.Action
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-w320dp-h640dp", application = android.app.Application::class)
class CastHandOffDialogTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(action: Action, button: String, confirm: Boolean) {
        val answers = mutableListOf<Boolean>()
        compose.setContent { MaterialTheme { HandOffDecision(action) { answers.add(it) } } }
        if (action == Action.RETRY) {
            compose.onNodeWithText("Play next available").assertDoesNotExist()
        } else {
            compose.onNodeWithText("Telegram audio", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Retry").assertDoesNotExist()
        }
        if (action == Action.NONE) compose.onNodeWithText("Play next available").assertDoesNotExist()
        compose.onNodeWithText(button).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(listOf(confirm), answers) }
    }

    @Test fun unsupportedCanAdvance() = show(Action.PLAY_NEXT, "Play next available", true)
    @Test fun unsupportedCanStayPaused() = show(Action.PLAY_NEXT, "Cancel", false)
    @Test fun failureCanRetry() = show(Action.RETRY, "Retry", true)
    @Test fun endOfQueueOnlyAcknowledges() = show(Action.NONE, "OK", false)
}
