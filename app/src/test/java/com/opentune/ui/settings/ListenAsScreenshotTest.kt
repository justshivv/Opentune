package com.opentune.ui.settings

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.asImage
import coil3.test.FakeImageLoaderEngine
import com.opentune.data.account.SavedAccount
import com.opentune.data.model.AccountChannel
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.data.settings.materialLookApplied
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Listen as sheet's content, drawn to build/screenshots/settings/listen-as-*.png. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class ListenAsScreenshotTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    private val accounts = listOf(
        SavedAccount("a", "Alex", "@alex-music", "https://img/a1", active = true),
        SavedAccount("b", "Alex Work", "alex.work@example.com", "https://img/a2", active = false),
    )
    private val profiles = listOf(
        AccountChannel("Alex", "@alex-music", "https://img/a1", pageId = null, dataSyncId = null, activeOnWeb = true),
        AccountChannel("Night Drive Radio", "Brand channel", "https://img/a3", pageId = "p1", dataSyncId = "d1", activeOnWeb = false),
    )

    @Before fun setUp() {
        AppSettings.init(ApplicationProvider.getApplicationContext())
        AppSettings.updateAll { materialLookApplied(it, true) }
        val engine = FakeImageLoaderEngine.Builder().apply {
            listOf(0xFFB0643A, 0xFF3A7BD5, 0xFF7A4FD0).forEachIndexed { i, c ->
                intercept({ it is String && it.endsWith("a${i + 1}") }, android.graphics.drawable.ColorDrawable(c.toInt()).asImage())
            }
        }.build()
        SingletonImageLoader.setUnsafe(ImageLoader.Builder(ApplicationProvider.getApplicationContext<android.content.Context>()).components { add(engine) }.build())
    }

    @After fun tearDown() {
        AppSettings.updateAll { materialLookApplied(it, false) }
    }

    @Test fun personal() = draw("listen-as", listeningAs = null)

    @Test fun brandChannel() = draw("listen-as-brand", listeningAs = "Night Drive Radio")

    /** Edit shows the remove buttons and the sign-out under the profile in use. */
    @Test fun editing() {
        var removed: SavedAccount? = null
        draw("listen-as-edit", listeningAs = null, onRemove = { removed = it }) {
            compose.onNodeWithText("Edit").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Sign out of this account").performClick()
        }
        assertEquals("a", removed?.id)
    }

    private fun draw(name: String, listeningAs: String?, onRemove: (SavedAccount) -> Unit = {}, act: () -> Unit = {}) {
        val theme = ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false, seedColor = 0xFF9C4A3E.toInt(), pureBlack = false)
        compose.setContent {
            OpenTuneTheme(theme) {
                Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(top = 40.dp)) {
                    Column(
                        Modifier.padding(horizontal = 8.dp).clip(RoundedCornerShape(32.dp))
                            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            .verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 16.dp),
                    ) {
                        ListenAsContent(
                            accounts = accounts, listeningAs = listeningAs, profiles = profiles,
                            onSwitch = {}, onRemove = onRemove, onListenAs = { _, _ -> }, onAddAccount = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        act()
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        File("build/screenshots/settings/$name.png").apply { parentFile!!.mkdirs() }.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
