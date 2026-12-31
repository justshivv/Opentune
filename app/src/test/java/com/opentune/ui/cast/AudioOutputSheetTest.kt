package com.opentune.ui.cast

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.opentune.cast.Cast
import com.opentune.cast.CastTarget
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "en-w360dp-h800dp", application = android.app.Application::class)
class AudioOutputSheetTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @After fun tearDown() = Cast.disconnect()

    @Suppress("UNCHECKED_CAST")
    private fun castTo(target: CastTarget) {
        val field = Cast::class.java.getDeclaredField("_session").apply { isAccessible = true }
        (field.get(Cast) as MutableStateFlow<Cast.Session?>).value = Cast.Session(target, null)
    }

    @Test fun thisPhoneStopsTheCast() {
        castTo(CastTarget("1", "House", CastTarget.Kind.CHROMECAST, "192.0.2.1"))
        var dismissed = false
        compose.setContent { MaterialTheme { AudioOutputSheet(onDismiss = { dismissed = true }, onCast = {}, onPipeline = {}) } }
        compose.onNodeWithText("This phone").performClick()
        compose.waitForIdle()
        assertNull(Cast.session.value)
        assertTrue(dismissed)
    }
}
