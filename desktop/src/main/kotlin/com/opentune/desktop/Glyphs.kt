package com.opentune.desktop

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

/*
 * The desktop's icons: one outline family at one stroke weight, drawn on a 24-unit grid with
 * round caps and joins, so every glyph in the window reads as one set. The shapes are Lucide's
 * (ISC licence; see THIRD_PARTY_NOTICES.md), only the ones the app uses, taken from its
 * icon-nodes.json. The transport's play, pause and skips and the liked heart are filled, as a
 * music player's main controls are; everything else is a line.
 *
 * Sizes sit on a 4dp grid: 16 in rows and menus, 18-20 on bars, 24 and up for the transport.
 */

/** How heavy every line is, in the 24-unit grid: a touch lighter than Lucide's 2, nearer a system symbol's. */
internal const val GLYPH_STROKE = 1.75f

private fun build(name: String, filled: Boolean, paths: Array<out String>): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        paths.forEach { d ->
            addPath(
                addPathNodes(d),
                fill = if (filled) SolidColor(Color.Black) else null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = GLYPH_STROKE,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
        }
    }.build()

/** A line glyph. */
private fun outline(name: String, vararg paths: String) = build(name, false, paths)

/** A filled glyph, its outline drawn too so its corners are as round as the lines'. */
private fun solid(name: String, vararg paths: String) = build(name, true, paths)

/** Every icon the desktop draws. */
internal object Glyph {
    /** Lucide's x. */
    val Close: ImageVector by lazy {
        outline(
            "Close",
            "M18 6 6 18",
            "m6 6 12 12",
        )
    }

    /** Lucide's play, filled. */
    val Play: ImageVector by lazy {
        solid(
            "Play",
            "M6 3L20 12L6 21L6 3Z",
        )
    }

    /** Lucide's pause, filled. */
    val Pause: ImageVector by lazy {
        solid(
            "Pause",
            "M15 4h2a1 1 0 0 1 1 1v14a1 1 0 0 1 -1 1h-2a1 1 0 0 1 -1 -1v-14a1 1 0 0 1 1 -1Z",
            "M7 4h2a1 1 0 0 1 1 1v14a1 1 0 0 1 -1 1h-2a1 1 0 0 1 -1 -1v-14a1 1 0 0 1 1 -1Z",
        )
    }

    /** Lucide's check. */
    val Check: ImageVector by lazy {
        outline(
            "Check",
            "M20 6 9 17l-5-5",
        )
    }

    /** Lucide's list-music. */
    val Queue: ImageVector by lazy {
        outline(
            "Queue",
            "M21 15V6",
            "M18.5 18a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5Z",
            "M12 12H3",
            "M16 6H3",
            "M12 18H3",
        )
    }

    /** Lucide's users. */
    val People: ImageVector by lazy {
        outline(
            "People",
            "M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2",
            "M5 7a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z",
            "M22 21v-2a4 4 0 0 0-3-3.87",
            "M16 3.13a4 4 0 0 1 0 7.75",
        )
    }

    /** Lucide's plus. */
    val Add: ImageVector by lazy {
        outline(
            "Add",
            "M5 12h14",
            "M12 5v14",
        )
    }

    /** Lucide's search. */
    val Search: ImageVector by lazy {
        outline(
            "Search",
            "M3 11a8 8 0 1 0 16 0a8 8 0 1 0 -16 0Z",
            "m21 21-4.3-4.3",
        )
    }

    /** Lucide's heart. */
    val Heart: ImageVector by lazy {
        outline(
            "Heart",
            "M19 14c1.49-1.46 3-3.21 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.76 0-3 .5-4.5 2-1.5-1.5-2.74-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4.05 3 5.5l7 7Z",
        )
    }

    /** Lucide's heart, filled. */
    val HeartFilled: ImageVector by lazy {
        solid(
            "HeartFilled",
            "M19 14c1.49-1.46 3-3.21 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.76 0-3 .5-4.5 2-1.5-1.5-2.74-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4.05 3 5.5l7 7Z",
        )
    }

    /** Lucide's shuffle. */
    val Shuffle: ImageVector by lazy {
        outline(
            "Shuffle",
            "M2 18h1.4c1.3 0 2.5-.6 3.3-1.7l6.1-8.6c.7-1.1 2-1.7 3.3-1.7H22",
            "m18 2 4 4-4 4",
            "M2 6h1.9c1.5 0 2.9.9 3.6 2.2",
            "M22 18h-5.9c-1.3 0-2.6-.7-3.3-1.8l-.5-.8",
            "m18 14 4 4-4 4",
        )
    }

