package com.opentune.ui.library

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.performTouchInput
import org.junit.Test
import org.robolectric.annotation.Config

/**
 * Library's faces as pictures, to build/screenshots/library-switch: part way through a swipe
 * to Playlists and after it, the pill while a finger rocks across the middle, Playlists pulled
 * to refresh and loading, and where a shelf's fling meeting a second pull leaves the faces.
 */
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", application = android.app.Application::class)
class LibrarySwitchScreenshots : LibraryFacesStage() {

    /** Library open a moment (its covers read meanwhile), then a finger slides it over to Playlists. */
    @Test fun switchToPlaylists() {
        showLibrary()
        compose.mainClock.autoAdvance = false
        frames(20)
        seedGate.complete(Unit)
        frames(60)
        val y = plainY()
        root().performTouchInput { down(Offset(width * 0.95f, y)) }
        var x = width * 0.95f
        for (stop in listOf(25, 50, 75)) {
            val target = width * 0.95f - width * stop / 100f
            repeat(8) { x += (target - x) / (8 - it); frames(1); root().performTouchInput { moveTo(Offset(x, y)) } }
            frames(4)
            save(snapshot(), "switch-$stop")
        }
        root().performTouchInput { up() }
        frames(4)
        save(snapshot(), "switch-released")
        frames(150)
        save(snapshot(), "switch-after")
    }

    /** The finger rocks across the middle and back: the pill's button, frame by frame. */
    @Test fun pillWhileRocking() {
        seedGate.complete(Unit)
        showLibrary()
        compose.mainClock.autoAdvance = false
        val y = plainY()
        root().performTouchInput { down(Offset(width * 0.9f, y)) }
        var x = width * 0.9f
        var shot = 0
        for (to in listOf(0.38f, 0.62f, 0.4f, 0.66f)) {
            val target = width * 0.9f - width * to
            repeat(6) { x += (target - x) / (6 - it); frames(1); root().performTouchInput { moveTo(Offset(x, y)) } }
            frames(10)
            save(snapshot(), "pill-rock-${shot++}")
        }
        root().performTouchInput { up() }
        frames(150)
        save(snapshot(), "pill-rock-settled")
    }

    /** Playlists pulled down past the line, then let go and loading. */
    @Test fun pullToRefreshOnPlaylists() {
        seedGate.complete(Unit)
        showLibrary()
        compose.mainClock.autoAdvance = false
        tap(pill("Playlists"))
        frames(150)
        root().performTouchInput { down(Offset(width * 0.5f, height * 0.4f)) }
        var y = height * 0.4f
        repeat(14) { y += dp(40f); frames(1); root().performTouchInput { moveTo(Offset(width * 0.5f, y)) } }
        frames(8)
        save(snapshot(), "pull-mid")
        root().performTouchInput { up() }
        frames(30)
        save(snapshot(), "pull-refreshing")
    }

    /** A shelf flicked to its end while a second finger pulls along the row that can't scroll. */
    @Test fun shelfFlingMeetsAPull() {
        seedGate.complete(Unit)
        showLibrary()
        val rows = shelves()
        val shelfY = rows.first { it.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() > 0f }.boundsInRoot.center.y
        val stillY = rows.first { it.config[SemanticsProperties.HorizontalScrollAxisRange].maxValue() == 0f }.boundsInRoot.center.y
        fun shelf() = shelves().first { shelfY in it.boundsInRoot.top..it.boundsInRoot.bottom }.config[SemanticsProperties.HorizontalScrollAxisRange]
        compose.mainClock.autoAdvance = false
        var end = -1f
        while (shelf().value() != end) { end = shelf().value(); drag(Offset(width * 0.9f, shelfY), Offset(-width * 0.5f, 0f), steps = 30); frames(60) }
        repeat(5) { drag(Offset(width * 0.1f, shelfY), Offset(width * 0.6f, 0f), steps = 40); frames(60) }
        var left = end - 560f
        while (left > 0f) { val step = minOf(left, width * 0.6f); drag(Offset(width * 0.9f, shelfY), Offset(-(step + 30f), 0f), steps = 40); frames(60); left -= step }
        drag(Offset(width * 0.9f, shelfY), Offset(-485f, 0f), steps = 3)
        drag(Offset(width * 0.4f, stillY), Offset(-width * 0.22f, 0f), steps = 7)
        frames(240)
        save(snapshot(), "shelf-fling-then-pull")
    }
}
