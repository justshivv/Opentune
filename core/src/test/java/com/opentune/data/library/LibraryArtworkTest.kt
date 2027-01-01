package com.opentune.data.library

import android.content.Context
import android.graphics.Bitmap
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The library's covers kept on the phone: each fetched once, and never more than there's room for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class LibraryArtworkTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val folder get() = File(context.filesDir, "library-artwork")
    private val asked = CopyOnWriteArrayList<String>()
    private val broken = CopyOnWriteArrayList<String>()
    private val download = LibraryArtwork.download
    private val maxBytes = LibraryArtwork.maxBytes

    @Before fun setUp() {
        // A picture of exactly 1,000 bytes; what follows its end is ignored.
        val png = ByteArrayOutputStream().also { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray().copyOf(1_000)
        LibraryArtwork.download = { url, to -> asked += url; if (url in broken) false else { to.writeBytes(png); true } }
        LibraryArtwork.init(context)
    }

    @After fun tearDown() {
        LibraryArtwork.download = download
        LibraryArtwork.maxBytes = maxBytes
    }

    private fun url(name: String) = "https://covers.example/$name.png"

    /** Keeps [urls], then waits until a cover asked for after them has come: they're fetched in turn. */
    private fun keep(vararg urls: String, opened: Boolean = false) {
        LibraryArtwork.keep(urls.toList(), opened)
        waitFor { idle() }
    }

    private fun idle(): Boolean {
        val pending = LibraryArtwork::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(LibraryArtwork) as Set<*>
        return pending.isEmpty()
    }

    private fun waitFor(done: () -> Boolean) {
        Thread.sleep(150)
        val end = System.currentTimeMillis() + 5_000
        while (!done()) { assertTrue("timed out", System.currentTimeMillis() < end); Thread.sleep(20) }
    }

    /** Covers kept by earlier versions are found again only while their names stay the same. */
    @Test fun `a cover keeps the file name it always had`() {
        val covers = List(300) { url("name$it") }
        keep(*covers.toTypedArray())
        fun before(url: String) = java.security.MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).joinToString("") { "%02x".format(it) }
        covers.forEach { assertTrue(it, File(folder, before(it)).isFile) }
    }

    @Test fun `each cover once, one that failed again, and room kept`() {
        val (a, b) = url("a") to url("b")
        broken += b
        keep(a, b)
        assertNotNull(LibraryArtwork.local(a))
        assertNull(LibraryArtwork.local(b))
        broken.clear()
        // The next like hands over the whole library: only the one that failed is fetched.
        keep(a, b)
        assertEquals(listOf(a, b, b), asked.toList())
        assertNotNull(LibraryArtwork.local(b))

        // Room for ten: the library's own stop at nine, a page being looked at still gets its covers.
        LibraryArtwork.maxBytes = 10_000
        keep(*Array(20) { url("lib$it") })
        assertEquals(9, folder.listFiles()!!.size)
        val page = Array(3) { url("page$it") }
        keep(*page, opened = true)
        page.forEach { assertNotNull(it, LibraryArtwork.local(it)) }
        assertTrue(folder.listFiles()!!.sumOf { it.length() } <= 10_000)
    }
}