    /** Lucide's list-video. */
    val PlayList: ImageVector by lazy {
        outline(
            "PlayList",
            "M12 12H3",
            "M16 6H3",
            "M12 18H3",
            "m16 12 5 3-5 3v-6Z",
        )
    }

    /** Lucide's link. */
    val Link: ImageVector by lazy {
        outline(
            "Link",
            "M10 13a5 5 0 0 0 7.54.54l3-3a5 5 0 0 0-7.07-7.07l-1.72 1.71",
            "M14 11a5 5 0 0 0-7.54-.54l-3 3a5 5 0 0 0 7.07 7.07l1.71-1.71",
        )
    }

    /** Lucide's search-x. */
    val SearchOff: ImageVector by lazy {
        outline(
            "SearchOff",
            "m13.5 8.5-5 5",
            "m8.5 8.5 5 5",
            "M3 11a8 8 0 1 0 16 0a8 8 0 1 0 -16 0Z",
            "m21 21-4.3-4.3",
        )
    }

    /** Lucide's settings. */
    val Settings: ImageVector by lazy {
        outline(
            "Settings",
            "M12.22 2h-.44a2 2 0 0 0-2 2v.18a2 2 0 0 1-1 1.73l-.43.25a2 2 0 0 1-2 0l-.15-.08a2 2 0 0 0-2.73.73l-.22.38a2 2 0 0 0 .73 2.73l.15.1a2 2 0 0 1 1 1.72v.51a2 2 0 0 1-1 1.74l-.15.09a2 2 0 0 0-.73 2.73l.22.38a2 2 0 0 0 2.73.73l.15-.08a2 2 0 0 1 2 0l.43.25a2 2 0 0 1 1 1.73V20a2 2 0 0 0 2 2h.44a2 2 0 0 0 2-2v-.18a2 2 0 0 1 1-1.73l.43-.25a2 2 0 0 1 2 0l.15.08a2 2 0 0 0 2.73-.73l.22-.39a2 2 0 0 0-.73-2.73l-.15-.08a2 2 0 0 1-1-1.74v-.5a2 2 0 0 1 1-1.74l.15-.09a2 2 0 0 0 .73-2.73l-.22-.38a2 2 0 0 0-2.73-.73l-.15.08a2 2 0 0 1-2 0l-.43-.25a2 2 0 0 1-1-1.73V4a2 2 0 0 0-2-2z",
            "M9 12a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z",
        )
    }

    /** Lucide's history. */
    val History: ImageVector by lazy {
        outline(
            "History",
            "M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8",
            "M3 3v5h5",
            "M12 7v5l4 2",
        )
    }

    /** Lucide's layout-grid. */
    val Grid: ImageVector by lazy {
        outline(
            "Grid",
            "M4 3h5a1 1 0 0 1 1 1v5a1 1 0 0 1 -1 1h-5a1 1 0 0 1 -1 -1v-5a1 1 0 0 1 1 -1Z",
            "M15 3h5a1 1 0 0 1 1 1v5a1 1 0 0 1 -1 1h-5a1 1 0 0 1 -1 -1v-5a1 1 0 0 1 1 -1Z",
            "M15 14h5a1 1 0 0 1 1 1v5a1 1 0 0 1 -1 1h-5a1 1 0 0 1 -1 -1v-5a1 1 0 0 1 1 -1Z",
            "M4 14h5a1 1 0 0 1 1 1v5a1 1 0 0 1 -1 1h-5a1 1 0 0 1 -1 -1v-5a1 1 0 0 1 1 -1Z",
        )
    }

    /** Lucide's chevron-right. */
    val ChevronRight: ImageVector by lazy {
        outline(
            "ChevronRight",
            "m9 18 6-6-6-6",
        )
    }

    /** Lucide's chevron-left. */
    val ChevronLeft: ImageVector by lazy {
        outline(
            "ChevronLeft",
            "m15 18-6-6 6-6",
        )
    }

    /** Lucide's chevron-down. */
    val ChevronDown: ImageVector by lazy {
        outline(
            "ChevronDown",
            "m6 9 6 6 6-6",
        )
    }

    /** Lucide's chevron-up. */
    val ChevronUp: ImageVector by lazy {
        outline(
            "ChevronUp",
            "m18 15-6-6-6 6",
        )
    }

