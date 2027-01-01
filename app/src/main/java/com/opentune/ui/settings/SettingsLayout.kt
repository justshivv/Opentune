package com.opentune.ui.settings

import com.opentune.ui.theme.AppIcons

/** A page of settings, reached from the list on the main Settings page. */
internal class SettingsCategory(
    val key: String,
    val title: String,
    val summary: String,
    val iconRes: Int,
    /** Subsections, each a heading and the titles of the settings under it, in order. */
    val groups: List<Pair<String, List<String>>>,
    /** Still being worked on: its row wears the general Beta tag. */
    val beta: Boolean = false,
)

/**
 * Subsections that show only their first few settings until "See more" is
 * tapped, by heading. Search always shows every match.
 */
internal val FOLDED_GROUPS = mapOf(
    "Spotify & Discord" to 1,
    "More services" to 1,
    "Seek bar" to 2,
    "Pages" to 3,
    "Music videos" to 3,
    "On the player" to 3,
)

/** Subsections drawn as a card with no heading over it: the page's title already says what it is. */
/** Folded groups whose last rows stay visible under the fold: Discord under Spotify's settings. */
internal val FOLDED_TAIL = mapOf(
    "Spotify & Discord" to 3,
)

internal val UNLABELLED_GROUPS = setOf("YouTube Music", "Updates", "Discord card", "Equalizer", "Audio effects", "3D room", "Audio quality", "Transition", "Output")

/** Subsections whose settings sit side by side in one row instead of stacked: the two developers. */
internal val SIDE_BY_SIDE_GROUPS = setOf("Developers")

/** Settings shown as a row on the main Settings page instead of on their category's page; search still finds them. */
internal val MAIN_PAGE_ONLY = emptySet<String>()

/** A short line under a subsection's card, saying what it's for. */
internal val GROUP_NOTES = mapOf(
    "YouTube Music" to "A Google account can have Personal and Brand profiles. Each has its own library, likes and history.",
    "Connected services" to "Each one is optional. Spotify brings over your playlists; songs still play through NepTune's own sources.",
    "Output" to "Bit-perfect sends the file to a USB DAC untouched, past Android's mixer. Everything else plays through Android's output as usual.",
)

/**
 * Where every setting lives. Each page is named for what someone opening it is looking for,
 * and each setting is on the page they'd try first: everything about a service with that
 * service, every kind of quality with sound, everything about listening history together,
 * whatever moves in the cover's place on one page and whatever makes the app lighter on another,
 * Home and Library's own options with Home and Library. A setting not named here lands under
 * "More" on its section's page, so a new one is never lost, but every setting today has its place
 * (SettingsLayoutTest checks it).
 */
