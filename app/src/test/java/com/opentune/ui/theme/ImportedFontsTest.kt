package com.opentune.ui.theme

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.opentune.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ImportedFontsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    @Test fun copiesARealFontAndDoesNotDependOnTheOriginalDocument() {
        val source = File(context.cacheDir, "import-test.ttf")
        context.resources.openRawResource(R.font.outfit_variable).use { input -> source.outputStream().use { input.copyTo(it) } }
        val (id, name) = ImportedFonts.importFont(context, source.uri())
        assertEquals("import-test.ttf", name)
        source.delete()
        assertNotNull(ImportedFonts.file(context, id))
        ImportedFonts.remove(context, id)
        assertNull(ImportedFonts.file(context, id))
    }
    /** As a document's address; Uri.fromFile leaves a Windows path's backslashes in. */
    private fun File.uri(): Uri = Uri.parse(toURI().toString())

    @Test fun aLongNameIsCutOnlyAfterItsEndingIsRead() {
        val source = File(context.cacheDir, "a".repeat(120) + ".ttf")
        context.resources.openRawResource(R.font.outfit_variable).use { input -> source.outputStream().use { input.copyTo(it) } }
        val (id, name) = ImportedFonts.importFont(context, source.uri())
        assertEquals("a".repeat(100), name)
        ImportedFonts.remove(context, id)
        source.delete()
    }
    @Test fun rejectsNonFontsOversizedFilesAndExternalPaths() {
        assertNull(ImportedFonts.file(context, "../../other-file"))
        val source = File(context.cacheDir, "bad.ttf").apply { writeText("not a font") }
        assertThrows(Exception::class.java) { ImportedFonts.importFont(context, source.uri()) }
        java.io.RandomAccessFile(source, "rw").use { it.setLength(ImportedFonts.MAX_BYTES.toLong() + 1) }
        assertThrows(IllegalArgumentException::class.java) { ImportedFonts.importFont(context, source.uri()) }
        source.delete()
    }
}