    /** Lucide's server. */
    val Server: ImageVector by lazy {
        outline(
            "Server",
            "M4 2h16a2 2 0 0 1 2 2v4a2 2 0 0 1 -2 2h-16a2 2 0 0 1 -2 -2v-4a2 2 0 0 1 2 -2Z",
            "M4 14h16a2 2 0 0 1 2 2v4a2 2 0 0 1 -2 2h-16a2 2 0 0 1 -2 -2v-4a2 2 0 0 1 2 -2Z",
            "M6 6L6.01 6",
            "M6 18L6.01 18",
        )
    }

    /** Lucide's circle-minus. */
    val RemoveCircle: ImageVector by lazy {
        outline(
            "RemoveCircle",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M8 12h8",
        )
    }

    /** Lucide's user. */
    val Person: ImageVector by lazy {
        outline(
            "Person",
            "M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2",
            "M8 7a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z",
        )
    }

    /** Lucide's music. */
    val Music: ImageVector by lazy {
        outline(
            "Music",
            "M9 18V5l12-2v13",
            "M3 18a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z",
            "M15 16a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z",
        )
    }

    /** Lucide's ellipsis. */
    val More: ImageVector by lazy {
        outline(
            "More",
            "M11 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M18 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M4 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
        )
    }

    /** Lucide's ellipsis-vertical. */
    val MoreVertical: ImageVector by lazy {
        outline(
            "MoreVertical",
            "M11 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M11 5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M11 19a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
        )
    }

    /** Lucide's lock. */
    val Lock: ImageVector by lazy {
        outline(
            "Lock",
            "M5 11h14a2 2 0 0 1 2 2v7a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-7a2 2 0 0 1 2 -2Z",
            "M7 11V7a5 5 0 0 1 10 0v4",
        )
    }

    /** Lucide's globe. */
    val Globe: ImageVector by lazy {
        outline(
            "Globe",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M12 2a14.5 14.5 0 0 0 0 20 14.5 14.5 0 0 0 0-20",
            "M2 12h20",
        )
    }

    /** Lucide's earth. */
    val Earth: ImageVector by lazy {
        outline(
            "Earth",
            "M21.54 15H17a2 2 0 0 0-2 2v4.54",
            "M7 3.34V5a3 3 0 0 0 3 3a2 2 0 0 1 2 2c0 1.1.9 2 2 2a2 2 0 0 0 2-2c0-1.1.9-2 2-2h3.17",
            "M11 21.95V18a2 2 0 0 0-2-2a2 2 0 0 1-2-2v-1a2 2 0 0 0-2-2H2.05",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
        )
    }

    /** Lucide's infinity. */
    val Infinity: ImageVector by lazy {
        outline(
            "Infinity",
            "M12 12c-2-2.67-4-4-6-4a4 4 0 1 0 0 8c2 0 4-1.33 6-4Zm0 0c2 2.67 4 4 6 4a4 4 0 0 0 0-8c-2 0-4 1.33-6 4Z",
        )
    }

    /** Lucide's volume-2. */
    val VolumeHigh: ImageVector by lazy {
        outline(
            "VolumeHigh",
            "M11 4.702a.705.705 0 0 0-1.203-.498L6.413 7.587A1.4 1.4 0 0 1 5.416 8H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.416a1.4 1.4 0 0 1 .997.413l3.383 3.384A.705.705 0 0 0 11 19.298z",
            "M16 9a5 5 0 0 1 0 6",
            "M19.364 18.364a9 9 0 0 0 0-12.728",
        )
    }

    /** Lucide's volume-1. */
    val VolumeLow: ImageVector by lazy {
        outline(
            "VolumeLow",
            "M11 4.702a.705.705 0 0 0-1.203-.498L6.413 7.587A1.4 1.4 0 0 1 5.416 8H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.416a1.4 1.4 0 0 1 .997.413l3.383 3.384A.705.705 0 0 0 11 19.298z",
            "M16 9a5 5 0 0 1 0 6",
        )
    }

    /** Lucide's volume. */
    val VolumeMute: ImageVector by lazy {
        outline(
            "VolumeMute",
            "M11 4.702a.705.705 0 0 0-1.203-.498L6.413 7.587A1.4 1.4 0 0 1 5.416 8H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.416a1.4 1.4 0 0 1 .997.413l3.383 3.384A.705.705 0 0 0 11 19.298z",
        )
    }

    /** Lucide's volume-x. */
    val VolumeOff: ImageVector by lazy {
        outline(
            "VolumeOff",
            "M11 4.702a.705.705 0 0 0-1.203-.498L6.413 7.587A1.4 1.4 0 0 1 5.416 8H3a1 1 0 0 0-1 1v6a1 1 0 0 0 1 1h2.416a1.4 1.4 0 0 1 .997.413l3.383 3.384A.705.705 0 0 0 11 19.298z",
            "M22 9L16 15",
            "M16 9L22 15",
        )
    }

