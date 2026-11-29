package com.opentune.ui.library

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.opentune.data.settings.ThemeMode
import com.opentune.data.settings.ThemeSettings
import com.opentune.ui.share.ShareCard
import com.opentune.ui.theme.OpenTuneTheme
import java.io.File
import java.util.Calendar
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Saving a Replay page to the phone's photos, its file name, and the menu that offers it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class ReplayShareTest {
    @get:Rule val compose = createAndroidComposeRule<androidx.activity.ComponentActivity>()

    @Test fun fileNameNamesThePeriodThePageAndTheMoment() {
        val at = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 29, 20, 15, 2) }.timeInMillis
        assertEquals("NepTune-Replay-2026-top-album-20261129-201502.png", replayFileName(ReplayRange.YEAR, "top-album", at))
        assertEquals("NepTune-Replay-2026-11-summary-20261129-201502.png", replayFileName(ReplayRange.MONTH, "summary", at))
        assertEquals("NepTune-Replay-2026-W48-minutes-20261129-201502.png", replayFileName(ReplayRange.WEEK, "minutes", at))
        assertEquals("NepTune-Replay-All-time-intro-20261129-201502.png", replayFileName(ReplayRange.ALL, "intro", at))
        // Only characters every gallery and file system takes.
        assertTrue(Regex("[A-Za-z0-9.-]+").matches(replayFileName(ReplayRange.MONTH, "top-song", at)))
    }

    @Test fun fromAndroid10ThePictureGoesToPicturesNepTuneWithNoPermission() {
        val values = ShareCard.pictureValues("NepTune-Replay-2026-summary-20261129-201502.png", 29)
        assertEquals("NepTune-Replay-2026-summary-20261129-201502.png", values.getAsString(MediaStore.Images.Media.DISPLAY_NAME))
        assertEquals("image/png", values.getAsString(MediaStore.Images.Media.MIME_TYPE))
        assertEquals("Pictures/NepTune", values.getAsString(MediaStore.Images.Media.RELATIVE_PATH))
        assertEquals(1, values.getAsInteger(MediaStore.Images.Media.IS_PENDING))
        assertFalse(ShareCard.saveNeedsPermission)
    }

    @Test fun beforeAndroid10TheMediaStoreIsToldOnlyTheNameAndType() {
        val values = ShareCard.pictureValues("a.png", 28)
        assertEquals(setOf(MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.MIME_TYPE), values.keySet())
    }

    @Test fun savingWritesThePngAndThenLetsOtherAppsSeeIt() {
        val media = Robolectric.setupContentProvider(FakeMedia::class.java, MediaStore.AUTHORITY)
        media.file = File.createTempFile("saved", ".png")
        val bitmap = Bitmap.createBitmap(108, 192, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF3B2F94.toInt()) }
        val uri = runBlocking { ShareCard.saveImage(ApplicationProvider.getApplicationContext(), bitmap, "NepTune-Replay-2026-top-album-20261129-201502.png") }
        assertEquals("content", uri.scheme)
        assertEquals(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), media.insertedInto)
        val inserted = media.inserted.single()
        assertEquals("Pictures/NepTune", inserted.getAsString(MediaStore.Images.Media.RELATIVE_PATH))
        assertEquals(1, inserted.getAsInteger(MediaStore.Images.Media.IS_PENDING))
        // Once written, no longer pending.
        assertEquals(0, media.updated.single().getAsInteger(MediaStore.Images.Media.IS_PENDING))
        val back = BitmapFactory.decodeFile(media.file.absolutePath)
        assertNotNull(back)
        assertEquals(108, back.width)
    }

    @Test fun theShareButtonOffersShareAndSave() {
        compose.setContent {
            OpenTuneTheme(ThemeSettings(mode = ThemeMode.DARK, dynamicColor = false)) {
                ReplayStory(ReplayFixtures.long(), ReplayRange.YEAR, onDismiss = {}, startPage = 4)
            }
        }
        compose.onNodeWithContentDescription("Share this page").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Share").assertIsDisplayed()
        compose.onNodeWithText("Save to Photos").assertIsDisplayed()
    }

    /** Stands in for the media store: keeps what it's told and writes to one file. */
    class FakeMedia : ContentProvider() {
        lateinit var file: File
        val inserted = mutableListOf<ContentValues>()
        val updated = mutableListOf<ContentValues>()
        var insertedInto: Uri? = null
        override fun onCreate() = true
        override fun insert(uri: Uri, values: ContentValues?): Uri {
            insertedInto = uri
            inserted += ContentValues(values)
            return ContentUris.withAppendedId(uri, 7)
        }
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int { updated += ContentValues(values); return 1 }
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 1
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
        override fun getType(uri: Uri) = "image/png"
    }
}