internal val SETTINGS_CATEGORIES = listOf(
    // Reached from the Discord row, not from the main list.
    SettingsCategory(
        "discordcard", "Discord card", "Design how your listening card reads", AppIcons.Animation,
        listOf("Discord card" to listOf("Card preview", "Design your card")),
    ),
    // Reached from the Amazon Music import instructions, not from the main
    // list. A page of its own rather than settings rows, so it claims none:
    // the songs waiting to be matched are its content.
    SettingsCategory(
        "amazonmatches", "Songs not found", "Songs an Amazon Music import couldn't find, matched by hand", AppIcons.MusicOff,
        emptyList(),
    ),
    SettingsCategory(
        "account", "Account & integrations", "YouTube Music, Spotify, Telegram, scrobbling, Discord and your other devices", AppIcons.Person,
        listOf(
            "YouTube Music" to listOf("YouTube Music account", "Listen as", "Add another account", "Sign out"),
            "Spotify & Discord" to listOf("Spotify account", "Save likes to Spotify", "Spotify mixes on Home", "Show on Discord", "Show listening card", "Discord card"),
            "More services" to listOf("Last.fm scrobbling", "ListenBrainz", "Music server", "Music Assistant", "Telegram"),
            "Import data" to listOf("Amazon Music"),
            "Other devices" to listOf("Your devices", "Link a device"),
            "Links" to listOf("Open YouTube Music links"),
        ),
    ),
    // Audio Lab: the one home for everything that shapes the sound —
    // equalizer, effects, quality, transitions and output. No audio
    // setting lives anywhere else.
    SettingsCategory(
        "audio", "Audio Lab", "Equalizer, effects, quality, transitions and bit-perfect output", AppIcons.GraphicEq,
        listOf(
        ),
    ),
    // Audio Lab section page, opened from Audio Lab's Equalizer row.
    SettingsCategory(
        "audio-equalizer", "Equalizer", "Fifteen bands, tone and balance, and the phone’s own effects", AppIcons.Equalizer,
        listOf(
            "Equalizer" to listOf("Equalizer", "System audio effects"),
        ),
    ),
    // Audio Lab section page, opened from Audio Lab's Audio effects row.
    SettingsCategory(
        "audio-effects", "Audio effects", "Remix, clarity and spatial sound", AppIcons.AutoAwesome,
        listOf(
            "Audio effects" to listOf(
                "Remix", "Clarity", "Spatial audio", "System spatial audio",
                "Loudness normalization", "Volume level", "Normalize on the phone speaker",
                "Crossfeed", "Stem room", "Studio rack",
                "Gate", "Compressor", "Transient", "Saturation", "Filter",
                "Chorus", "Delay", "Stereo", "Mono",
                "Mixer", "Mid/side lanes",
                "ReplayGain & preamp", "Prevent clipping",
                "Effects performance", "CPU watchdog",
            ),
        ),
        beta = true,
    ),
    // The 3D room's own page, opened from its gallery card in Audio
    // effects. Its one claimed row is the switch the page itself owns.
    SettingsCategory(
        "audio-room", "3D room", "The music stands in a room, placed by hand", AppIcons.SurroundSound,
        listOf(
            "3D room" to listOf("3D room"),
        ),
    ),
    // Audio Lab section page, opened from Audio Lab's Audio quality row.
    SettingsCategory(
        "audio-quality", "Audio quality", "Streaming quality, lossless and sources", AppIcons.HighQuality,
        listOf(
            "Audio quality" to listOf(
                "On Wi-Fi", "On mobile data", "Add-on quality", "Upgrade quality while playing",
                "Lossless streaming", "Dolby Atmos", "Audio sources", "Unmetered networks only",
                "Not on the phone's speaker",
            ),
        ),
    ),
    // Audio sources' own page, opened from the Audio sources row on the
    // Audio quality page. A page of its own rather than settings rows, so
    // it claims none: the sources in their order are its content, and the
    // row that opens it stays claimed on Audio quality, where search
    // finds it.
    SettingsCategory(
        "audio-sources", "Audio sources", "Lossless sources in the order they're tried", AppIcons.Extension,
        emptyList(),
    ),
    // Audio Lab section page, opened from Audio Lab's Transition row.
    SettingsCategory(
        "audio-transition", "Transition", "How one song becomes the next", AppIcons.Animation,
        listOf(
            "Transition" to listOf(
                "Automix", "Automix performance", "Automix length", "Tempo match", "Always mix",
                "Crossfade", "Keep albums gapless",
                "Fade on pause and skip", "Fade length", "Skip silence",
            ),
        ),
    ),
    // Audio Lab section page, opened from Audio Lab's Output row.
    SettingsCategory(
        "audio-output", "Output", "Bit-perfect output, USB DAC and DSD", AppIcons.Usb,
        listOf(
            "Output" to listOf("Bit-perfect output", "Output precision", "Prefer USB DAC", "DSD over PCM (DoP)"),
        ),
    ),
    SettingsCategory(
        "playback", "Playback", "Loading ahead, autoplay, headphones and background", AppIcons.PlayCircle,
        listOf(
            "Loading ahead" to listOf("Data saver", "Preload upcoming songs", "Preload more songs", "Songs to preload", "Preload whole lossless songs", "Boost preloading on Wi-Fi"),
            "Autoplay and suggestions" to listOf("Autoplay", "Recommendations", "Smart shuffle", "Don't repeat songs in current session"),
            "Headphones and background" to listOf("Resume when headphones connect", "Resume after other apps", "Pause at zero volume", "Background playback", "Media notification buttons", "Stop music on close from recents"),
            "What's this song?" to listOf("Listen over other apps"),
        ),
    ),
    SettingsCategory(
        "lyrics", "Lyrics", "Sync, animation, size and sources", AppIcons.Lyrics,
        listOf(
            "Display" to listOf("Synced lyrics", "Lyrics text size", "Lyrics alignment"),
            "Effects" to listOf("Lyrics animation", "Glow on the sung line", "Blur unfocused lyrics"),
            "Lyrics page" to listOf("Lyrics take the screen", "Keep the screen on for lyrics", "Hide the navigation bar on the lyrics page", "Hide the status bar on the lyrics page"),
            "On the player" to listOf("Lyrics preview", "Lyric preview while seeking"),
            "Outside the app" to listOf("Lyrics on widgets", "Floating lyrics"),
            "Sources" to listOf("Lyrics sources"),
        ),
    ),
    // Everything that moves where the cover is: a song's video, Spotify's Canvas and animated covers.
    SettingsCategory(
        "video", "Video and Canvas", "Music videos, Spotify Canvas and animated covers", AppIcons.Tv,
        listOf(
            "Music videos" to listOf("Video mode", "Songs, not music videos", "Video quality on Wi-Fi", "Video quality on mobile data", "Grow video while playing", "Video takes the screen", "Lyrics line stays", "SponsorBlock", "SponsorBlock categories"),
            "Spotify Canvas" to listOf("Spotify Canvas", "Behind the title and controls", "Canvas takes the screen", "Canvas lyrics line stays"),
            "Animated covers" to listOf("Animated covers", "Animated covers on Wi-Fi only", "Moving cover art", "Moving covers on Home"),
        ),
    ),
    SettingsCategory(
        "look", "Appearance", "Theme, colour, page layout, glass, language and icon", AppIcons.Palette,
        listOf(
            "Theme" to listOf("Theme", "Material look", "Pure black", "Fonts & readability"),
            "Colour" to listOf("Color from artwork", "Material You", "Accent color", "Palette style", "Mini player takes the cover's colour"),
            "Pages" to listOf(
                "Page layout", "Page buttons", "Full-screen playlist covers", "Playlist page background", "Liked Music cover",
                "Artist pages take the photo's colour", "Artist page shade", "Artist signatures", "Choice menus",
            ),
            "Glass" to listOf("Glass style", "Frosted top edge", "Solid system bars", "Sheet style"),
            "Large screens" to listOf("Wide-screen layout", "Player beside the page"),
            "Language and icon" to listOf("App language", "App icon", "Icon follows the season"),
        ),
    ),
    SettingsCategory(
        "player", "Player", "Layout, background, cover art, seek bar and what it shows", AppIcons.Album,
        listOf(
            "Layout" to listOf("Player layout", "Player background", "Player buttons"),
            "Cover art" to listOf("Full-screen cover art", "Match background to cover", "Cover corners", "Glow under the cover", "Song change", "Album covers"),
            "Seek bar" to listOf("Wavy seek bar", "Seek bar waveform", "Seek bar thickness", "Seek bar handle", "Seek bar colour", "Seek bar time", "Song part marks"),
            "On the player" to listOf("Audio quality label", "Audio details page", "Comments button", "Skip to chorus", "Like button colour", "Double-tap to skip 10 seconds", "Show stats for nerds"),
            "Hide from the player" to listOf("Hide volume bar", "Hide device volume bar", "Hide song status", "Hide output device"),
        ),
    ),
    SettingsCategory(
        "motion", "Motion and feel", "Dock, page animations, haptics and tips", AppIcons.Animation,
        listOf(
            "Dock" to listOf("Dock animation", "Dock lens", "Dock slides away", "Hide dock labels"),
            "Pages and player" to listOf("Opening animation", "Opening season", "Page transitions", "Liquid song start"),
            "Winter and Christmas" to listOf("Snow in winter", "Santa at Christmas"),
            "Feel" to listOf("Haptic feedback", "Show tips", "Show tips again"),
        ),
    ),
    // For a phone that lags, warms up or runs down: what to try, in one place.
    SettingsCategory(
        "performance", "Performance and battery", "Performance profile, Lite mode, fewer animations and lighter glass", AppIcons.Speed,
        listOf(
            "Performance" to listOf("Performance profile", "High performance mode", "Lite mode"),
            "Smoothness" to listOf("Reduce animation", "Lite three-dot menu", "Lighter Liquid Glass", "Reduce dynamic blur"),
        ),
    ),
    SettingsCategory(
        "library", "Home and Library", "Tabs, Home, Library, new releases and what's hidden", AppIcons.LibraryMusic,
        listOf(
            "Home and tabs" to listOf("Speed dial", "Streaks on Home", "Daylist on Home", "Podcasts", "Radio tab"),
            "Library" to listOf("Playlists in Library", "Import a playlist", "Swipe songs to queue them"),
            "New releases" to listOf("New-release alerts", "Followed artists"),
            "What's hidden" to listOf("Hide explicit content", "Machine-made songs", "Hidden songs and artists"),
        ),
    ),
    SettingsCategory(
        "data", "Downloads and storage", "Download quality, offline songs, music on this phone, space used and backups", AppIcons.Storage,
        listOf(
            "Downloads" to listOf(
                "Downloaded songs", "Download on like", "Download quality", "Download on Wi-Fi only", "Stream downloaded songs",
                "Prefer the download when it's as good", "Export compatible downloads",
            ),
            "Smart downloads" to listOf("Smart downloads", "Keep today's mixes offline", "Smart download limit", "Smart download battery"),
            "Music on this phone" to listOf("Local music folder", "Filter non-music audio"),
            "Space used" to listOf("Song cache limit", "Clear song cache", "Cache playlists", "Clear playlist cache", "Clear image cache", "Delete downloaded updates"),
            "Backup" to listOf("Export data", "Import data"),
        ),
    ),
    SettingsCategory(
        "history", "Listening history", "Replay, Wrapped, syncing and clearing what you've played", AppIcons.History,
        listOf(
            "Your year" to listOf("Replay", "Wrapped"),
            "Syncing" to listOf("Sync listening history", "Pause account sync", "Listens from YouTube Music"),
            "Clear" to listOf("Clear listening history"),
        ),
    ),
    SettingsCategory(
        "updates", "Updates", "What's new and checking for new versions", AppIcons.Update,
        listOf(
            "Updates" to listOf("What's new", "Check for updates", "Check for updates automatically", "Get beta versions"),
        ),
    ),
    SettingsCategory(
        "about", "About", "Source code, community, help and privacy", AppIcons.Info,
        listOf(
            "Developers" to listOf("justshivv", "aerluc"),
            "Community" to listOf("NepTune community", "Contributors", "Source code", "Star on GitHub", "Support NepTune"),
            "Help" to listOf("Show the welcome again", "Export diagnostics"),
            "Privacy" to listOf("Count this phone in usage numbers"),
        ),
    ),
)