    /** Lucide's list-plus. */
    val ListAdd: ImageVector by lazy {
        outline(
            "ListAdd",
            "M11 12H3",
            "M16 6H3",
            "M16 18H3",
            "M18 9v6",
            "M21 12h-6",
        )
    }

    /** Lucide's skip-back, filled. */
    val Previous: ImageVector by lazy {
        solid(
            "Previous",
            "M19 20L9 12L19 4L19 20Z",
            "M5 19L5 5",
        )
    }

    /** Lucide's skip-forward, filled. */
    val Next: ImageVector by lazy {
        solid(
            "Next",
            "M5 4L15 12L5 20L5 4Z",
            "M19 5L19 19",
        )
    }

    /** Lucide's repeat-1. */
    val RepeatOne: ImageVector by lazy {
        outline(
            "RepeatOne",
            "m17 2 4 4-4 4",
            "M3 11v-1a4 4 0 0 1 4-4h14",
            "m7 22-4-4 4-4",
            "M21 13v1a4 4 0 0 1-4 4H3",
            "M11 10h1v4",
        )
    }

    /** Lucide's repeat. */
    val Repeat: ImageVector by lazy {
        outline(
            "Repeat",
            "m17 2 4 4-4 4",
            "M3 11v-1a4 4 0 0 1 4-4h14",
            "m7 22-4-4 4-4",
            "M21 13v1a4 4 0 0 1-4 4H3",
        )
    }

    /** Lucide's minus. */
    val Minus: ImageVector by lazy {
        outline(
            "Minus",
            "M5 12h14",
        )
    }

    /** Lucide's radio. */
    val Radio: ImageVector by lazy {
        outline(
            "Radio",
            "M4.9 19.1C1 15.2 1 8.8 4.9 4.9",
            "M7.8 16.2c-2.3-2.3-2.3-6.1 0-8.5",
            "M10 12a2 2 0 1 0 4 0a2 2 0 1 0 -4 0Z",
            "M16.2 7.8c2.3 2.3 2.3 6.1 0 8.5",
            "M19.1 4.9C23 8.8 23 15.1 19.1 19",
        )
    }

    /** Lucide's user-plus. */
    val PersonAdd: ImageVector by lazy {
        outline(
            "PersonAdd",
            "M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2",
            "M5 7a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z",
            "M19 8L19 14",
            "M22 11L16 11",
        )
    }

    /** Lucide's user-minus. */
    val PersonRemove: ImageVector by lazy {
        outline(
            "PersonRemove",
            "M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2",
            "M5 7a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z",
            "M22 11L16 11",
        )
    }

    /** Lucide's library. */
    val Library: ImageVector by lazy {
        outline(
            "Library",
            "m16 6 4 14",
            "M12 6v14",
            "M8 8v12",
            "M4 4v16",
        )
    }

    /** Lucide's audio-lines. */
    val AudioLines: ImageVector by lazy {
        outline(
            "AudioLines",
            "M2 10v3",
            "M6 6v11",
            "M10 3v18",
            "M14 8v7",
            "M18 5v13",
            "M22 10v3",
        )
    }

    /** Lucide's pencil. */
    val Edit: ImageVector by lazy {
        outline(
            "Edit",
            "M21.174 6.812a1 1 0 0 0-3.986-3.987L3.842 16.174a2 2 0 0 0-.5.83l-1.321 4.352a.5.5 0 0 0 .623.622l4.353-1.32a2 2 0 0 0 .83-.497z",
            "m15 5 4 4",
        )
    }

    /** Lucide's trash-2. */
    val Delete: ImageVector by lazy {
        outline(
            "Delete",
            "M3 6h18",
            "M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6",
            "M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2",
            "M10 11L10 17",
            "M14 11L14 17",
        )
    }

    /** Lucide's copy. */
    val Copy: ImageVector by lazy {
        outline(
            "Copy",
            "M10 8h10a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2h-10a2 2 0 0 1 -2 -2v-10a2 2 0 0 1 2 -2Z",
            "M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2",
        )
    }

    /** Lucide's cloud-off. */
    val CloudOff: ImageVector by lazy {
        outline(
            "CloudOff",
            "m2 2 20 20",
            "M5.782 5.782A7 7 0 0 0 9 19h8.5a4.5 4.5 0 0 0 1.307-.193",
            "M21.532 16.5A4.5 4.5 0 0 0 17.5 10h-1.79A7.008 7.008 0 0 0 10 5.07",
        )
    }

