package com.opentune.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import com.opentune.ui.theme.AppIcons
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A long translated value beside a setting's arrow must leave its title room to read. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi", application = android.app.Application::class)
class NavRowWidthTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aLongValueLeavesTheTitleRoom() {
        compose.setContent {
            MaterialTheme(darkColorScheme()) {
                Column(Modifier.background(MaterialTheme.colorScheme.background)) {
                    NavRow(
                        "Sfondo della pagina playlist",
                        onClick = {},
                        summary = "Il colore della copertina sfuma lungo la pagina, sopra una morbida sfocatura",
                        icon = ImageVector.vectorResource(AppIcons.Star),
                        value = "Sfocatura della copertina",
                    )
                    NavRow("Lingua", onClick = {}, value = "Italiano")
                }
            }
        }
        val title = compose.onNodeWithText("Sfondo della pagina playlist", useUnmergedTree = true).getBoundsInRoot()
        val value = compose.onNodeWithText("Sfocatura della copertina", useUnmergedTree = true).getBoundsInRoot()
        // Before, the value took the row and the title was a column three letters wide.
        assertTrue("title is ${title.width} wide", title.width > 130.dp)
        assertTrue("value is ${value.width} wide", value.width < 160.dp)
        assertTrue("the value stays right of the title", value.left >= title.right)
        // A short value is left as it was.
        assertTrue(compose.onNodeWithText("Lingua", useUnmergedTree = true).getBoundsInRoot().width > 40.dp)

        val dir = java.io.File("build/screenshots").apply { mkdirs() }
        val view = compose.activity.window.decorView
        val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height / 3, android.graphics.Bitmap.Config.ARGB_8888)
        view.draw(android.graphics.Canvas(bitmap))
        java.io.File(dir, "navrow-long-value.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
}
