package com.opentune.desktop

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The mini player's window state: its shapes, its size limits, staying on a screen, and what it keeps between launches. */
class MiniWindowTest {
    private val main = Area(0f, 0f, 1920f, 1040f)
    private val second = Area(1920f, 0f, 1280f, 984f)
    private val margin = 10f

    private fun MiniState.area() = MiniLayout.bounds(this, margin)!!

    private fun onScreen(a: Area, screen: Area) =
        a.x >= screen.x && a.y >= screen.y && a.right <= screen.right && a.bottom <= screen.bottom

    @Test fun startsCompactAndPinnedInTheMainScreensBottomRightCorner() {
        val s = MiniLayout.placed(MiniState(), listOf(main, second), margin)
        assertEquals(MiniMode.COMPACT, s.mode)
        assertTrue(s.pinned)
        val a = s.area()
        assertEquals(MiniLayout.COMPACT_WIDTH + 2 * margin, a.width)
        assertEquals(MiniLayout.COMPACT_HEIGHT + 2 * margin, a.height)
        // The card (inside the shadow's margin) is EDGE from the corner.
        assertEquals(main.right - MiniLayout.EDGE, a.right - margin, 0.01f)
        assertEquals(main.bottom - MiniLayout.EDGE, a.bottom - margin, 0.01f)
    }

    @Test fun togglingSwapsTheShapesAndBack() {
        val compact = MiniLayout.placed(MiniState(), listOf(main), margin)
        val artwork = MiniLayout.toggled(compact, listOf(main), margin)
        assertEquals(MiniMode.ARTWORK, artwork.mode)
        assertEquals(MiniLayout.ARTWORK_SIDE to MiniLayout.ARTWORK_SIDE, MiniLayout.card(artwork))
        val back = MiniLayout.toggled(artwork, listOf(main), margin)
        assertEquals(MiniMode.COMPACT, back.mode)
        assertEquals(MiniLayout.COMPACT_WIDTH to MiniLayout.COMPACT_HEIGHT, MiniLayout.card(back))
        // Back where it started: the corner it was parked in held still both ways.
        assertEquals(compact.x!!, back.x!!, 0.01f)
        assertEquals(compact.y!!, back.y!!, 0.01f)
    }

    @Test fun togglingKeepsTheCornerNearestTheScreensEdge() {
        // Parked bottom-right: the square grows up and to the left, its bottom-right corner still.
        val bottomRight = MiniLayout.placed(MiniState(), listOf(main), margin)
        val grown = MiniLayout.toggled(bottomRight, listOf(main), margin)
        assertEquals(bottomRight.area().right, grown.area().right, 0.01f)
        assertEquals(bottomRight.area().bottom, grown.area().bottom, 0.01f)
        // Parked top-left: it grows down and to the right, its top-left corner still.
        val topLeft = MiniState(x = 40f, y = 40f)
        val grown2 = MiniLayout.toggled(topLeft, listOf(main), margin)
        assertEquals(40f, grown2.x!!, 0.01f)
        assertEquals(40f, grown2.y!!, 0.01f)
    }

    @Test fun sizesStayWithinTheirLimits() {
        val compact = MiniState(x = 100f, y = 100f)
        assertEquals(MiniLayout.COMPACT_MIN, MiniLayout.resized(compact, -1000f, 0f).compactWidth)
        assertEquals(MiniLayout.COMPACT_MAX, MiniLayout.resized(compact, 1000f, 0f).compactWidth)
        assertEquals(400f, MiniLayout.resized(compact, 40f, 500f).compactWidth)
        // The strip's height never changes.
        assertEquals(MiniLayout.COMPACT_HEIGHT, MiniLayout.card(MiniLayout.resized(compact, 40f, 500f)).second)
        val artwork = compact.copy(mode = MiniMode.ARTWORK)
        assertEquals(MiniLayout.ARTWORK_MIN, MiniLayout.resized(artwork, -1000f, -1000f).artworkSide)
        assertEquals(MiniLayout.ARTWORK_MAX, MiniLayout.resized(artwork, 1000f, 0f).artworkSide)
        // Square: the larger of the two moves decides.
        val bigger = MiniLayout.resized(artwork, 10f, 60f)
        assertEquals(360f, bigger.artworkSide)
        assertEquals(360f to 360f, MiniLayout.card(bigger))
        // Resizing one shape leaves the other's size alone.
        assertEquals(MiniLayout.ARTWORK_SIDE, MiniLayout.resized(compact, 100f, 100f).artworkSide)
        // Out-of-range sizes, as from an edited file, are drawn within the limits.
        assertEquals(MiniLayout.COMPACT_MAX to MiniLayout.COMPACT_HEIGHT, MiniLayout.card(compact.copy(compactWidth = 9000f)))
        assertEquals(MiniLayout.ARTWORK_MIN, MiniLayout.sane(artwork.copy(artworkSide = 3f)).artworkSide)
        assertEquals(MiniLayout.COMPACT_WIDTH, MiniLayout.sane(compact.copy(compactWidth = Float.NaN)).compactWidth)
    }