    /** Lucide's arrow-up-right. */
    val ArrowUpRight: ImageVector by lazy {
        outline(
            "ArrowUpRight",
            "M7 7h10v10",
            "M7 17 17 7",
        )
    }

    /** Lucide's arrow-up-left. */
    val ArrowUpLeft: ImageVector by lazy {
        outline(
            "ArrowUpLeft",
            "M7 17V7h10",
            "M17 17 7 7",
        )
    }

    /** Lucide's disc-3. */
    val Album: ImageVector by lazy {
        outline(
            "Album",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M6 12c0-1.7.7-3.2 1.8-4.2",
            "M10 12a2 2 0 1 0 4 0a2 2 0 1 0 -4 0Z",
            "M18 12c0 1.7-.7 3.2-1.8 4.2",
        )
    }

    /** Lucide's house. */
    val Home: ImageVector by lazy {
        outline(
            "Home",
            "M15 21v-8a1 1 0 0 0-1-1h-4a1 1 0 0 0-1 1v8",
            "M3 10a2 2 0 0 1 .709-1.528l7-5.999a2 2 0 0 1 2.582 0l7 5.999A2 2 0 0 1 21 10v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z",
        )
    }

    /** Lucide's list. */
    val List: ImageVector by lazy {
        outline(
            "List",
            "M3 12h.01",
            "M3 18h.01",
            "M3 6h.01",
            "M8 12h13",
            "M8 18h13",
            "M8 6h13",
        )
    }

    /** Lucide's send-horizontal. */
    val Send: ImageVector by lazy {
        outline(
            "Send",
            "M3.714 3.048a.498.498 0 0 0-.683.627l2.843 7.627a2 2 0 0 1 0 1.396l-2.842 7.627a.498.498 0 0 0 .682.627l18-8.5a.5.5 0 0 0 0-.904z",
            "M6 12h16",
        )
    }

    /** Lucide's arrow-down-to-line. */
    val ToBottom: ImageVector by lazy {
        outline(
            "ToBottom",
            "M12 17V3",
            "m6 11 6 6 6-6",
            "M19 21H5",
        )
    }

    /** Lucide's tv. */
    val Tv: ImageVector by lazy {
        outline(
            "Tv",
            "M4 7h16a2 2 0 0 1 2 2v11a2 2 0 0 1 -2 2h-16a2 2 0 0 1 -2 -2v-11a2 2 0 0 1 2 -2Z",
            "M17 2L12 7L7 2",
        )
    }

    /** Lucide's languages. */
    val Translate: ImageVector by lazy {
        outline(
            "Translate",
            "m5 8 6 6",
            "m4 14 6-6 2-3",
            "M2 5h12",
            "M7 2h1",
            "m22 22-5-10-5 10",
            "M14 18h6",
        )
    }

    /** Lucide's thumbs-up. */
    val ThumbUp: ImageVector by lazy {
        outline(
            "ThumbUp",
            "M7 10v12",
            "M15 5.88 14 10h5.83a2 2 0 0 1 1.92 2.56l-2.33 8A2 2 0 0 1 17.5 22H4a2 2 0 0 1-2-2v-8a2 2 0 0 1 2-2h2.76a2 2 0 0 0 1.79-1.11L12 2a3.13 3.13 0 0 1 3 3.88Z",
        )
    }

    /** Lucide's download. */
    val Download: ImageVector by lazy {
        outline(
            "Download",
            "M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4",
            "M7 10L12 15L17 10",
            "M12 15L12 3",
        )
    }

    /** Lucide's smartphone. */
    val Phone: ImageVector by lazy {
        outline(
            "Phone",
            "M7 2h10a2 2 0 0 1 2 2v16a2 2 0 0 1 -2 2h-10a2 2 0 0 1 -2 -2v-16a2 2 0 0 1 2 -2Z",
            "M12 18h.01",
        )
    }

    /** Lucide's list-checks. */
    val SelectAll: ImageVector by lazy {
        outline(
            "SelectAll",
            "m3 17 2 2 4-4",
            "m3 7 2 2 4-4",
            "M13 6h8",
            "M13 12h8",
            "M13 18h8",
        )
    }

    /** Lucide's rotate-cw. */
    val Refresh: ImageVector by lazy {
        outline(
            "Refresh",
            "M21 12a9 9 0 1 1-9-9c2.52 0 4.93 1 6.74 2.74L21 8",
            "M21 3v5h-5",
        )
    }

