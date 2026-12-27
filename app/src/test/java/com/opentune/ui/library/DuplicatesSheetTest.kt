package com.opentune.ui.library

import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.library.Duplicates
import com.opentune.data.library.LibraryStore
import com.opentune.data.model.Song
import com.opentune.data.settings.AppSettings
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog

/** The Duplicates sheet: what's kept is picked first, then the rest goes at once. Pictures to build/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class DuplicatesSheetTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()
    private var open by mutableStateOf(true)

    @Before fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        AppSettings.init(context)
        AppSettings.updateUi { it.copy(reduceBlur = true, reduceAnimation = true) }
        LibraryStore.init(context)
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
        listOf(
            Song("middlebare1", "MIDDLE OF THE NIGHT", "Elley Duhé", null, "3:03"),
            Song("middlealbum", "MIDDLE OF THE NIGHT", "Elley Duhé", null, "3:04", albumName = "MIDDLE OF THE NIGHT"),
            Song("other-song1", "Kesariya", "Arijit Singh", null, "4:28"),
            Song("chandbare11", "Chand Sifarish", "Shaan, Kailash Kher", null, "4:37"),
            Song("chandalbum1", "Chand Sifarish", "Shaan, Kailash Kher", null, "4:36", albumName = "Fanaa"),
        ).asReversed().forEach { LibraryStore.setLiked(it, true) }
    }

    @After fun tearDown() {
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
        AppSettings.updateUi { it.copy(reduceBlur = false, reduceAnimation = false) }
    }

    private fun show(mode: com.opentune.data.settings.ThemeMode = com.opentune.data.settings.ThemeMode.DARK) {
        val groups = Duplicates.find(LibraryStore.liked.value)
        compose.setContent {
            OpenTuneTheme(ThemeSettings().copy(mode = mode, dynamicColor = false)) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { if (open) DuplicatesSheet(groups) { open = false } }
            }
        }
        compose.waitForIdle()
    }

    private fun row(length: String) = compose.onNode(hasText(length, substring = true))
    private fun liked() = LibraryStore.liked.value.map { it.videoId }

    @Test fun theBestCopiesAreKeptAndTheRestGoesTogether() {
        show()
        compose.onNodeWithText("2 songs appear more than once").assertExists()
        row("4:36 · Fanaa").assertIsOn()
        row("4:37").assertIsOff()
        save("duplicates")
        // The other copy of one of them instead, and both of the other.
        row("4:36 · Fanaa").performClick()
        row("4:36 · Fanaa").assertIsOff()
        row("4:37").assertIsOn()
        row("3:03").performClick()
        assertEquals("nothing goes before the button", 5, liked().size)
        save("duplicates-picked")
        compose.onNodeWithText("Remove 1 copy").performClick()
        compose.waitForIdle()
        assertFalse(open)
        assertEquals(listOf("middlebare1", "middlealbum", "other-song1", "chandbare11"), liked())
    }

    @Test fun withBothKeptThereIsNothingToRemove() {
        show(com.opentune.data.settings.ThemeMode.LIGHT)
        save("duplicates-light")
        row("4:37").performClick()
        row("3:03").performClick()
        compose.onNodeWithText("Done").performClick()
        compose.waitForIdle()
        assertFalse(open)
        assertEquals(5, liked().size)
    }

    @Test fun withNoneItSaysSo() {
        LibraryStore.importJson(Json.parseToJsonElement("{}"))
        show()
        compose.onNodeWithText("No duplicates in Liked Music").assertExists()
        save("duplicates-none")
    }

    private fun save(name: String) {
        compose.waitForIdle()
        val view = ShadowDialog.getLatestDialog().window!!.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        val file = File("build/screenshots/$name.png").apply { parentFile!!.mkdirs() }
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
