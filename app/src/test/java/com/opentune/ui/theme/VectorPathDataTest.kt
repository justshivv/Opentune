package com.opentune.ui.theme

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compose's vector PathParser turns a relative `m` after `z`/`Z` into Path.relativeMoveTo.
 * Skia on older Android versions resolves that from the last point before close instead of
 * the subpath's start, which corrupts the icon (issue #175). Keep every post-close move
 * absolute (`M`) so the path draws the same on every Android version.
 */
class VectorPathDataTest {
    private val pathData = Regex("android:pathData=\"([^\"]*)\"")
    private val relativeAfterClose = Regex("[zZ][\\s,]*[a-z]")

    @Test fun noVectorPathMovesRelativelyAfterClose() {
        // Most icons are in core, which the phone, watch and TV apps share.
        val drawables = listOf("app", "core", "tv", "wear").flatMap { module ->
            val found = File("../$module/src/main/res").listFiles()
                ?.filter { it.isDirectory && it.name.startsWith("drawable") }
                ?.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "xml" } }
                .orEmpty()
            assertTrue("No drawable XML files found in $module", found.isNotEmpty())
            found
        }

        val offenders = drawables.flatMap { file ->
            pathData.findAll(file.readText()).mapNotNull { match ->
                val path = match.groupValues[1]
                val hit = relativeAfterClose.find(path) ?: return@mapNotNull null
                val at = hit.range.first
                val from = (at - 12).coerceAtLeast(0)
                val to = (at + 16).coerceAtMost(path.length)
                "${file.name}: ...${path.substring(from, to)}..."
            }
        }
        assertTrue(
            "Relative commands after close render corrupted on older Android versions; use absolute M:\n" +
                offenders.joinToString("\n") { "  $it" },
            offenders.isEmpty(),
        )
    }
}