    /** Lucide's palette. */
    val Palette: ImageVector by lazy {
        outline(
            "Palette",
            "M13 6.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
            "M17 10.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
            "M8 7.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
            "M6 12.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
            "M12 2C6.5 2 2 6.5 2 12s4.5 10 10 10c.926 0 1.648-.746 1.648-1.688 0-.437-.18-.835-.437-1.125-.29-.289-.438-.652-.438-1.125a1.64 1.64 0 0 1 1.668-1.668h1.996c3.051 0 5.555-2.503 5.555-5.554C21.965 6.012 17.461 2 12 2z",
        )
    }

    /** Lucide's maximize-2. */
    val Expand: ImageVector by lazy {
        outline(
            "Expand",
            "M15 3L21 3L21 9",
            "M9 21L3 21L3 15",
            "M21 3L14 10",
            "M3 21L10 14",
        )
    }

    /** Lucide's panel-left-open. */
    val SidebarOpen: ImageVector by lazy {
        outline(
            "SidebarOpen",
            "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2Z",
            "M9 3v18",
            "m14 9 3 3-3 3",
        )
    }

    /** Lucide's panel-left-close. */
    val SidebarClose: ImageVector by lazy {
        outline(
            "SidebarClose",
            "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2Z",
            "M9 3v18",
            "m16 15-3-3 3-3",
        )
    }

    /** Lucide's message-square-quote. */
    val Lyrics: ImageVector by lazy {
        outline(
            "Lyrics",
            "M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z",
            "M8 12a2 2 0 0 0 2-2V8H8",
            "M14 12a2 2 0 0 0 2-2V8h-2",
        )
    }

    /** Lucide's key-round. */
    val Key: ImageVector by lazy {
        outline(
            "Key",
            "M2.586 17.414A2 2 0 0 0 2 18.828V21a1 1 0 0 0 1 1h3a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h1a1 1 0 0 0 1-1v-1a1 1 0 0 1 1-1h.172a2 2 0 0 0 1.414-.586l.814-.814a6.5 6.5 0 1 0-4-4z",
            "M16 7.5a0.5 0.5 0 1 0 1 0a0.5 0.5 0 1 0 -1 0Z",
        )
    }

    /** Lucide's info. */
    val Info: ImageVector by lazy {
        outline(
            "Info",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M12 16v-4",
            "M12 8h.01",
        )
    }

    /** Lucide's headphones. */
    val Headphones: ImageVector by lazy {
        outline(
            "Headphones",
            "M3 14h3a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-7a9 9 0 0 1 18 0v7a2 2 0 0 1-2 2h-1a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2h3",
        )
    }

    /** Lucide's rewind, filled. */
    val Rewind: ImageVector by lazy {
        solid(
            "Rewind",
            "M11 19L2 12L11 5L11 19Z",
            "M22 19L13 12L22 5L22 19Z",
        )
    }

    /** Lucide's fast-forward, filled. */
    val FastForward: ImageVector by lazy {
        solid(
            "FastForward",
            "M13 19L22 12L13 5L13 19Z",
            "M2 19L11 12L2 5L2 19Z",
        )
    }

    /** Lucide's puzzle. */
    val Puzzle: ImageVector by lazy {
        outline(
            "Puzzle",
            "M15.39 4.39a1 1 0 0 0 1.68-.474 2.5 2.5 0 1 1 3.014 3.015 1 1 0 0 0-.474 1.68l1.683 1.682a2.414 2.414 0 0 1 0 3.414L19.61 15.39a1 1 0 0 1-1.68-.474 2.5 2.5 0 1 0-3.014 3.015 1 1 0 0 1 .474 1.68l-1.683 1.682a2.414 2.414 0 0 1-3.414 0L8.61 19.61a1 1 0 0 0-1.68.474 2.5 2.5 0 1 1-3.014-3.015 1 1 0 0 0 .474-1.68l-1.683-1.682a2.414 2.414 0 0 1 0-3.414L4.39 8.61a1 1 0 0 1 1.68.474 2.5 2.5 0 1 0 3.014-3.015 1 1 0 0 1-.474-1.68l1.683-1.682a2.414 2.414 0 0 1 3.414 0z",
        )
    }

    /** Lucide's sliders-vertical. */
    val Sliders: ImageVector by lazy {
        outline(
            "Sliders",
            "M4 21L4 14",
            "M4 10L4 3",
            "M12 21L12 12",
            "M12 8L12 3",
            "M20 21L20 16",
            "M20 12L20 3",
            "M2 14L6 14",
            "M10 8L14 8",
            "M18 16L22 16",
        )
    }

    /** Lucide's grip-vertical. */
    val GripVertical: ImageVector by lazy {
        outline(
            "GripVertical",
            "M8 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M8 5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M8 19a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M14 12a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M14 5a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M14 19a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
        )
    }

