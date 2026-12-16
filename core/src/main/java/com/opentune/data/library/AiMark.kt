package com.opentune.data.library

/**
 * YouTube's own disclosure, read from the watch response: the structured
 * description carries a "how this was made" section whose learn-more link
 * points at the AI disclosure help page. Language-independent, so it holds
 * in every locale. Auto-dubbed videos wear the same section with a
 * different link, and never count.
 */
object AiMark {
    private const val DISCLOSURE_LINK = "youtube/answer/15447836"

    fun inWatchResponse(json: String): Boolean =
        "howThisWasMadeSectionViewModel" in json && DISCLOSURE_LINK in json
}
