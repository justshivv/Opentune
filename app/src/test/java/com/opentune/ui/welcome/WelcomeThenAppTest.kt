package com.opentune.ui.welcome

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app is built under the welcome's last step or its still end, in parts with frames of their own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class WelcomeThenAppTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var due by mutableStateOf(true)
    private var lastStep by mutableStateOf(false)
    private val untouched = MutableStateFlow(true)
    private val stages = mutableListOf<Int>()

    private fun show() = compose.setContent {
        WelcomeThenApp(due, reduceMotion = false, welcome = { onLastStep ->
            Text("Welcome")
            LaunchedEffect(lastStep) { onLastStep(lastStep) }
        }, quiet = { untouched.first { it } }) { stage ->
            Text("App")
            SideEffect { if (stages.lastOrNull() != stage) stages += stage }
        }
    }

    @Test fun theAppIsBuiltInPartsUnderTheWelcomeOnceItIsDone() {
        show()
        compose.waitForIdle()
        compose.onNodeWithText("Welcome").assertExists()
        assertTrue("nothing of the app under the welcome", stages.isEmpty())
        compose.mainClock.autoAdvance = false
        due = false
        repeat(12) {
            compose.mainClock.advanceTimeByFrame()
            // It stays until the last part has been on screen.
            if (stages.size < 4) compose.onNodeWithText("Welcome").assertExists()
        }
        assertEquals(listOf(1, 2, 3, 4), stages)
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("Welcome").assertDoesNotExist()
        compose.onNodeWithText("App").assertExists()
    }

    @Test fun theLastStepBuildsTheAppOutOfSight() {
        lastStep = true
        untouched.value = false
        show()
        compose.waitForIdle()
        assertTrue("not while the page is being touched", stages.isEmpty())
        untouched.value = true
        compose.waitForIdle()
        assertEquals("all but what shows itself over any page", listOf(1, 2, 3), stages)
        compose.onNodeWithText("Welcome").assertIsDisplayed()
        compose.onNodeWithText("App").assertDoesNotExist()
        due = false
        compose.waitForIdle()
        assertEquals(listOf(1, 2, 3, 4), stages)
        compose.onNodeWithText("App").assertIsDisplayed()
        compose.onNodeWithText("Welcome").assertDoesNotExist()
    }

    @Test fun goingBackAStepTakesTheAppDownToBeBuiltFromTheNewChoices() {
        lastStep = true
        show()
        compose.waitForIdle()
        assertEquals(listOf(1, 2, 3), stages)
        lastStep = false
        compose.waitForIdle()
        stages.clear()
        lastStep = true
        compose.waitForIdle()
        assertEquals(listOf(1, 2, 3), stages)
    }

    @Test fun askedForAgainItReplacesTheApp() {
        due = false
        show()
        compose.waitForIdle()
        assertEquals("at once for everyone who has seen it", listOf(4), stages)
        due = true
        compose.waitForIdle()
        compose.onNodeWithText("Welcome").assertExists()
        compose.onNodeWithText("App").assertDoesNotExist()
        due = false
        compose.waitForIdle()
        compose.onNodeWithText("App").assertExists()
        compose.onNodeWithText("Welcome").assertDoesNotExist()
    }
}