    /** Lucide's grip-horizontal. */
    val GripHorizontal: ImageVector by lazy {
        outline(
            "GripHorizontal",
            "M11 9a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M18 9a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M4 9a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M11 15a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M18 15a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
            "M4 15a1 1 0 1 0 2 0a1 1 0 1 0 -2 0Z",
        )
    }

    /** Lucide's square-x. */
    val Deselect: ImageVector by lazy {
        outline(
            "Deselect",
            "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1 -2 2h-14a2 2 0 0 1 -2 -2v-14a2 2 0 0 1 2 -2Z",
            "m15 9-6 6",
            "m9 9 6 6",
        )
    }

    /** Lucide's clipboard-paste. */
    val Paste: ImageVector by lazy {
        outline(
            "Paste",
            "M15 2H9a1 1 0 0 0-1 1v2c0 .6.4 1 1 1h6c.6 0 1-.4 1-1V3c0-.6-.4-1-1-1Z",
            "M8 4H6a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2M16 4h2a2 2 0 0 1 2 2v2M11 14h10",
            "m17 10 4 4-4 4",
        )
    }

    /** Lucide's message-square-off. */
    val CommentsOff: ImageVector by lazy {
        outline(
            "CommentsOff",
            "M21 15V5a2 2 0 0 0-2-2H9",
            "m2 2 20 20",
            "M3.6 3.6c-.4.3-.6.8-.6 1.4v16l4-4h10",
        )
    }

    /** Lucide's code. */
    val Code: ImageVector by lazy {
        outline(
            "Code",
            "M16 18L22 12L16 6",
            "M8 6L2 12L8 18",
        )
    }

    /** Lucide's cloud-upload. */
    val Upload: ImageVector by lazy {
        outline(
            "Upload",
            "M12 13v8",
            "M4 14.899A7 7 0 1 1 15.71 8h1.79a4.5 4.5 0 0 1 2.5 8.242",
            "m8 17 4-4 4 4",
        )
    }

    /** Lucide's wrench. */
    val Wrench: ImageVector by lazy {
        outline(
            "Wrench",
            "M14.7 6.3a1 1 0 0 0 0 1.4l1.6 1.6a1 1 0 0 0 1.4 0l3.77-3.77a6 6 0 0 1-7.94 7.94l-6.91 6.91a2.12 2.12 0 0 1-3-3l6.91-6.91a6 6 0 0 1 7.94-7.94l-3.76 3.76z",
        )
    }

    /** Lucide's moon. */
    val Moon: ImageVector by lazy {
        outline(
            "Moon",
            "M12 3a6 6 0 0 0 9 9 9 9 0 1 1-9-9Z",
        )
    }

    /** Lucide's chart-column. */
    val Chart: ImageVector by lazy {
        outline(
            "Chart",
            "M3 3v16a2 2 0 0 0 2 2h16",
            "M18 17V9",
            "M13 17V5",
            "M8 17v-3",
        )
    }

    /** Lucide's arrow-up. */
    val ArrowUp: ImageVector by lazy {
        outline(
            "ArrowUp",
            "m5 12 7-7 7 7",
            "M12 19V5",
        )
    }

    /** Lucide's arrow-down. */
    val ArrowDown: ImageVector by lazy {
        outline(
            "ArrowDown",
            "M12 5v14",
            "m19 12-7 7-7-7",
        )
    }

    /** Lucide's arrow-left. */
    val ArrowLeft: ImageVector by lazy {
        outline(
            "ArrowLeft",
            "m12 19-7-7 7-7",
            "M19 12H5",
        )
    }

    /** Lucide's arrow-right. */
    val ArrowRight: ImageVector by lazy {
        outline(
            "ArrowRight",
            "M5 12h14",
            "m12 5 7 7-7 7",
        )
    }

    /** Lucide's circle-user-round. */
    val Account: ImageVector by lazy {
        outline(
            "Account",
            "M18 20a6 6 0 0 0-12 0",
            "M8 10a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
        )
    }

    /** Lucide's user-cog. */
    val AccountSettings: ImageVector by lazy {
        outline(
            "AccountSettings",
            "M15 15a3 3 0 1 0 6 0a3 3 0 1 0 -6 0Z",
            "M5 7a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z",
            "M10 15H6a4 4 0 0 0-4 4v2",
            "m21.7 16.4-.9-.3",
            "m15.2 13.9-.9-.3",
            "m16.6 18.7.3-.9",
            "m19.1 12.2.3-.9",
            "m19.6 18.7-.4-1",
            "m16.8 12.3-.4-1",
            "m14.3 16.6 1-.4",
            "m20.7 13.8 1-.4",
        )
    }