/** How the main Settings page groups its pages: what's yours, how it sounds, how it looks, the app. */
/**
 * Pages that live inside another page rather than on the main list: page to
 * the page that opens it. Back from a nested page returns to its parent, and
 * search names a nested setting by its parent page and its group.
 */
internal val NESTED_PAGES = mapOf("discordcard" to "account", "amazonmatches" to "account", "audio-equalizer" to "audio", "audio-effects" to "audio", "audio-quality" to "audio", "audio-sources" to "audio-quality", "audio-transition" to "audio", "audio-output" to "audio", "audio-room" to "audio-effects")

/**
 * A page whose sections are pages of their own: parent page to its section
 * pages, in order. The parent shows one row per section page and nothing
 * else of theirs; each section's settings live on its own page, claimed
 * there exactly once. A section page is an ordinary category, so search,
 * folds and notes work on it unchanged.
 */
internal val PAGE_CHILDREN = mapOf(
    "audio" to listOf("audio-equalizer", "audio-effects", "audio-quality", "audio-transition", "audio-output"),
)

internal val SETTINGS_HOME = listOf(
    "You" to listOf("account", "history"),
    "Listening" to listOf("audio", "playback", "lyrics", "video"),
    "Look and feel" to listOf("look", "player", "motion"),
    "Your music" to listOf("library", "data"),
    "App" to listOf("performance", "updates", "about"),
)

/** For a setting no category names: the page its old section belongs on. */
internal val SECTION_HOME = mapOf(
    "Account" to "account",
    "Audio quality" to "audio",
    "Playback" to "playback",
    "Appearance" to "look",
    "Lyrics" to "lyrics",
    "New releases" to "library",
    "Content" to "library",
    "Downloads" to "data",
    "Local music" to "data",
    "Storage" to "data",
    "Your data" to "data",
    "Your music server" to "account",
    "Music Assistant" to "account",
    "Telegram" to "account",
    "Last.fm (optional)" to "account",
    "Discord" to "account",
    "ListenBrainz (optional)" to "account",
    "Import" to "library",
    "Import data" to "account",
    "Miscellaneous" to "player",
    "Advanced" to "about",
)
