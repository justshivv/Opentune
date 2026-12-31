package com.opentune.widget

import org.junit.Assume.assumeFalse

/**
 * Skips a test that draws the vector icons where they can't be: Robolectric's Windows build
 * doesn't read a path's ".5" (it wants "0.5"), which nearly every icon has. Phones and CI do.
 */
internal fun assumeIconsCanBeRead() =
    assumeFalse("Robolectric on Windows can't read the icons", System.getProperty("os.name").orEmpty().startsWith("Windows"))