    /** Lucide's compass. */
    val Compass: ImageVector by lazy {
        outline(
            "Compass",
            "m16.24 7.76-1.804 5.411a2 2 0 0 1-1.265 1.265L7.76 16.24l1.804-5.411a2 2 0 0 1 1.265-1.265z",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
        )
    }

    /** Lucide's log-out. */
    val SignOut: ImageVector by lazy {
        outline(
            "SignOut",
            "M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4",
            "M16 17L21 12L16 7",
            "M21 12L9 12",
        )
    }

    /** Lucide's log-in. */
    val SignIn: ImageVector by lazy {
        outline(
            "SignIn",
            "M15 3h4a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2h-4",
            "M10 17L15 12L10 7",
            "M15 12L3 12",
        )
    }

    /** Lucide's message-square-text. */
    val Comments: ImageVector by lazy {
        outline(
            "Comments",
            "M21 15a2 2 0 0 1-2 2H7l-4 4V5a2 2 0 0 1 2-2h14a2 2 0 0 1 2 2z",
            "M13 8H7",
            "M17 12H7",
        )
    }

    /** Lucide's mic-vocal. */
    val Mic: ImageVector by lazy {
        outline(
            "Mic",
            "m11 7.601-5.994 8.19a1 1 0 0 0 .1 1.298l.817.818a1 1 0 0 0 1.314.087L15.09 12",
            "M16.5 21.174C15.5 20.5 14.372 20 13 20c-2.058 0-3.928 2.356-6 2-2.072-.356-2.775-3.369-1.5-4.5",
            "M11 7a5 5 0 1 0 10 0a5 5 0 1 0 -10 0Z",
        )
    }

    /** Lucide's circle-alert. */
    val Alert: ImageVector by lazy {
        outline(
            "Alert",
            "M2 12a10 10 0 1 0 20 0a10 10 0 1 0 -20 0Z",
            "M12 8L12 12",
            "M12 16L12.01 16",
        )
    }

    /** Lucide's external-link. */
    val External: ImageVector by lazy {
        outline(
            "External",
            "M15 3h6v6",
            "M10 14 21 3",
            "M18 13v6a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6",
        )
    }

    /** Lucide's sun. */
    val Sun: ImageVector by lazy {
        outline(
            "Sun",
            "M8 12a4 4 0 1 0 8 0a4 4 0 1 0 -8 0Z",
            "M12 2v2",
            "M12 20v2",
            "m4.93 4.93 1.41 1.41",
            "m17.66 17.66 1.41 1.41",
            "M2 12h2",
            "M20 12h2",
            "m6.34 17.66-1.41 1.41",
            "m19.07 4.93-1.41 1.41",
        )
    }

    /** Lucide's monitor. */
    val Monitor: ImageVector by lazy {
        outline(
            "Monitor",
            "M4 3h16a2 2 0 0 1 2 2v10a2 2 0 0 1 -2 2h-16a2 2 0 0 1 -2 -2v-10a2 2 0 0 1 2 -2Z",
            "M8 21L16 21",
            "M12 17L12 21",
        )
    }

    /** Lucide's pin: the mini player kept above other windows. */
    val Pin: ImageVector by lazy {
        outline(
            "Pin",
            "M12 17v5",
            "M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z",
        )
    }

    /** Lucide's pin, filled: kept on top. */
    val PinFilled: ImageVector by lazy {
        solid(
            "PinFilled",
            "M12 17v5",
            "M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z",
        )
    }

    /** Lucide's picture-in-picture-2 (its rect written as a path): the mini player. */
    val PictureInPicture: ImageVector by lazy {
        outline(
            "PictureInPicture",
            "M21 9V6a2 2 0 0 0-2-2H4a2 2 0 0 0-2 2v10c0 1.1.9 2 2 2h4",
            "M14 13h6a2 2 0 0 1 2 2v3a2 2 0 0 1-2 2h-6a2 2 0 0 1-2-2v-3a2 2 0 0 1 2-2z",
        )
    }

    /** Lucide's shrink: back to the small strip. */
    val Shrink: ImageVector by lazy {
        outline(
            "Shrink",
            "m15 15 6 6m-6-6v4.8m0-4.8h4.8",
            "M9 19.8V15m0 0H4.2M9 15l-6 6",
            "M15 4.2V9m0 0h4.8M15 9l6-6",
            "M9 4.2V9m0 0H4.2M9 9 3 3",
        )
    }
}
