package com.opentune.data.discord

/**
 * How the listener's Discord card reads, in their own words.
 *
 * Three lines carry templates with {title}, {artist}, {album}, {quality}
 * and {app} tokens; switches decide what else the card carries. One thing
 * is never a choice: the app's mark stays badged on the cover's corner,
 * so there is deliberately no switch for it here.
 */
data class DiscordCard(
    val heading: String = "{app} · {title}",
    val details: String = "{title}",
    val state: String = "{artist} · {quality}",
    val showQuality: Boolean = true,
    val showAlbum: Boolean = true,
    val showButtons: Boolean = true,
    val showProgress: Boolean = true,
    val pausedText: String = "Paused",
) {
    /** One template filled from the song, empty tokens and their separators tidied away. */
    fun fill(template: String, now: DiscordRpc.NowPlaying): String {
        var out = template
            .replace("{title}", now.title)
            .replace("{artist}", now.artist.ifBlank { "Unknown artist" })
            .replace("{album}", if (showAlbum) now.album.orEmpty() else "")
            .replace("{quality}", if (showQuality) now.quality.orEmpty() else "")
            .replace("{app}", "NepTune")
        // A token that came up empty leaves its separator behind; sweep it.
        out = out.replace(Regex("\\s*·\\s*·\\s*"), " · ")
            .replace(Regex("^\\s*·\\s*"), "")
            .replace(Regex("\\s*·\\s*$"), "")
            .replace(Regex("\\s{2,}"), " ")
        return out.trim()
    }

    companion object {
        val DEFAULT = DiscordCard()
    }
}