    @Test fun aPlaceOnAMonitorThatsGoneMovesOntoTheMainScreen() {
        // Left on the second monitor, which has since been unplugged.
        val s = MiniState(x = 2600f, y = 500f)
        val placed = MiniLayout.placed(s, listOf(main), margin)
        assertTrue(onScreen(placed.area(), main))
        // With the second monitor still there, it stays where it was.
        assertEquals(s, MiniLayout.placed(s, listOf(main, second), margin))
    }

    @Test fun aWindowHalfOffAScreenIsPulledBackOntoIt() {
        val s = MiniState(mode = MiniMode.ARTWORK, x = 1700f, y = -100f)
        val placed = MiniLayout.placed(s, listOf(main, second), margin)
        // Mostly on the main screen: moved just enough to be wholly on it.
        assertTrue(onScreen(placed.area(), main))
        assertEquals(main.right - placed.area().width, placed.x!!, 0.01f)
        assertEquals(0f, placed.y!!, 0.01f)
        // A screen whose origin isn't 0,0 (a monitor left of and above the main one).
        val left = Area(-1280f, -200f, 1280f, 1000f)
        val there = MiniLayout.placed(MiniState(x = -1300f, y = 700f), listOf(main, left), margin)
        assertTrue(onScreen(there.area(), left))
        // Toggling near an edge keeps it on the screen too.
        val nearEdge = MiniState(x = main.right - 200f, y = 10f)
        assertTrue(onScreen(MiniLayout.toggled(nearEdge, listOf(main), margin).area(), main))
    }

    @Test fun noScreensLeavesItAsItIs() {
        val s = MiniState(x = 5f, y = 6f)
        assertEquals(s, MiniLayout.placed(s, emptyList(), margin))
        assertNull(MiniLayout.bounds(MiniState(), margin))
    }

    @Test fun pinShapeSizeAndPlaceAreSavedAndRestored() {
        val dir = Files.createTempDirectory("mini-prefs").toFile()
        try {
            val first = MiniPrefs(android.content.Context(dir).getSharedPreferences("mini", 0))
            // Nothing saved yet: compact, pinned, not placed, and the window put away on opening.
            assertEquals(MiniState(), first.load())
            assertTrue(first.minimiseApp)
            val saved = MiniState(MiniMode.ARTWORK, x = 1500.5f, y = 700f, compactWidth = 420f, artworkSide = 340f, pinned = false)
            first.save(saved)
            first.minimiseApp = false
            // As at the next launch: a new Context reading the same folder.
            val again = MiniPrefs(android.content.Context(dir).getSharedPreferences("mini", 0))
            assertEquals(saved, again.load())
            assertFalse(again.load().pinned)
            assertFalse(again.minimiseApp)
            // Pinned again, and saved again.
            again.save(saved.copy(pinned = true))
            assertTrue(MiniPrefs(android.content.Context(dir).getSharedPreferences("mini", 0)).load().pinned)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aDamagedFileFallsBackToTheDefaults() {
        val dir = Files.createTempDirectory("mini-prefs").toFile()
        try {
            val prefs = android.content.Context(dir).getSharedPreferences("mini", 0)
            prefs.edit().putString("mode", "SIDEWAYS").putString("compact_width", "wide").putFloat("artwork_side", 99_999f).apply()
            val s = MiniPrefs(prefs).load()
            assertEquals(MiniMode.COMPACT, s.mode)
            assertEquals(MiniLayout.ARTWORK_MAX, s.artworkSide)
            assertTrue(s.compactWidth in MiniLayout.COMPACT_MIN..MiniLayout.COMPACT_MAX)
        } finally {
            dir.deleteRecursively()
        }
    }
}
