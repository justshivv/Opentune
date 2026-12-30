package com.opentune.data.innertube

import com.opentune.data.model.Account
import com.opentune.data.model.AccountChannel
import com.opentune.data.model.ArtistPage
import com.opentune.data.model.BrowseItem
import com.opentune.data.model.BrowseType
import com.opentune.data.model.HomeShelf
import com.opentune.data.model.LibraryState
import com.opentune.data.model.LikeStatus
import com.opentune.data.model.MoodGenre
import com.opentune.data.model.MoodGenreSection
import com.opentune.data.model.PlaylistPrivacy
import com.opentune.data.model.SearchResult
import com.opentune.data.model.ShelfItem
import com.opentune.data.model.Song
import com.opentune.data.model.SongMenu
import com.opentune.data.model.SubscriptionState
import com.opentune.data.model.UserPlaylist
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

/**
 * Innertube responses are deeply nested and their shape drifts between
 * layouts (single-column vs two-column browse, shelf vs carousel). Rather
 * than hard-coding every path, structured parsing is used where the layout
 * is stable (search, home) and a recursive scan where it is not (playlists,
 * library) — see [collectSongsDeep].
 */
object InnertubeParser {

    // ---- Search -------------------------------------------------------------

    fun parseSearchSongs(response: JsonObject): List<Song> =
        parseSearch(response).filterIsInstance<SearchResult.Track>().map { it.song }

    /**
     * One page of search rows, plus the token for the next page if YouTube offers one. Of the mixed
     * page: [cards], how many of the first rows are its top result; [videos], the music videos it
     * has, which [rows] leaves out; [topVideo], its top result when that is one of them; and
     * [uploads], the ids of songs an artist put up that YouTube Music files as episodes.
     * What becomes of those is for [com.opentune.data.MixedSearch] to say.
     */
    data class SearchPage(
        val rows: List<SearchResult>, val continuation: String?,
        val cards: Int = 0, val videos: List<Song> = emptyList(), val topVideo: Song? = null,
        val uploads: Set<String> = emptySet(),
    )

    /**
     * Search results are heterogeneous: songs carry a videoId, while albums,
     * artists and playlists carry a browseId plus a page type. Both arrive as
     * `musicResponsiveListItemRenderer`, so each row is classified on the way out.
     */
    fun parseSearch(response: JsonObject): List<SearchResult> = parseSearchPage(response).rows

    fun parseSearchPage(response: JsonObject, includeVideos: Boolean = false): SearchPage {
        // The "All" tab spreads results across several shelf types (card shelf
        // for the top result, then one shelf per category). Its promoted top
        // result lives on the card itself, not in a responsive row, so read it
        // first before walking the ordinary result rows.
        val uploads = HashSet<String>()
        val topResults: List<SearchResult> = if (includeVideos) emptyList() else {
            collectRenderers(response, "musicCardShelfRenderer")
                .mapNotNull { card ->
                    parseEpisodeCard(card)?.let { e -> uploadedSong(e, card.o("subtitle"))?.let { uploads += it.videoId; SearchResult.TopTrack(it) } ?: e }
                        ?: parseCardShelfSong(card)?.let(SearchResult::TopTrack)
                        ?: parseCardShelfBrowse(card)?.let(SearchResult::Browse)
                }
        }
        val rows = collectRenderers(response, "musicResponsiveListItemRenderer")

        // The rows tucked inside an artist's promoted card, paired with the
        // credit that card bills them to — see [cardShelfCredit]. Matched by
        // identity below, because these are the same renderer objects the walk
        // above already found; a card row is just a row that also sits here.
        val cardCredits: List<Pair<JsonObject, Credits>> = if (includeVideos) emptyList() else {
            collectRenderers(response, "musicCardShelfRenderer").flatMap { card ->
                val credit = cardShelfCredit(card) ?: return@flatMap emptyList()
                collectRenderers(card, "musicResponsiveListItemRenderer").map { it to credit }
            }
        }

        val seen = HashSet<String>()
        val videos = mutableListOf<Song>()
        val episodes = mutableListOf<SearchResult.Episode>()
        var topVideo: Song? = null
        var cards = 0
        val parsed = buildList {
            topResults.forEach { result ->
                when (result) {
                    is SearchResult.TopTrack -> {
                        // Songs only here; a music video is told apart, in [SearchPage.videos].
                        if (seen.add("v:${result.song.videoId}")) {
                            if (!result.song.isVideo) add(result)
                            else { videos += result.song; if (topVideo == null) topVideo = result.song }
                        }
                    }
                    is SearchResult.Browse -> {
                        if (seen.add("b:${result.item.browseId}")) add(result)
                    }
                    is SearchResult.Episode -> if (seen.add("v:${result.song.videoId}")) episodes += result
                    is SearchResult.Track -> Unit
                }
            }
            cards = size
            rows.forEach { renderer ->
                val episode = parseEpisodeRow(renderer)
                if (episode != null) {
                    if (!includeVideos && seen.add("v:${episode.song.videoId}")) {
                        val song = uploadedSong(episode, renderer.a("flexColumns")?.getOrNull(1).o("musicResponsiveListItemFlexColumnRenderer").o("text"))
                        if (song != null) { uploads += song.videoId; add(SearchResult.Track(song)) } else episodes += episode
                    }
                    return@forEach
                }
                // Browse rows are tested first: an album row also carries a
                // "play album" videoId in its overlay, so checking for a track
                // first would misread every album as a single song.
                val browse = parseBrowseItem(renderer)
                if (browse != null) {
                    if (seen.add("b:${browse.browseId}")) add(SearchResult.Browse(browse))
                } else {
                    val fallback = cardCredits.firstOrNull { it.first === renderer }?.second
                    parseResponsiveListItem(renderer, fallback ?: Credits())?.let { song ->
                        // Only the Videos tab lists music videos among its rows.
                        if (seen.add("v:${song.videoId}")) {
                            if (song.isVideo == includeVideos) add(SearchResult.Track(song))
                            else if (song.isVideo) videos += song
                        }
                    }
                }
            }
            // After everything else: an episode named like a song isn't the song.
            addAll(episodes)
        }
        return SearchPage(parsed, continuationToken(response), cards, videos, topVideo, uploads)
    }

    /**
     * An episode's page (MPED and its video's id) has no list of songs: opened like an album's it
     * was an empty page, "0 songs". The episode itself is read off its row or card instead.
     */
    private fun parseEpisodeRow(renderer: JsonObject): SearchResult.Episode? {
        val texts = renderer.a("flexColumns").orEmpty().map { it.o("musicResponsiveListItemFlexColumnRenderer").o("text") }
        val watch = renderer.o("overlay").o("musicItemThumbnailOverlayRenderer").o("content")
            .o("musicPlayButtonRenderer").o("playNavigationEndpoint").o("watchEndpoint")
        val marked = watch.o("watchEndpointMusicSupportedConfigs").o("watchEndpointMusicConfig").s("musicVideoType") == EPISODE_TYPE
        val page = renderer.o("navigationEndpoint").o("browseEndpoint").s("browseId") ?: titlePage(texts.getOrNull(0))
        val videoId = page?.let(::episodeId)
            ?: (renderer.o("playlistItemData").s("videoId") ?: watch.s("videoId")).takeIf { marked } ?: return null
        return episode(videoId, texts.getOrNull(0), texts.getOrNull(1), renderer, renderer.hasExplicitBadge())
    }

    private fun parseEpisodeCard(card: JsonObject): SearchResult.Episode? {
        val page = card.o("onTap").o("browseEndpoint").s("browseId") ?: titlePage(card.o("title"))
        val watch = card.o("thumbnailOverlay").o("musicItemThumbnailOverlayRenderer").o("content")
            .o("musicPlayButtonRenderer").o("playNavigationEndpoint").o("watchEndpoint")
        val marked = watch.o("watchEndpointMusicSupportedConfigs").o("watchEndpointMusicConfig").s("musicVideoType") == EPISODE_TYPE
        val videoId = page?.let(::episodeId) ?: watch.s("videoId").takeIf { marked } ?: return null
        return episode(videoId, card.o("title"), card.o("subtitle"), card, card["subtitleBadges"].hasExplicitBadge())
    }

    /**
     * [episode] as the song it is, when it's an artist's own upload: "Episode • Jul 24 • Lata
     * Mangeshkar", where the name leads to the artist's page and no podcast is named. An old film
     * song put up that way (Rahen Na Rahen) is a search's best answer, and goes where a song goes.
     */
    private fun uploadedSong(episode: SearchResult.Episode, subtitle: JsonObject?): Song? {
        if (episode.showId != null) return null
        val artist = subtitle.a("runs").orEmpty().firstOrNull { run ->
            "ARTIST" in run.o("navigationEndpoint").o("browseEndpoint").o("browseEndpointContextSupportedConfigs")
                .o("browseEndpointContextMusicConfig").s("pageType").orEmpty()
        } ?: return null
        return episode.song.copy(
            artist = artist.s("text")?.trim().orEmpty().ifEmpty { return null },
            artistId = artist.o("navigationEndpoint").o("browseEndpoint").s("browseId"), albumName = null,
        )
    }

    private fun titlePage(title: JsonObject?): String? =
        title.a("runs").orEmpty().firstNotNullOfOrNull { it.o("navigationEndpoint").o("browseEndpoint").s("browseId") }

    private fun episodeId(browseId: String): String? =
        browseId.takeIf { it.startsWith("MPED") }?.removePrefix("MPED")?.takeIf { it.isNotBlank() }

    private fun episode(videoId: String, title: JsonObject?, subtitle: JsonObject?, from: JsonObject, explicit: Boolean?): SearchResult.Episode? {
        val name = title.runs().takeIf { it.isNotBlank() } ?: return null
        val line = subtitle.runs()
        // "Episode • Jul 24 • the show": the show comes last, after when it came out.
        val parts = line.split(" • ").filter { it.isNotBlank() && it.lowercase(Locale.ROOT) !in TYPE_WORDS }
        val show = parts.lastOrNull().orEmpty()
        return SearchResult.Episode(
            Song(
                videoId = videoId, title = name, artist = show, albumName = show.takeIf { it.isNotEmpty() }, isExplicit = explicit,
                thumbnailUrl = from.o("thumbnail").o("musicThumbnailRenderer").o("thumbnail").a("thumbnails").best(),
            ),
            subtitle = line,
            published = parts.dropLast(1).firstOrNull(),
            showId = subtitle.a("runs").orEmpty().firstNotNullOfOrNull { r -> r.o("navigationEndpoint").o("browseEndpoint").s("browseId")?.takeIf { it.startsWith("MPSP") } },
        )
    }

    /**
     * The songs that come with the suggestions: YouTube Music's own guess at what is being looked
     * for, and now and then a song neither its mixed page nor its Songs page has.
     */
    fun parseSuggestedSongs(response: JsonObject): List<Song> =
        collectRenderers(response, "musicResponsiveListItemRenderer")
            .filter { parseEpisodeRow(it) == null && parseBrowseItem(it) == null }
            .mapNotNull { parseResponsiveListItem(it) }
            .filterNot { it.isVideo }
            .distinctBy { it.videoId }

    /**
     * The typeahead queries out of a `music/get_search_suggestions` response.
     *
     * Two sections come back. The first is what this reads: query strings, as
     * `searchSuggestionRenderer`. The second — present signed in, and for
     * some terms signed out — is entity rows for songs and artists, as the
     * same `musicResponsiveListItemRenderer` a search result uses. Those are for
     * [parseSuggestedSongs]: what the field is being filled in with is a query.
     *
     * `searchEndpoint.query` is preferred over the display text because the
     * display text arrives split into runs purely so the typed prefix can be
     * bold-faced, with no separator of its own to rejoin on.
     */
    fun parseSearchSuggestions(response: JsonObject): List<String> =
        collectRenderers(response, "searchSuggestionRenderer")
            .mapNotNull { renderer ->
                val query = renderer.o("navigationEndpoint").o("searchEndpoint").s("query")
                    ?: renderer.o("suggestion").runs()
                query.takeIf { it.isNotBlank() }
            }
            .distinct()

    /** Depth-first collection of a named renderer, preserving document order. */
    private fun collectRenderers(root: JsonElement, name: String): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        fun walk(node: JsonElement) {
            when (node) {
                is JsonObject -> {
                    (node[name] as? JsonObject)?.let(out::add)
                    node.values.forEach(::walk)
                }
                is JsonArray -> node.forEach(::walk)
                else -> Unit
            }
        }
        walk(root)
        return out
    }

    private fun parseBrowseItem(renderer: JsonObject): BrowseItem? {
        val endpoint = renderer.o("navigationEndpoint").o("browseEndpoint") ?: return null
        val browseId = endpoint.s("browseId") ?: return null
        val pageType = endpoint.o("browseEndpointContextSupportedConfigs")
            .o("browseEndpointContextMusicConfig").s("pageType").orEmpty()

        val columns = renderer.a("flexColumns").orEmpty()
        val title = columns.getOrNull(0)
            .o("musicResponsiveListItemFlexColumnRenderer").o("text").runs()
        if (title.isBlank()) return null

        val subtitle = columns.getOrNull(1)
            .o("musicResponsiveListItemFlexColumnRenderer").o("text").runs()
        // A playlist/album billed as a video chart/compilation — "N videos"
        // in the subtitle, or "video" right in the title, e.g. "Daily Top
        // Music Videos" — would have every row dropped by
        // parseResponsiveListItem anyway, so skip the dead-end card rather
        // than link to an empty page.
        if (VIDEO_WORD.containsMatchIn(title) || VIDEO_WORD.containsMatchIn(subtitle)) return null

        return BrowseItem(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = renderer.o("thumbnail").o("musicThumbnailRenderer")
                .o("thumbnail").a("thumbnails").best(),
            type = when {
                "ALBUM" in pageType -> BrowseType.ALBUM
                "ARTIST" in pageType -> BrowseType.ARTIST
                "PLAYLIST" in pageType -> BrowseType.PLAYLIST
                else -> BrowseType.OTHER
            },
            explicit = renderer.hasExplicitBadge() == true,
        )
    }

    // ---- Home feed ----------------------------------------------------------

    fun parseHome(response: JsonObject): List<HomeShelf> {
        val sections = response.o("contents")
            .o("singleColumnBrowseResultsRenderer").a("tabs")?.firstOrNull()
            .o("tabRenderer").o("content").o("sectionListRenderer").a("contents")
            .orEmpty()

        return sections.mapNotNull { section ->
            section.o("musicCarouselShelfRenderer")?.let(::carouselShelf)
                ?: section.o("musicShelfRenderer")?.let(::plainShelf)
                ?: section.o("gridRenderer")?.let(::gridShelf)
        }
    }

    /**
     * A grid of cards under one heading. A mood or genre with only a few
     * playlists (Haryanvi, a holiday) comes as one such grid instead of
     * carousels, and its page read as empty while only carousels were taken.
     */
    private fun gridShelf(grid: JsonObject): HomeShelf? {
        val title = grid.o("header").o("gridHeaderRenderer").o("title").runs()
        if (VIDEO_WORD.containsMatchIn(title)) return null
        val items = grid.a("items").orEmpty().mapNotNull { parseTwoRowItem(it.o("musicTwoRowItemRenderer")) }
        return if (items.isEmpty()) null else HomeShelf(title, items)
    }

    /**
     * Where a resolved link leads: a page's browse id, or a song's video id. Null when YouTube
     * only handed the link back as a web address (it didn't know it).
     */
    fun parseResolvedUrl(response: JsonObject): ResolvedLink? {
        val endpoint = response.o("endpoint") ?: return null
        endpoint.o("browseEndpoint")?.s("browseId")?.takeIf { it.isNotBlank() }?.let { return ResolvedLink.Page(it) }
        endpoint.o("watchEndpoint")?.s("videoId")?.takeIf { it.isNotBlank() }?.let { return ResolvedLink.Track(it) }
        return null
    }

    /**
     * The country a charts page is for, as a two-letter code, or "ZZ" for the
     * global charts. YouTube answers a country it has no charts for with the
     * global ones and says so only in the country menu, whose button carries
     * the chosen country's name. Each menu entry's key holds its code, so the
     * entry named like the button gives the code in any UI language.
     * Null when the page has no country menu.
     */
    fun chartCountry(response: JsonObject): String? {
        val button = response.o("contents")
            .o("singleColumnBrowseResultsRenderer").a("tabs")?.firstOrNull()
            .o("tabRenderer").o("content").o("sectionListRenderer").a("contents")
            ?.firstNotNullOfOrNull { section ->
                section.o("musicShelfRenderer").a("subheaders")?.firstOrNull()
                    .o("musicSideAlignedItemRenderer").a("startItems")?.firstOrNull()
                    .o("musicSortFilterButtonRenderer")
            } ?: return null
        val chosen = button.o("title").runs().ifBlank { return null }
        val options = button.o("menu").o("musicMultiSelectMenuRenderer").a("options").orEmpty()
        val key = options.firstNotNullOfOrNull { option ->
            option.o("musicMultiSelectMenuItemRenderer")?.takeIf { it.o("title").runs() == chosen }?.s("formItemEntityKey")
        } ?: return null
        return chartCountryOfKey(key)
    }

    /** The country code inside a charts menu entry's key: URL-safe base64 of a small message naming it. */
    internal fun chartCountryOfKey(key: String): String? {
        val raw = runCatching { java.net.URLDecoder.decode(key, "UTF-8") }.getOrNull() ?: return null
        val bytes = runCatching { java.util.Base64.getDecoder().decode(raw) }
            .recoverCatching { java.util.Base64.getUrlDecoder().decode(raw) }
            .getOrNull() ?: return null
        return CHART_COUNTRY_KEY.find(String(bytes, Charsets.ISO_8859_1))?.groupValues?.get(1)
    }

    private val CHART_COUNTRY_KEY = Regex("""charts_country_menu_\d+([A-Z]{2})""")

    /**
     * YouTube Music's "Mixed for you" page: the account's Supermix, My Mix 1 and on, Discover,
     * New Release, Replay and Archive mixes, and a Supermix and numbered mixes for a few moods.
     * They come as carousels or grids depending on the day, so each section's cards are
     * collected wherever they sit, under the section's own heading.
     */
    fun parseMixedForYou(response: JsonObject): List<HomeShelf> {
        val sections = response.o("contents")
            .o("singleColumnBrowseResultsRenderer").a("tabs")?.firstOrNull()
            .o("tabRenderer").o("content").o("sectionListRenderer").a("contents")
            .orEmpty()
        return sections.mapNotNull { section ->
            val title = section.o("musicCarouselShelfRenderer").o("header").o("musicCarouselShelfBasicHeaderRenderer").o("title").runs()
                .ifBlank { section.o("gridRenderer").o("header").o("gridHeaderRenderer").o("title").runs() }
                .ifBlank { section.o("musicShelfRenderer").o("title").runs() }
            val items = collectRenderers(section, "musicTwoRowItemRenderer").mapNotNull(::parseTwoRowItem)
                .filter { it.browseId != null }
            if (items.isEmpty()) null else HomeShelf(title, items)
        }
    }

    /**
     * The Moods & genres browse page is a set of navigation-button grids, not
     * a normal carousel. Keep the browse params on every button: they select
     * the playlist shelves that belong to that exact mood or genre.
     */
    fun parseMoodAndGenres(response: JsonObject): List<MoodGenreSection> {
        val sections = response.o("contents")
            .o("singleColumnBrowseResultsRenderer").a("tabs")?.firstOrNull()
            .o("tabRenderer").o("content").o("sectionListRenderer").a("contents")
            .orEmpty()
        return sections.mapNotNull { section ->
            val grid = section.o("gridRenderer") ?: return@mapNotNull null
            val title = grid.o("header").o("gridHeaderRenderer").o("title").runs()
            val items = grid.a("items").orEmpty().mapNotNull { item ->
                val button = item.o("musicNavigationButtonRenderer") ?: return@mapNotNull null
                val endpoint = button.o("clickCommand").o("browseEndpoint")
                    ?: button.o("navigationEndpoint").o("browseEndpoint")
                    ?: return@mapNotNull null
                val browseId = endpoint.s("browseId") ?: return@mapNotNull null
                val label = button.o("buttonText").runs().takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                MoodGenre(label, browseId, endpoint.s("params"))
            }
            if (title.isBlank() || items.isEmpty()) null else MoodGenreSection(title, items)
        }
    }

    /**
     * The token for Home's next page of shelves: on the first page it hangs
     * off the section list, on later pages off the continuation envelope.
     * Null once YouTube has nothing more to send.
     */
    fun sectionListContinuation(response: JsonObject): String? {
        val list = response.o("contents")
            .o("singleColumnBrowseResultsRenderer").a("tabs")?.firstOrNull()
            .o("tabRenderer").o("content").o("sectionListRenderer")
            ?: response.o("continuationContents").o("sectionListContinuation")
            ?: return null
        return list.a("continuations")?.firstOrNull().o("nextContinuationData").s("continuation")
            ?: list.a("contents")?.lastOrNull().o("continuationItemRenderer")
                .o("continuationEndpoint").o("continuationCommand").s("token")
    }

    /**
     * More Home shelves off a continuation response.
     *
     * Unlike the first page, a continuation envelope doesn't repeat the
     * tabs/section-list wrapper [parseHome] reads off a fixed path — so the
     * shelves are walked out wherever they land instead, the same tradeoff
     * [collectSongsDeep] makes for song rows. Preserves the order they were
     * found in, since a carousel and a plain shelf never share a parent node.
     */
    fun parseHomeContinuation(root: JsonElement): List<HomeShelf> {
        val out = mutableListOf<HomeShelf>()
        fun walk(node: JsonElement) {
            when (node) {
                is JsonObject -> {
                    (node["musicCarouselShelfRenderer"] as? JsonObject)
                        ?.let(::carouselShelf)?.let(out::add)
                    (node["musicShelfRenderer"] as? JsonObject)
                        ?.let(::plainShelf)?.let(out::add)
                    node.values.forEach(::walk)
                }
                is JsonArray -> node.forEach(::walk)
                else -> Unit
            }
        }
        walk(root)
        return out
    }

    private fun carouselShelf(carousel: JsonObject): HomeShelf? {
        val header = carousel.o("header").o("musicCarouselShelfBasicHeaderRenderer")
        val title = header.o("title").runs()
        val strapline = header.o("strapline").runs()
        // Music videos and live performances: kept, as a shelf of their own.
        videoShelfItems(carousel.a("contents").orEmpty())?.let { videos ->
            return HomeShelf(title.ifBlank { "For you" }, videos, strapline, videos = true)
        }
        // Whole shelves like "Video charts" carry nothing but video
        // compilations — each card would fail its own video check on the
        // way to a dead-end page, so the shelf is dropped outright.
        if (VIDEO_WORD.containsMatchIn(title)) return null
        val items = carousel.a("contents").orEmpty().mapNotNull { item ->
            parseTwoRowItem(item.o("musicTwoRowItemRenderer"))
                ?: parseResponsiveListItem(item.o("musicResponsiveListItemRenderer"))
                    ?.takeUnless { it.isVideo }
                    ?.let { song ->
                        ShelfItem(song.title, song.artist, song.thumbnailUrl, song.videoId, null, explicit = song.isExplicit == true)
                    }
                // A chart row with nothing to play — "Top artists" lists the
                // artist alone, no track — falls through parseResponsiveListItem
                // (it demands a videoId) and used to drop the whole shelf.
                ?: parseArtistRow(item.o("musicResponsiveListItemRenderer"))
        }
        // The account's own shelf, Speed dial, has its photo by the heading and is a grid a few
        // rows deep; an artist's "Similar to" shelf has a photo too, but runs in one row.
        val rows = (carousel["numItemsPerColumn"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 1
        val personal = header?.get("thumbnail") != null && rows >= 2
        return if (items.isEmpty()) null else HomeShelf(title.ifBlank { "For you" }, items, strapline, personal = personal)
    }

    private fun plainShelf(shelf: JsonObject): HomeShelf? {
        val title = shelf.o("title").runs()
        if (VIDEO_WORD.containsMatchIn(title)) return null
        val items = shelf.a("contents").orEmpty().mapNotNull {
            parseResponsiveListItem(it.o("musicResponsiveListItemRenderer"))
        }.filterNot { it.isVideo }
            .map { ShelfItem(it.title, it.artist, it.thumbnailUrl, it.videoId, null, explicit = it.isExplicit == true) }
        return if (items.isEmpty()) null else HomeShelf(title.ifBlank { "For you" }, items)
    }

    /**
     * Artist landing page: a "Top songs" shelf (only ~5 rows, but its header
     * links to a playlist with the full list) plus carousels for Albums,
     * Singles & EPs and friends.
     */
    fun parseArtistPage(response: JsonObject): ArtistPage {
        val sections = response.o("contents")
            .o("singleColumnBrowseResultsRenderer").a("tabs")?.firstOrNull()
            .o("tabRenderer").o("content").o("sectionListRenderer").a("contents")
            .orEmpty()

        val songs = mutableListOf<Song>()
        var moreSongs: String? = null
        val shelves = mutableListOf<HomeShelf>()
        val videoShelves = mutableListOf<HomeShelf>()
        val header = response["header"]
        // "Top songs" rows are billed by the page they sit on: the subtitle
        // beside them counts plays where a search row names the artist.
        val credit = Credits(artistName = artistName(header))

        sections.forEach { section ->
            section.o("musicShelfRenderer")?.let { shelf ->
                shelf.a("contents").orEmpty().forEach { row ->
                    parseResponsiveListItem(row.o("musicResponsiveListItemRenderer"), credit)
                        ?.let(songs::add)
                }
                if (moreSongs == null) {
                    // The heading used to be the link; the current layout puts
                    // a "Show all" under the rows instead.
                    moreSongs = shelf.o("title").a("runs")?.firstOrNull()
                        .o("navigationEndpoint").o("browseEndpoint").s("browseId")
                        ?: shelf.o("bottomEndpoint").o("browseEndpoint").s("browseId")
                }
            }
            section.o("musicCarouselShelfRenderer")?.let { carousel ->
                val header = carousel.o("header").o("musicCarouselShelfBasicHeaderRenderer")
                val title = header.o("title").runs()
                // Music videos and live performances: kept apart, as wide cards (Home shows them).
                videoShelfItems(carousel.a("contents").orEmpty())?.let { videos ->
                    videoShelves += HomeShelf(title.ifBlank { "Videos" }, videos, videos = true)
                    return@let
                }
                if (VIDEO_WORD.containsMatchIn(title)) return@let
                val items = carousel.a("contents").orEmpty().mapNotNull {
                    parseTwoRowItem(it.o("musicTwoRowItemRenderer"))
                }.filter { it.browseId != null }
                val moreEndpoint = header.o("title").a("runs")?.firstNotNullOfOrNull {
                    it.o("navigationEndpoint").o("browseEndpoint")
                }
                    ?: header.o("moreContentButton").o("buttonRenderer")
                        .o("navigationEndpoint").o("browseEndpoint")
                    ?: header.o("moreContentButton").o("musicMoreContentButtonRenderer")
                        .o("navigationEndpoint").o("browseEndpoint")
                    ?: header.a("endIcons")?.firstNotNullOfOrNull {
                        it.o("musicNavigationButtonRenderer").o("clickCommand").o("browseEndpoint")
                            ?: it.o("musicNavigationButtonRenderer").o("navigationEndpoint").o("browseEndpoint")
                    }
                    ?: header.o("navigationEndpoint").o("browseEndpoint")
                val moreBrowseId = moreEndpoint.s("browseId")
                val moreParams = moreEndpoint.s("params")
                if (title.isNotBlank() && items.isNotEmpty()) {
                    shelves += HomeShelf(
                        title = title,
                        items = items,
                        moreBrowseId = moreBrowseId,
                        moreParams = moreParams,
                    )
                }
            }
        }
        return ArtistPage(
            songs, moreSongs, shelves,
            thumbnailUrl = artistThumbnail(header),
            name = credit.artistName,
            description = parseDescription(response),
            subscriberCountText = subscriberCount(header),
            monthlyListenerCount = monthlyListeners(header),
            subscription = subscription(header),
            videoShelves = videoShelves,
        )
    }

    /** One page of the cards behind an artist row's "Show all", and the token for the next. */
    data class ShelfItemsPage(val items: List<ShelfItem>, val continuation: String?)

    /**
     * The cards behind an artist row's "Show all": every album or single, the
     * playlists the artist turns up on, the artists their fans also play.
     *
     * The first page is a grid (`gridRenderer`) and later ones come back as a
     * bare continuation (`gridContinuation`, or an
     * `appendContinuationItemsAction`), so the cards are collected wherever
     * they sit rather than off one path, the way [collectSongsDeep] does for
     * rows. Only the body is read: the header is left out. Related artists can
     * come back as list rows rather than cards, which [parseArtistRow] reads.
     */
    fun parseShelfItemsPage(response: JsonObject): ShelfItemsPage {
        val body = listOfNotNull(
            response["contents"],
            response["continuationContents"],
            response["onResponseReceivedActions"],
        )
        val seen = HashSet<String>()
        val items = body.flatMap { part ->
            collectRenderers(part, "musicTwoRowItemRenderer").mapNotNull(::parseTwoRowItem) +
                    collectRenderers(part, "musicResponsiveListItemRenderer").mapNotNull(::parseArtistRow)
        }.filter { item -> item.browseId?.let(seen::add) == true }
        return ShelfItemsPage(items, continuationToken(JsonArray(body)))
    }

    /**
     * The header's subscribe button, as state rather than as a label — see
     * [SubscriptionState].
     *
     * Same two shapes [subscriberCount] has to cope with, and read in the same
     * order. The channel id is taken off the button rather than off the browse
     * id the page was fetched with: they are usually the same `UC…`, but a page
     * reached through one of YouTube's aliases is the case where they aren't,
     * and the button is the side that knows what it would act on.
     */
    private fun subscription(header: JsonElement?): SubscriptionState? {
        val immersive = header.o("musicImmersiveHeaderRenderer") ?: return null
        // Both shapes are tried rather than the first one found being trusted:
        // the newer button is sometimes only the count, and a page that ships
        // both is one where the state is on the other one.
        return listOfNotNull(
            immersive.o("subscriptionButton2").o("subscribeButtonRenderer"),
            immersive.o("subscriptionButton").o("subscribeButtonRenderer"),
        ).firstNotNullOfOrNull { button ->
            // Absent on a signed-out response, where the button is only ever an
            // invitation to sign in and toggling it would be a write with
            // nothing behind it.
            val subscribed = (button["subscribed"] as? JsonPrimitive)?.booleanOrNull
                ?: return@firstNotNullOfOrNull null
            val channelId = button.s("channelId")
                ?: button.a("serviceEndpoints")?.firstNotNullOfOrNull { endpoint ->
                    (endpoint.o("subscribeEndpoint").a("channelIds")?.firstOrNull()
                            as? JsonPrimitive)?.contentOrNull
                }
                ?: return@firstNotNullOfOrNull null
            SubscriptionState(channelId = channelId, subscribed = subscribed)
        }
    }

    /**
     * "1.2M subscribers" off the artist header's subscribe button — YouTube
     * ships two shapes of it depending on how the page was served, and the
     * button itself carries the count under one of three different keys
     * across those shapes.
     */
    private fun subscriberCount(header: JsonElement?): String? {
        val immersive = header.o("musicImmersiveHeaderRenderer") ?: return null
        val button2 = immersive.o("subscriptionButton2").o("subscribeButtonRenderer")
        val button1 = immersive.o("subscriptionButton").o("subscribeButtonRenderer")
        return (
                button2.o("subscriberCountWithSubscribeText").firstRunText()
                    ?: button1.o("longSubscriberCountText").firstRunText()
                    ?: button1.o("subscriberCountWithSubscribeText").firstRunText()
                    ?: button1.o("subscriberCountText").firstRunText()
                    ?: button1.o("shortSubscriberCountText").firstRunText()
                )?.trim()?.takeIf { it.isNotEmpty() }?.let(::subscriberLabel)
    }

    /**
     * The count with its noun. The current header's button prints the number
     * alone ("109K") because the word "Subscribe" sits beside it, so read on
     * its own it says nothing; the older long form already reads "1.2M
     * subscribers" and is left as it is.
     */
    internal fun subscriberLabel(count: String): String =
        if (count.matches(BARE_COUNT)) com.opentune.i18n.Tr.f("{0} subscribers", count) else count

    /** "3.4M monthly listeners", off the same header as [subscriberCount]. */
    private fun monthlyListeners(header: JsonElement?): String? =
        header.o("musicImmersiveHeaderRenderer").o("monthlyListenerCount").firstRunText()

    /**
     * The name the page bills itself under. A track credited to a trio hands
     * its callers all three names at once, so the page's own header is what
     * says which of them is actually open.
     */
    private fun artistName(header: JsonElement?): String? {
        val renderer = header.o("musicImmersiveHeaderRenderer")
            ?: header.o("musicVisualHeaderRenderer")
            ?: return null
        return renderer.o("title").runs().takeIf { it.isNotBlank() }
    }

    /**
     * The artist's own picture, off whichever header shape came back — the
     * immersive header serves it as `thumbnail`, the visual header as
     * `foregroundThumbnail` over a banner. Callers that arrive from a track
     * only know that track's cover art, so this is what a page is meant to
     * show instead.
     */
    private fun artistThumbnail(header: JsonElement?): String? {
        if (header == null) return null
        val immersive = header.o("musicImmersiveHeaderRenderer")
        val visual = header.o("musicVisualHeaderRenderer")
        val renderer = (
                immersive.o("thumbnail")
                    ?: visual.o("foregroundThumbnail")
                    ?: visual.o("thumbnail")
                ).o("musicThumbnailRenderer")
        // Header shapes drift; fall back to the first image anywhere under
        // the header rather than to the caller's album art.
            ?: collectRenderers(header, "musicThumbnailRenderer").firstOrNull()
        return renderer.o("thumbnail").a("thumbnails").best()
    }

    // ---- Generic / robust ---------------------------------------------------

    /**
     * Walks the whole response collecting any `musicResponsiveListItemRenderer`
     * that carries a videoId. Layout-agnostic, so it survives the differences
     * between playlist, album, library and history pages.
     */
    fun collectSongsDeep(root: JsonElement): List<Song> {
        val out = LinkedHashMap<String, Song>()
        // A release's own rows are credited by its header, not one by one.
        val pageCredit = pageCredit(root)
        fun walk(node: JsonElement) {
            when (node) {
                is JsonObject -> {
                    node["musicResponsiveListItemRenderer"]?.let { renderer ->
                        parseResponsiveListItem(renderer as? JsonObject, pageCredit)
                            ?.let { out[it.videoId] = it }
                    }
                    node.values.forEach(::walk)
                }
                is JsonArray -> node.forEach(::walk)
                else -> Unit
            }
        }
        walk(root)
        return out.values.toList()
    }

    /** One section of the account's history: its heading ("Today", a date…) and its rows in order. */
    data class HistorySection(val title: String, val songs: List<Song>)

    /** A page of the account's history: its sections as YouTube Music shows them, and the token for the rest. */
    data class HistoryPage(val sections: List<HistorySection>, val continuation: String?)

    /**
     * The account's history page (FEmusic_history): a run of headed shelves.
     * Every row is kept, in order — a song played three times is three rows,
     * as in the history itself. Null when the page carries no history shelves
     * at all, so a cut-down answer can't read as an empty history.
     */
    fun parseHistoryPage(root: JsonElement): HistoryPage? {
        val shelves = collectRenderers(root, "musicShelfRenderer")
        if (shelves.isEmpty()) return null
        val credit = pageCredit(root)
        val sections = shelves.map { shelf ->
            HistorySection(
                title = shelf.o("title").runs(),
                songs = collectRenderers(shelf, "musicResponsiveListItemRenderer").mapNotNull { parseResponsiveListItem(it, credit) },
            )
        }.filter { it.songs.isNotEmpty() }
        if (sections.isEmpty()) return null
        val token = collectRenderers(root, "continuationItemRenderer").lastOrNull()
            .o("continuationEndpoint").o("continuationCommand").s("token")
        return HistoryPage(sections, token)
    }


    /** A playlist page's own tracks, the ones YouTube suggests adding, and the token for the rest. */
    data class PlaylistShelfPage(val songs: List<Song>, val suggested: List<Song>, val continuation: String?)

    /**
     * A playlist page's own track list, scoped rather than walked — plus
     * whatever YouTube offers alongside it to round the playlist out.
     *
     * A playlist the account owns can carry a "Suggestions" shelf below the
     * list actually built by hand — even a two-song playlist's own shelf
     * comes back with a continuation token that, followed, serves it rather
     * than running dry. That continuation is not another
     * `musicPlaylistShelfContinuation` page, though: it lands as a plain
     * `sectionListContinuation` carrying a `musicShelfRenderer` titled
     * "Suggestions", structurally unrelated to the shelf the real tracks
     * came from. Scoping only to the playlist shelf itself — as an earlier
     * version of this function did — reads that continuation as belonging
     * to nothing and drops it, suggestions included. So the scope here is
     * the whole secondary column (or, for a continuation response, the
     * whole `continuationContents`), and what tells a suggested row from a
     * real one is `playlistItemData` — present on every row either way, but
     * only a row actually in the playlist carries a `playlistSetVideoId`
     * inside it, the id "remove from playlist" needs. [collectSongsDeep]
     * has no notion of any of this, so a plain walk reads suggestions as
     * songs the user added. Returns null off a page with nothing
     * playlist-shaped in scope (an album, say), so callers fall back to the
     * generic walk.
     */
    fun parsePlaylistShelf(root: JsonElement): PlaylistShelfPage? {
        val scope: JsonElement = root.o("continuationContents")
            ?: root.o("contents").o("twoColumnBrowseResultsRenderer").o("secondaryContents")
            ?: return null
        val playlistScope = scope.o("musicPlaylistShelfContinuation")
            ?: collectRenderers(scope, "musicPlaylistShelfRenderer").firstOrNull()
        val suggestionShelves = collectRenderers(scope, "musicShelfRenderer")
            .filter { it.o("title").runs() == "Suggestions" }
        if (playlistScope == null && suggestionShelves.isEmpty()) return null

        val pageCredit = pageCredit(root)
        val songs = playlistScope?.let { playlist ->
            // Each song once: one added twice shows once, and Add to playlist
            // won't add it again (see LibraryStore.addAllToPlaylist).
            collectRenderers(playlist, "musicResponsiveListItemRenderer")
                .mapNotNull { parseResponsiveListItem(it, pageCredit) }
                .distinctBy { it.videoId }
        }.orEmpty()
        val knownSongs = songs.mapTo(HashSet()) { it.videoId }
        val suggested = suggestionShelves
            .flatMap { collectRenderers(it, "musicResponsiveListItemRenderer") }
            .mapNotNull { parseResponsiveListItem(it, pageCredit) }
            .filterNot { it.videoId in knownSongs }
            .distinctBy { it.videoId }
        // The "Suggestions" shelf's own continuation reloads it with a fresh
        // batch rather than paging it (see its "Refresh" button, wired to a
        // `reloadContinuationData` token). Only the playlist shelf's own
        // continuation means more real tracks.
        val token = playlistScope?.let { playlist ->
            collectRenderers(playlist, "continuationItemRenderer").firstOrNull()
                .o("continuationEndpoint").o("continuationCommand").s("token")
                ?: collectRenderers(playlist, "nextContinuationData").firstOrNull().s("continuation")
        }
        return PlaylistShelfPage(songs, suggested, token)
    }

    /**
     * A later page of a playlist's songs. YouTube Music answers a playlist
     * continuation in either of two shapes: the older `continuationContents`
     * (handled by [parsePlaylistShelf]) or `onResponseReceivedActions` with an
     * `appendContinuationItemsAction`, which is what it sends now.
     */
    fun parsePlaylistContinuation(root: JsonObject): PlaylistShelfPage {
        parsePlaylistShelf(root)?.let { return it }
        val items = root.a("onResponseReceivedActions").orEmpty()
            .mapNotNull { it.o("appendContinuationItemsAction") }
            .flatMap { it.a("continuationItems").orEmpty() }
        val songs = items.mapNotNull { parseResponsiveListItem(it.o("musicResponsiveListItemRenderer")) }.distinctBy { it.videoId }
        val token = items.firstNotNullOfOrNull {
            it.o("continuationItemRenderer").o("continuationEndpoint").o("continuationCommand").s("token")
        }
        return PlaylistShelfPage(songs, emptyList(), token)
    }

    /** One page of saved library cards, plus the token for the next page. */
    data class LibraryItemPage(val items: List<ShelfItem>, val continuation: String?)

    /**
     * The cards on a library feed — saved playlists, albums, artists, podcasts.
     *
     * Library pages remember whether the account last used the grid or the list
     * view, and serve `musicTwoRowItemRenderer` cards for one and
     * `musicResponsiveListItemRenderer` rows for the other, so both are read.
     */
    fun parseLibraryItems(root: JsonElement): List<ShelfItem> = parseLibraryItemPage(root).items

    fun parseLibraryItemPage(root: JsonElement): LibraryItemPage {
        val out = LinkedHashMap<String, ShelfItem>()
        collectRenderers(root, "musicTwoRowItemRenderer").forEach { renderer ->
            val item = parseTwoRowItem(renderer) ?: return@forEach
            item.browseId?.let { out.putIfAbsent(it, item) }
        }
        collectRenderers(root, "musicResponsiveListItemRenderer").forEach { renderer ->
            val item = parseBrowseItem(renderer) ?: return@forEach
            out.putIfAbsent(
                item.browseId,
                ShelfItem(item.title, item.subtitle, item.thumbnailUrl, null, item.browseId, explicit = item.explicit),
            )
        }
        return LibraryItemPage(out.values.toList(), continuationToken(root))
    }

    /**
     * Whether YouTube answered as though nobody is signed in: its own tracking
     * parameters carry `logged_in` = 0. False when it says 1, or says nothing, so
     * a layout change can't be mistaken for a sign-out.
     */
    fun answeredSignedOut(root: JsonElement): Boolean {
        val params = root.o("responseContext").a("serviceTrackingParams").orEmpty()
            .flatMap { it.a("params").orEmpty() }
        val loggedIn = params.firstOrNull { it.s("key") == "logged_in" }?.s("value") ?: return false
        return loggedIn == "0"
    }

    /**
     * Playlists on a library page in a layout the card parsers above don't know. Used only
     * when they found nothing: any playlist page link with a name beside it, in the classic
     * renderers or in the newer `lockupViewModel` cards (whose id and name sit in different
     * places). Each playlist once, in page order.
     */
    fun looseLibraryPlaylists(root: JsonElement): List<ShelfItem> {
        val out = LinkedHashMap<String, ShelfItem>()
        fun playlistId(id: String?): String? = when {
            id == null -> null
            id.startsWith("VL") -> id
            id.startsWith("PL") || id.startsWith("RD") || id.startsWith("OLAK") -> "VL$id"
            else -> null
        }
        fun firstBrowseId(node: JsonElement): String? = when (node) {
            is JsonObject -> node.o("browseEndpoint").s("browseId")?.let { playlistId(it) }
                ?: node.values.firstNotNullOfOrNull { firstBrowseId(it) }
            is JsonArray -> node.firstNotNullOfOrNull { firstBrowseId(it) }
            else -> null
        }
        fun firstThumbnail(node: JsonElement): String? = when (node) {
            is JsonObject -> (node["thumbnails"] as? JsonArray)?.best()
                ?: (node["sources"] as? JsonArray)?.lastOrNull().s("url")
                ?: node.values.firstNotNullOfOrNull { firstThumbnail(it) }
            is JsonArray -> node.firstNotNullOfOrNull { firstThumbnail(it) }
            else -> null
        }
        fun walk(node: JsonElement) {
            when (node) {
                is JsonObject -> {
                    // The newer card: a lockup, its name under metadata.
                    (node["lockupViewModel"] as? JsonObject)?.let { lockup ->
                        val id = playlistId(lockup.s("contentId")) ?: firstBrowseId(lockup)
                        val meta = lockup.o("metadata").o("lockupMetadataViewModel")
                        val title = meta.o("title").s("content") ?: meta.o("title").runs().takeIf { it.isNotBlank() }
                        if (id != null && !title.isNullOrBlank()) {
                            val subtitle = meta?.findString("content")?.takeIf { it != title }.orEmpty()
                            out.putIfAbsent(id, ShelfItem(title, subtitle, firstThumbnail(lockup.o("contentImage") ?: lockup), null, id))
                        }
                    }
                    // The classic ones: a name in the same object as a link to a playlist page.
                    val link = node.o("navigationEndpoint").o("browseEndpoint").s("browseId")?.let { playlistId(it) }
                    if (link != null) {
                        val title = node.o("title").runs().ifBlank { node.o("title").s("simpleText").orEmpty() }
                            .ifBlank { node.a("flexColumns")?.firstOrNull().o("musicResponsiveListItemFlexColumnRenderer").o("text").runs() }
                        if (title.isNotBlank()) {
                            val subtitle = node.o("subtitle").runs()
                            out.putIfAbsent(link, ShelfItem(title, subtitle, firstThumbnail(node), null, link))
                        }
                    }
                    node.values.forEach(::walk)
                }
                is JsonArray -> node.forEach(::walk)
                else -> Unit
            }
        }
        walk(root)
        return out.values.toList()
    }

    /** What a library response held, in one line, for the log: how it was answered and what kinds of card it had. */
    fun describeLibrary(root: JsonElement): String {
        val keys = (root as? JsonObject)?.keys?.joinToString(",").orEmpty()
        val counts = listOf("musicTwoRowItemRenderer", "musicResponsiveListItemRenderer", "lockupViewModel", "gridRenderer", "musicShelfRenderer")
            .joinToString(" ") { "$it=${collectRenderers(root, it).size}" }
        return "keys=[$keys] $counts signedOut=${answeredSignedOut(root)}"
    }

    /**
     * Token for the next page of a paged response, or null once it has run out.
     * Both the modern `continuationItemRenderer` and the older `continuations`
     * array are in circulation, sometimes within the same account.
     */
    fun continuationToken(root: JsonElement): String? {
        collectRenderers(root, "continuationItemRenderer").firstOrNull()
            .o("continuationEndpoint").o("continuationCommand").s("token")
            ?.let { return it }
        return collectRenderers(root, "nextContinuationData").firstOrNull().s("continuation")
    }

    // ---- Renderers ----------------------------------------------------------

    /**
     * One track row. [fallback] is what the page it came from is billed to —
     * see [pageCredit] — and is used only where the row itself says nothing.
     */
    private fun parseResponsiveListItem(
        renderer: JsonObject?,
        fallback: Credits = Credits(),
    ): Song? {
        if (renderer == null) return null
        val videoId = renderer.o("playlistItemData").s("videoId")
            ?: renderer.o("overlay")
                .o("musicItemThumbnailOverlayRenderer").o("content")
                .o("musicPlayButtonRenderer").o("playNavigationEndpoint")
                .o("watchEndpoint").s("videoId")
            ?: return null

        val columns = renderer.a("flexColumns").orEmpty()
        val title = columns.getOrNull(0)
            .o("musicResponsiveListItemFlexColumnRenderer").o("text").runs()
        if (title.isBlank()) return null

        val subtitle = columns.getOrNull(1)
            .o("musicResponsiveListItemFlexColumnRenderer").o("text").runs()
        val parts = subtitle.split(" • ").filter { it.isNotBlank() }
        // A search row states its runtime in the subtitle; an album's own rows
        // do not — the release is billed once in the header and the per-track
        // duration sits in a `fixedColumns` entry off to the right instead.
        // Nothing here read that column, so every track parsed off an album page
        // came back with a null duration, and two things downstream quietly got
        // worse for it: [LyricsTag.forTrack] fell back to matching on title and
        // artist alone against providers that key on runtime, and
        // [TrackMatcher] lost the one check that separates the album cut from
        // the extended mix sitting beside it in a source's search results.
        val duration = parts.lastOrNull()?.takeIf { it.matches(DURATION) }
            ?: renderer.a("fixedColumns").orEmpty().firstNotNullOfOrNull { column ->
                column.o("musicResponsiveListItemFixedColumnRenderer")
                    .o("text").runs().takeIf { it.matches(DURATION) }
            }
        // On the "All" tab the first segment is the row type ("Song", "Video"),
        // not the artist — skip those so the subtitle reads like a credit.
        val rowType = parts.firstOrNull { it.lowercase(Locale.ROOT) in TYPE_WORDS }?.lowercase(Locale.ROOT)
        // A track row on an album lists its play count where a search row
        // lists the artist, so a segment that reads as a tally is no credit.
        val artist = parts.firstOrNull {
            !it.matches(DURATION) && it.lowercase(Locale.ROOT) !in TYPE_WORDS && !it.matches(TALLY)
        }

        // The artist/album names in the subtitle carry browse endpoints; pull
        // them out so the long-press menu can open those pages.
        val credits = creditsOf(
            columns.flatMap {
                it.o("musicResponsiveListItemFlexColumnRenderer").o("text").a("runs").orEmpty()
            },
        )

        val thumbnails = renderer.o("thumbnail").o("musicThumbnailRenderer")
            .o("thumbnail").a("thumbnails")

        return Song(
            videoId = videoId,
            title = title,
            // The run that links to an artist page is the authoritative
            // credit; the "All" tab often lists only "Song • 4:30" otherwise,
            // and an album's own rows carry no credit at all — the release is
            // billed once, in the header the row hangs under.
            artist = com.opentune.data.model.preferredArtist(
                com.opentune.data.model.fullerArtist(credits.artistName, credits.artistLine)
                    .takeIf { it != credits.artistName?.trim() }
                    ?: com.opentune.data.model.fullerArtist(credits.artistName, artist),
                fallback.artistName,
            ),
            thumbnailUrl = thumbnails.best(),
            durationText = duration,
            artistId = credits.artistId?.takeUnless { com.opentune.data.model.isPlaceholderArtist(credits.artistName) }
                ?: fallback.artistId?.takeUnless { com.opentune.data.model.isPlaceholderArtist(fallback.artistName) },
            albumId = credits.albumId ?: fallback.albumId,
            albumName = credits.albumName ?: fallback.albumName,
            // Only playlist rows carry one; on an album or a search hit this
            // is simply absent, which is what makes "remove from playlist"
            // offer itself exactly where it means something.
            setVideoId = renderer.o("playlistItemData").s("playlistSetVideoId"),
            // The row type word is the clean signal when present ("All" tab);
            // otherwise a music-video upload gives itself away with widescreen
            // art where a catalogue track has square album cover art.
            isVideo = rowType == "video" || thumbnails.isNotSquare(),
            isExplicit = renderer.hasExplicitBadge(),
        )
    }

    /**
     * The promoted result at the top of an unfiltered search is a
     * `musicCardShelfRenderer`. Unlike the rows below it, its playable id and
     * credits are placed directly on the card, so it would otherwise vanish
     * from the All tab while remaining first in the Songs tab.
     */
    private fun parseCardShelfSong(renderer: JsonObject): Song? {
        val videoId = renderer.o("onTap").o("watchEndpoint").s("videoId") ?: return null
        val title = renderer.o("title").runs()
        if (title.isBlank()) return null

        val subtitleRuns = renderer.o("subtitle").a("runs").orEmpty()
        val subtitle = subtitleRuns.joinToString("") { it.s("text").orEmpty() }
        val parts = subtitle.split(" • ").filter { it.isNotBlank() }
        val duration = parts.lastOrNull()?.takeIf { it.matches(DURATION) }
        val rowType = parts.firstOrNull { it.lowercase(Locale.ROOT) in TYPE_WORDS }
            ?.lowercase(Locale.ROOT)
        val credits = creditsOf(subtitleRuns)
        val artist = parts.firstOrNull {
            !it.matches(DURATION) && it.lowercase(Locale.ROOT) !in TYPE_WORDS && !it.matches(TALLY)
        }
        val thumbnails = renderer.o("thumbnail").o("musicThumbnailRenderer")
            .o("thumbnail").a("thumbnails")

        return Song(
            videoId = videoId,
            title = title,
            artist = com.opentune.data.model.preferredArtist(
                com.opentune.data.model.fullerArtist(credits.artistName, credits.artistLine)
                    .takeIf { it != credits.artistName?.trim() }
                    ?: com.opentune.data.model.fullerArtist(credits.artistName, artist),
            ),
            thumbnailUrl = thumbnails.best(),
            durationText = duration,
            artistId = credits.artistId?.takeUnless { com.opentune.data.model.isPlaceholderArtist(credits.artistName) },
            albumId = credits.albumId,
            albumName = credits.albumName,
            isVideo = rowType == "video" || thumbnails.isNotSquare(),
            isExplicit = renderer["subtitleBadges"].hasExplicitBadge(),
        )
    }

    /**
     * Who the rows inside a promoted card are by, or null if the card isn't
     * one that bills them.
     *
     * An artist card is a header with a track list under it, the same shape a
     * release page has: searching "mc stan" promotes the artist and hangs three
     * of their songs off the card, and those rows say only "Song • 3:16" —
     * the credit is on the card, stated once, so every row read on its own came
     * back as "Unknown artist". This is [pageCredit] for the one page that
     * carries a header without being a page.
     *
     * Only artist cards, which is why this reads `onTap` rather than the
     * subtitle. A song or video card's rows are *related* uploads rather than
     * its own — "Shape of You" promotes the track and lists a dance cover and a
     * choreography video under it, by other people entirely — so lending them
     * the card's credit would put the wrong name on rows that are not missing
     * one to begin with.
     */
    private fun cardShelfCredit(card: JsonObject): Credits? {
        val endpoint = card.o("onTap").o("browseEndpoint") ?: return null
        val pageType = endpoint.o("browseEndpointContextSupportedConfigs")
            .o("browseEndpointContextMusicConfig").s("pageType").orEmpty()
        if ("ARTIST" !in pageType) return null
        val name = card.o("title").runs().takeIf { it.isNotBlank() } ?: return null
        // Deliberately no album: the card says who the song is by and nothing
        // about which release it came off, and a guess there would show up as a
        // wrong "go to album" in the row's own long-press menu.
        return Credits(artistId = endpoint.s("browseId"), artistName = name)
    }

    /** Artist, album and playlist cards use the same promoted-search container as a song. */
    private fun parseCardShelfBrowse(renderer: JsonObject): BrowseItem? {
        val endpoint = renderer.o("onTap").o("browseEndpoint") ?: return null
        val browseId = endpoint.s("browseId") ?: return null
        val pageType = endpoint.o("browseEndpointContextSupportedConfigs")
            .o("browseEndpointContextMusicConfig").s("pageType").orEmpty()
        val title = renderer.o("title").runs()
        if (title.isBlank()) return null
        val subtitle = renderer.o("subtitle").runs()
        if (VIDEO_WORD.containsMatchIn(title) || VIDEO_WORD.containsMatchIn(subtitle)) return null

        return BrowseItem(
            browseId = browseId,
            title = title,
            subtitle = subtitle,
            thumbnailUrl = renderer.o("thumbnail").o("musicThumbnailRenderer")
                .o("thumbnail").a("thumbnails").best(),
            type = when {
                "ALBUM" in pageType -> BrowseType.ALBUM
                "ARTIST" in pageType -> BrowseType.ARTIST
                "PLAYLIST" in pageType -> BrowseType.PLAYLIST
                else -> BrowseType.OTHER
            },
            explicit = renderer["subtitleBadges"].hasExplicitBadge() == true,
        )
    }

    /**
     * A chart row that names an artist rather than a track — "Top artists"
     * on the Charts page lists 40 of them with no song attached, so there is
     * no `videoId` for [parseResponsiveListItem] to key off and it returns
     * null for every one. Read here off the row's own `navigationEndpoint`
     * instead (the flex columns carry only the name and a subscriber count)
     * and pointed at the artist page rather than dropped.
     */
    private fun parseArtistRow(renderer: JsonObject?): ShelfItem? {
        if (renderer == null) return null
        val endpoint = renderer.o("navigationEndpoint").o("browseEndpoint")
        val pageType = endpoint.o("browseEndpointContextSupportedConfigs")
            .o("browseEndpointContextMusicConfig").s("pageType").orEmpty()
        if ("ARTIST" !in pageType) return null
        val browseId = endpoint.s("browseId") ?: return null

        val columns = renderer.a("flexColumns").orEmpty()
        val title = columns.getOrNull(0)
            .o("musicResponsiveListItemFlexColumnRenderer").o("text").runs()
        if (title.isBlank()) return null
        val subtitle = columns.getOrNull(1)
            .o("musicResponsiveListItemFlexColumnRenderer").o("text").runs()

        val thumbnails = renderer.o("thumbnail").o("musicThumbnailRenderer")
            .o("thumbnail").a("thumbnails")
        return ShelfItem(
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnails.best(),
            videoId = null,
            browseId = browseId,
        )
    }

    /** The artist / album pages a run list links out to, and their names. */
    private data class Credits(
        val artistId: String? = null,
        val artistName: String? = null,
        val albumId: String? = null,
        val albumName: String? = null,
        /** Every artist the runs link, joined — when more than one performs. */
        val artistLine: String? = null,
    )

    private fun creditsOf(runs: List<JsonElement>): Credits {
        var credits = Credits()
        val linkedNames = mutableListOf<String>()
        runs.forEach { run ->
            val browse = run.o("navigationEndpoint").o("browseEndpoint")
            val id = browse.s("browseId") ?: return@forEach
            val pageType = browse.o("browseEndpointContextSupportedConfigs")
                .o("browseEndpointContextMusicConfig").s("pageType").orEmpty()
            credits = when {
                "ARTIST" in pageType && (credits.artistId == null ||
                        (com.opentune.data.model.isPlaceholderArtist(credits.artistName) && !com.opentune.data.model.isPlaceholderArtist(run.s("text")))) ->
                    credits.copy(artistId = id, artistName = run.s("text"))
                "ALBUM" in pageType && credits.albumId == null ->
                    credits.copy(albumId = id, albumName = run.s("text"))
                else -> credits
            }
            // Every artist the row links, in order. The printed byline can
            // split them across separate segments, but the links always name
            // each performer — two or more make the fuller credit on their own.
            if ("ARTIST" in pageType) {
                val name = run.s("text")?.trim().orEmpty()
                if (name.isNotEmpty() && !com.opentune.data.model.isPlaceholderArtist(name) &&
                    linkedNames.none { it.equals(name, ignoreCase = true) }
                ) linkedNames += name
            }
        }
        return if (linkedNames.size > 1) credits.copy(artistLine = linkedNames.joinToString(", ")) else credits
    }

    /**
     * Who a release page is billed to, off its own header.
     *
     * An album or single doesn't repeat the credit on every track — it says
     * "Single • Dhanda Nyoliwala" once at the top and then lists bare titles,
     * so every row read on its own comes back as "Unknown artist". The header
     * is that missing credit, and carries the artist's browse id with it, so
     * the long-press menu can still open the artist page from those rows.
     *
     * Only releases, never playlists: a playlist's header names whoever put
     * it together, which is not what its tracks are by. Playlist rows carry
     * their own credits anyway.
     */
    private fun pageCredit(root: JsonElement): Credits {
        val header = HEADER_RENDERERS.firstNotNullOfOrNull {
            collectRenderers(root, it).firstOrNull()
        } ?: return Credits()
        // The current header hangs the artist off a strapline above the title;
        // the older one packs it into the subtitle, "Album • Artist • 2024".
        val lines = HEADER_CREDIT_LINES.map { header.o(it).a("runs").orEmpty() }
        // Split per line, not across them: the strapline and the subtitle are
        // separate sentences, and running them together would weld the artist
        // onto the word that says this is a release at all.
        val parts = lines.flatMap { line ->
            line.joinToString("") { it.s("text").orEmpty() }.split(" • ").map(String::trim)
        }
        if (parts.none { it.lowercase(Locale.ROOT) in RELEASE_WORDS }) return Credits()

        val credits = creditsOf(lines.flatten())
        if (credits.artistName?.isNotBlank() == true) return credits
        // An artist YouTube has no page for is named in the same line without
        // a link to follow, leaving the name as the only thing to go on.
        val name = parts.firstOrNull {
            it.isNotBlank() && it.lowercase(Locale.ROOT) !in TYPE_WORDS && !it.matches(TALLY) &&
                    !it.matches(YEAR) && !it.matches(DURATION)
        }
        return credits.copy(artistName = name)
    }

    /** How an album or playlist page bills itself, off its own header. */
    data class BrowseHeader(
        val title: String,
        /** The line under it — "Album • Artist • 2024", or a playlist's blurb. */
        val subtitle: String,
        val thumbnailUrl: String?,
    )

    /**
     * What a release or playlist page calls itself.
     *
     * Every other way into a detail page comes from a card that already carried
     * the name and the cover, so nothing used to have to ask. A YouTube Music
     * link tapped outside the app carries a browse id and nothing else — see
     * [com.opentune.playback.MusicLink] — and a page with a blank title
     * over a track list reads as the app having half-loaded.
     */
    fun parseBrowseHeader(root: JsonElement): BrowseHeader? {
        val header = HEADER_RENDERERS.firstNotNullOfOrNull {
            collectRenderers(root, it).firstOrNull()
        } ?: return null
        val title = header.o("title").runs()
        if (title.isBlank()) return null
        // Current headers split the artist and release details across these two
        // lines: the strapline has the artist, while the subtitle holds
        // "Album • 2024". Keep both; taking only the first silently loses the
        // release year on album pages. Older headers put everything in one of
        // the two lines, which is covered as well.
        val subtitle = HEADER_CREDIT_LINES
            .map { header.o(it).runs() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString(" • ")
        return BrowseHeader(
            title = title,
            subtitle = subtitle,
            // Header shapes drift — a cropped square here, a plain thumbnail
            // there — so the first image under the header is the cover.
            thumbnailUrl = collectRenderers(header, "musicThumbnailRenderer").firstOrNull()
                .o("thumbnail").a("thumbnails").best(),
        )
    }

    /**
     * The editorial blurb YouTube Music writes for a release or an artist —
     * "About the album" / "About the artist" on the web player.
     *
     * It arrives as its own shelf (`musicDescriptionShelfRenderer`) on a
     * current-layout page, but the field also turns up directly on the
     * header itself on some responses, so both are tried. Absent from a
     * playlist page — YouTube writes these for its own catalogue, not for
     * something a user put together — which is why callers only surface it
     * for [com.opentune.data.model.BrowseType.ALBUM] and
     * [com.opentune.data.model.BrowseType.ARTIST].
     */
    fun parseDescription(root: JsonElement): String? {
        val shelf = collectRenderers(root, "musicDescriptionShelfRenderer")
            .firstOrNull()?.o("description").runs()
        if (shelf.isNotBlank()) return shelf
        val onHeader = (HEADER_RENDERERS + "musicImmersiveHeaderRenderer")
            .firstNotNullOfOrNull { name ->
                collectRenderers(root, name).firstOrNull()
                    ?.o("description").runs().takeIf { it.isNotBlank() }
            }
        return onHeader
    }

    /**
     * The account header buried in the `account_menu` popup. Not every client
     * gets an `email` back — some return only the @handle — so whichever is
     * present is used as the secondary line.
     */
    fun parseAccount(response: JsonElement): Account? {
        val header = collectRenderers(response, "activeAccountHeaderRenderer").firstOrNull()
            ?: return null
        val name = header.o("accountName").runs()
        if (name.isBlank()) return null
        val email = header.o("email").runs()
            .ifBlank { header.o("email").s("simpleText").orEmpty() }
            .ifBlank { header.o("channelHandle").runs() }
        return Account(
            name = name,
            email = email,
            thumbnailUrl = header.o("accountPhoto").a("thumbnails").best(),
        )
    }

    /**
     * The channels a switcher response offers, in the order YouTube lists them.
     *
     * Read by scanning for `accountItem` rather than by walking a fixed path:
     * the two endpoints that produce this list ([Innertube.accountsList] and
     * [Innertube.accountSwitcher]) wrap the same item renderer in different
     * envelopes, and the wrapper is not the part worth agreeing on.
     *
     * The two tokens are likewise found by name anywhere inside the item. They
     * arrive as a list of single-key objects under `supportedTokens`, in no
     * promised order and alongside tokens meant for other purposes, so a
     * positional read of that list would be a guess about a structure Google
     * never said was ordered.
     *
     * An entry with neither token is dropped. There would be nothing to send
     * for it, and offering a channel that silently keeps the current one is
     * worse than not listing it.
     */
    fun parseAccountChannels(root: JsonElement): List<AccountChannel> =
        collectRenderers(root, "accountItem").mapNotNull { item ->
            val name = item.o("accountName").runs()
                .ifBlank { item.o("accountName").s("simpleText").orEmpty() }
            if (name.isBlank()) return@mapNotNull null
            val pageId = item.findString("pageId")
            // `<accountSyncId>||<sessionSyncId>`; only the first half names the
            // account, exactly as in the shell's own DATASYNC_ID.
            val dataSyncId = item.findString("datasyncIdToken")
                ?.substringBefore("||")
                ?.takeIf { it.isNotBlank() }
            if (pageId == null && dataSyncId == null) return@mapNotNull null
            AccountChannel(
                name = name,
                subtitle = item.o("channelHandle").runs()
                    .ifBlank { item.o("channelHandle").s("simpleText").orEmpty() }
                    .ifBlank { item.o("accountByline").runs() }
                    .ifBlank { item.o("accountByline").s("simpleText").orEmpty() },
                thumbnailUrl = item.o("accountPhoto").a("thumbnails").best(),
                pageId = pageId,
                dataSyncId = dataSyncId,
                activeOnWeb = (item["isSelected"] as? JsonPrimitive)?.content == "true",
            )
        }.distinctBy { it.key }

    /** The name of the mix a watch queue (`next` response) plays, as its queue panel shows it. */
    fun mixTitle(root: JsonElement): String? = collectRenderers(root, "playlistPanelRenderer").firstNotNullOfOrNull { panel ->
        (panel["title"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: panel.o("title").runs().takeIf { it.isNotBlank() }
    }

    /**
     * The rows of a watch queue, each with its other version when it has one.
     * YouTube Music lists a song that has both a catalogue track and a music
     * video once, as a wrapper holding the version it plays and the other
     * ("counterpart"), which its Song/Video switch flips to. Read as two rows,
     * both versions were queued, one straight after the other.
     */
    /** The account's listening history page (`FEmusic_history`), by its sections: "Today", "Yesterday"... */
    fun parseHistory(root: JsonElement): List<Pair<String, List<Song>>> =
        collectRenderers(root, "musicShelfRenderer").mapNotNull { shelf ->
            val title = shelf.o("title").runs().takeIf { it.isNotBlank() } ?: return@mapNotNull null
            title to collectRenderers(shelf, "musicResponsiveListItemRenderer").mapNotNull { parseResponsiveListItem(it) }.distinctBy { it.videoId }
        }

    private fun watchRows(root: JsonElement): List<Pair<JsonObject, JsonObject?>> {
        val out = mutableListOf<Pair<JsonObject, JsonObject?>>()
        fun walk(node: JsonElement) {
            when (node) {
                is JsonObject -> {
                    val wrapper = node["playlistPanelVideoWrapperRenderer"] as? JsonObject
                    val row = node["playlistPanelVideoRenderer"] as? JsonObject
                    if (wrapper != null) {
                        val primary = wrapper.o("primaryRenderer").o("playlistPanelVideoRenderer")
                        val other = wrapper.a("counterpart").orEmpty().firstNotNullOfOrNull {
                            (it as? JsonObject).o("counterpartRenderer").o("playlistPanelVideoRenderer")
                        }
                        if (primary != null) out += primary to other
                    }
                    if (row != null) out += row to null
                    node.forEach { (key, value) ->
                        if (key != "playlistPanelVideoWrapperRenderer" && key != "playlistPanelVideoRenderer") walk(value)
                    }
                }
                is JsonArray -> node.forEach(::walk)
                else -> Unit
            }
        }
        walk(root)
        return out
    }

    /**
     * Tracks of a watch queue (`next` response) — the AutoPlay radio mix. One
     * version of each song: the one YouTube Music would play, or with
     * [songsOnly] the catalogue track over its music video when it has one.
     */
    /**
     * What kind of upload [videoId] is, as a watch queue (`next` response) names it:
     * "MUSIC_VIDEO_TYPE_ATV" for an art track (the song over a still of its cover),
     * "MUSIC_VIDEO_TYPE_OMV" for an official music video, and so on. Null when the
     * queue doesn't list it, as itself or as another version's counterpart.
     */
    fun musicVideoType(root: JsonElement, videoId: String): String? =
        watchRows(root).asSequence()
            .flatMap { (primary, other) -> sequenceOf(primary, other) }
            .firstOrNull { it?.s("videoId") == videoId }
            ?.o("navigationEndpoint")?.o("watchEndpoint")?.o("watchEndpointMusicSupportedConfigs")
            ?.o("watchEndpointMusicConfig")?.s("musicVideoType")

    fun parseWatchQueue(root: JsonElement, songsOnly: Boolean = false, allVersions: Boolean = false): List<Song> {
        val out = LinkedHashMap<String, Song>()
        watchRows(root).forEach { (primary, other) ->
            val song = watchSong(primary) ?: return@forEach
            val alt = other?.let(::watchSong)
            // Looking a track up by its id: either version may be the one asked about.
            if (allVersions) {
                out.putIfAbsent(song.videoId, song)
                alt?.let { out.putIfAbsent(it.videoId, it) }
                return@forEach
            }
            val chosen = if (songsOnly && song.isVideo && alt != null && !alt.isVideo) alt else song
            if (alt != null && (alt.videoId in out)) return@forEach
            out.putIfAbsent(chosen.videoId, chosen)
        }
        return out.values.toList()
    }

    /**
     * Every artist the watch row for [videoId] links to, by the name each run shows (lower case):
     * "Pritam & KK" links both. A song's row carries only its first artist's id ([Song.artistId]);
     * this is how the others are opened at their own page rather than at a namesake's.
     */
    fun watchArtistLinks(root: JsonElement, videoId: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        watchRows(root).forEach { (primary, other) ->
            listOfNotNull(primary, other).filter { it.s("videoId") == videoId }.forEach { row ->
                (row.o("longBylineText").a("runs").orEmpty() + row.o("shortBylineText").a("runs").orEmpty()).forEach { run ->
                    val browse = run.o("navigationEndpoint").o("browseEndpoint")
                    val id = browse.s("browseId") ?: return@forEach
                    val pageType = browse.o("browseEndpointContextSupportedConfigs").o("browseEndpointContextMusicConfig").s("pageType").orEmpty()
                    val name = run.s("text")?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return@forEach
                    if ("ARTIST" in pageType) out.putIfAbsent(name, id)
                }
            }
        }
        return out
    }

    private fun watchSong(renderer: JsonObject): Song? {
        run {
            val videoId = renderer.s("videoId") ?: return null
            val title = renderer.o("title").runs()
            if (title.isBlank()) return null
            // The byline packs artist, views and likes into one run list; only
            // the leading runs before the first bullet are the credit.
            val bylineRuns = renderer.o("longBylineText").a("runs").orEmpty()
            val byline = bylineRuns.map { it.s("text").orEmpty() }
            val artist = byline.joinToString("").substringBefore("•").trim()
            val shortArtist = renderer.o("shortBylineText").runs().substringBefore("•").trim()
            // Those same runs link out to the artist and album pages, which is
            // how a track started from the queue knows where it came from.
            val credits = creditsOf(bylineRuns + renderer.o("shortBylineText").a("runs").orEmpty())
            return Song(
                videoId = videoId,
                title = title,
                artist = com.opentune.data.model.preferredArtist(artist, shortArtist, credits.artistName),
                thumbnailUrl = renderer.o("thumbnail").a("thumbnails").best(),
                durationText = renderer.o("lengthText").runs().takeIf { it.isNotBlank() },
                artistId = credits.artistId?.takeUnless { com.opentune.data.model.isPlaceholderArtist(credits.artistName) },
                albumId = credits.albumId,
                albumName = credits.albumName,
                // A catalogue track is credited "Artist • Album • Year"; the
                // matching music video is "Artist • 417M views • 2.4M likes".
                isVideo = byline.any { it.contains("views", ignoreCase = true) },
                isExplicit = renderer.hasExplicitBadge(),
            )
        }
    }

    /**
     * The account's own state for one track, read off the watch queue's row
     * menu: the thumbs rating, and the tokens that toggle library membership.
     *
     * Read from `next` rather than from anywhere cheaper because there is
     * nowhere cheaper — no endpoint answers "is this liked" on its own, and
     * library membership is only ever expressed as a pair of opaque tokens
     * attached to a rendered row. The queue's own entry for the track carries
     * both, so one call answers the whole menu.
     *
     * Scoped to [videoId]'s row: a watch queue is a list, and reading the
     * first `likeButtonRenderer` in the response would answer for whichever
     * track happened to be rendered first.
     */
    fun parseSongMenu(root: JsonElement, videoId: String): SongMenu? {
        val row = collectRenderers(root, "playlistPanelVideoRenderer")
            .firstOrNull { it.s("videoId") == videoId }
            ?: return null

        // Null, not INDIFFERENT, for anything this row doesn't actually say —
        // see [SongMenu.likeStatus]. A missing like button and a stated
        // "no rating" are different answers and must not collapse into one.
        val likeStatus = when (
            collectRenderers(row, "likeButtonRenderer").firstOrNull().s("likeStatus")
        ) {
            "LIKE" -> LikeStatus.LIKE
            "DISLIKE" -> LikeStatus.DISLIKE
            "INDIFFERENT" -> LikeStatus.INDIFFERENT
            else -> null
        }

        // A row's menu carries several toggles that all hang a feedback token
        // off the same endpoint — "Don't recommend this", "Remove from
        // history". Only the one wearing a library icon is this one, and
        // taking the first token that turned up meant reading a stranger's
        // state: its default icon isn't LIBRARY_ADD, so every song it matched
        // claimed to already be in the library.
        val toggle = collectRenderers(row, "toggleMenuServiceItemRenderer")
            .firstOrNull { it.feedbackToken("defaultServiceEndpoint") != null && it.isLibraryToggle }
        // A toggle states the action available *now* as its default and the
        // way back as its toggled half, so which icon leads also says whether
        // the track is in the library already.
        val defaultAdds = toggle.o("defaultIcon").s("iconType") == "LIBRARY_ADD"
        val defaultToken = toggle.feedbackToken("defaultServiceEndpoint")
        val toggledToken = toggle.feedbackToken("toggledServiceEndpoint")

        return SongMenu(
            likeStatus = likeStatus,
            inLibrary = toggle != null && !defaultAdds,
            addToLibraryToken = if (defaultAdds) defaultToken else toggledToken,
            removeFromLibraryToken = if (defaultAdds) toggledToken else defaultToken,
        )
    }

    private fun JsonElement?.feedbackToken(endpoint: String): String? =
        this.o(endpoint).o("feedbackEndpoint").s("feedbackToken")

    /**
     * Whether a toggle menu item is the library one, told by its icons rather
     * than by its label — the label is localised, the icon type never is.
     */
    private val JsonElement?.isLibraryToggle: Boolean
        get() = LIBRARY_ICONS.any {
            o("defaultIcon").s("iconType") == it || o("toggledIcon").s("iconType") == it
        }

    private val LIBRARY_ICONS = setOf("LIBRARY_ADD", "LIBRARY_REMOVE", "LIBRARY_SAVED")

    /**
     * Whether the album or playlist a browse response describes is in the
     * library, and the id that would change that — see [LibraryState].
     *
     * Both come off the page header, and both have to. A release's save control
     * is a [toggleButtonRenderer][isSaveToggle] wearing YouTube's bookmark
     * icons, *not* a like button: every track row on the page carries a
     * `likeButtonRenderer` aimed at its own `videoId` and the release carries
     * none at all, so reading a like button here answers for a track. Which is
     * how the first cut of this came back empty on every page — thirteen like
     * buttons on an album, every one of them a row's.
     *
     * The id is read from the header's *play* button, because it isn't the
     * browse id the page was fetched with: an `MPREb…` album is backed by an
     * `OLAK5uy_…` playlist, which the button names as a `watchPlaylistEndpoint`,
     * while a playlist page names its own raw id as a `watchEndpoint`. One of
     * the two answers for either kind of page.
     *
     * Scoped to the header rather than walked for, which matters more here than
     * it looks: an album page's "more from this artist" carousel is full of
     * *other* releases' playlist ids — a dozen of them, ahead of the header in
     * document order — so a page-wide walk would quietly save the wrong record.
     *
     * Null when the header has no save button to read: a continuation, a local
     * page, an auto-playlist, or a release YouTube marks unsaveable.
     */
    fun parseLibraryState(root: JsonElement): LibraryState? {
        val buttons = collectRenderers(root, "musicResponsiveHeaderRenderer")
            .firstOrNull()
            .a("buttons")
            .orEmpty()
        val save = buttons.firstNotNullOfOrNull { it.o("toggleButtonRenderer")?.takeIf { b -> b.isSaveToggle } }
            ?: return null
        if (save.s("isDisabled") == "true") return null
        // A play button states the release as a playlist, which is the one
        // thing on the page that names what saving would act on.
        val play = buttons.firstNotNullOfOrNull { it.o("musicPlayButtonRenderer").o("playNavigationEndpoint") }
        return LibraryState(
            playlistId = play.o("watchPlaylistEndpoint").s("playlistId")
                ?: play.o("watchEndpoint").s("playlistId")
                ?: return null,
            // The toggle carries the answer directly, rather than the
            // which-icon-leads reading a menu toggle needs: a button that is
            // *shown* toggled is one whose release is already saved.
            saved = save.s("isToggled") == "true",
        )
    }

    /**
     * Whether a header toggle is the save-to-library one rather than the
     * description's expander, told by its icons for the same reason
     * [isLibraryToggle] is: the label is localised, the icon type never is.
     *
     * Bookmarks, not the `LIBRARY_*` icons a track's menu uses — YouTube draws
     * the two actions differently even though they land in the same library.
     */
    private val JsonElement?.isSaveToggle: Boolean
        get() = o("defaultIcon").s("iconType") == "BOOKMARK_BORDER" ||
                o("toggledIcon").s("iconType") == "BOOKMARK"

    /**
     * Whether a playlist page is one the account *made*, rather than one it
     * merely saved — null when the response doesn't say either way.
     *
     * The library feed can't answer this. `FEmusic_liked_playlists` lists a
     * stranger's playlist this account saved in exactly the same shape as one
     * this account created (see [parseUserPlaylists]), which is how Rename and
     * Delete came to be offered on someone else's playlist. The page can
     * answer, and does so three ways over:
     *
     *  - An own playlist's header comes wrapped in
     *    `musicEditablePlaylistDetailHeaderRenderer` — YouTube's own words for
     *    "this belongs to whoever is asking".
     *  - Its header menu carries the Edit and Delete rows, read by icon rather
     *    than by label for the same reason [isSaveToggle] is.
     *  - Its header carries no save bookmark, and a saved playlist's always
     *    does: there is nothing to save a playlist already yours *into*. So a
     *    playlist header without one is this account's.
     *
     * Any one of the three is enough, because the two mistakes cost different
     * amounts. Reading "saved" as "own" puts a Delete button on a playlist the
     * account cannot delete; reading "own" as "saved" takes Rename and Delete
     * off the user's own playlist, which is a feature quietly vanishing. Three
     * readings rather than one so a layout change can only ever cause the
     * first, which the edit endpoint would refuse anyway.
     *
     * Only meaningful for a `VL…` playlist page — an album has a save bookmark
     * and no owner in this sense at all, and a continuation has no header.
     */
    fun parsePlaylistOwned(root: JsonElement): Boolean? {
        if (collectRenderers(root, "musicEditablePlaylistDetailHeaderRenderer").isNotEmpty()) {
            return true
        }
        // Scoped to the header, not walked for: every track row on the page
        // carries its own menu, and a row's "Remove from playlist" would
        // answer for the row rather than for the playlist.
        val header = collectRenderers(root, "musicResponsiveHeaderRenderer").firstOrNull()
            ?: return null
        if (collectRenderers(header, "menuNavigationItemRenderer")
                .any { it.o("icon").s("iconType") in OWNER_ICONS }
        ) {
            return true
        }
        return header.a("buttons").orEmpty().none { it.o("toggleButtonRenderer").isSaveToggle }
    }

    /** Header menu icons only the playlist's owner is offered. */
    private val OWNER_ICONS = setOf("DELETE", "EDIT")

    /**
     * Who can see a playlist the account owns, or null when the page doesn't
     * say. Only the owner's page states it, in the edit form that
     * `musicEditablePlaylistDetailHeaderRenderer` carries alongside the
     * header; anyone else's page has nothing to read it from.
     */
    fun parsePlaylistPrivacy(root: JsonElement): PlaylistPrivacy? =
        collectRenderers(root, "musicPlaylistEditHeaderRenderer").firstNotNullOfOrNull {
            PlaylistPrivacy.fromApi(it.s("privacy"))
        }

    /**
     * The playlists the account can be asked to add a track to.
     *
     * `FEmusic_liked_playlists` also carries the "New playlist" tile (no
     * browse id, so it never survives [parseLibraryItems]), the Liked Music
     * auto-playlist and YouTube's own generated mixes — none of which take an
     * edit.
     *
     * Filtered by exclusion rather than by requiring a `PL` prefix. Playlist
     * ids are not as regular as they look, and a list that quietly drops the
     * user's own playlist is worse than one that offers a playlist the edit
     * endpoint then refuses — which it reports, and which the picker surfaces.
     *
     * Whether a playlist is *owned* rather than merely saved isn't stated on
     * this feed at all, so it isn't decided here: this stays the permissive
     * list the picker wants, and [parsePlaylistOwned] is what rules a saved
     * playlist out of being renamed or deleted.
     */
    /**
     * Whether [browseId] is a playlist page that could take an edit at all:
     * not Liked Music, an album's playlist or one of YouTube's own mixes.
     * Says nothing about who owns it — see [parsePlaylistOwned].
     */
    fun isEditablePlaylist(browseId: String): Boolean =
        browseId.startsWith("VL") && NOT_EDITABLE.none { browseId.startsWith("VL$it") }

    fun parseUserPlaylists(root: JsonElement): List<UserPlaylist> =
        parseUserPlaylists(parseLibraryItems(root))

    fun parseUserPlaylists(items: List<ShelfItem>): List<UserPlaylist> =
        items.mapNotNull { item ->
            val browseId = item.browseId?.takeIf(::isEditablePlaylist) ?: return@mapNotNull null
            UserPlaylist(
                playlistId = browseId.removePrefix("VL"),
                title = item.title,
                subtitle = item.subtitle,
                thumbnailUrl = item.thumbnailUrl,
            )
        }

    /**
     * The cards of a shelf of music videos or live performances, or null if
     * the shelf is something else. Known by its cards rather than its title,
     * which comes in the listener's language: at least half of them are
     * videos to play, with no page to open (see [videoCard]).
     */
    private fun videoShelfItems(contents: List<JsonElement>): List<ShelfItem>? {
        if (contents.isEmpty()) return null
        val videos = contents.mapNotNull { videoCard(it.o("musicTwoRowItemRenderer")) }
        return videos.takeIf { it.isNotEmpty() && it.size * 2 >= contents.size }
    }

    /**
     * A card that's a video: it plays (no page to open) and YouTube draws it
     * wide, by the card's 16:9 hint or its widescreen frames, or calls it a
     * music video or an upload ([VIDEO_KINDS]). A card YouTube asks to be
     * drawn square is a song, whatever it is.
     */
    private fun videoCard(renderer: JsonObject?): ShelfItem? {
        if (renderer == null) return null
        val title = renderer.o("title").runs()
        if (title.isBlank()) return null
        val endpoint = renderer.o("navigationEndpoint")
        val browseId = endpoint.o("browseEndpoint").s("browseId")
        if (browseId != null && !browseId.startsWith("MPED")) return null
        val watch = endpoint.o("watchEndpoint")
        val videoId = watch.s("videoId") ?: browseId?.removePrefix("MPED") ?: return null
        val aspect = renderer.s("aspectRatio").orEmpty()
        if ("SQUARE" in aspect) return null
        val thumbnails = renderer.o("thumbnailRenderer").o("musicThumbnailRenderer").o("thumbnail").a("thumbnails")
        val kind = watch.o("watchEndpointMusicSupportedConfigs").o("watchEndpointMusicConfig").s("musicVideoType")
        if ("16_9" !in aspect && !thumbnails.isNotSquare() && kind !in VIDEO_KINDS) return null
        return ShelfItem(
            title = title,
            subtitle = renderer.o("subtitle").runs(),
            thumbnailUrl = thumbnails.widest(),
            videoId = videoId,
            browseId = null,
            explicit = renderer["subtitleBadges"].hasExplicitBadge() == true,
            video = true,
        )
    }

    private fun parseTwoRowItem(renderer: JsonObject?): ShelfItem? {
        if (renderer == null) return null
        val title = renderer.o("title").runs()
        if (title.isBlank()) return null
        val endpoint = renderer.o("navigationEndpoint")
        val browseId = endpoint.o("browseEndpoint").s("browseId")
        // History/"Listen again" cards for tracks YouTube never catalogued
        // as a proper Song carry no watchEndpoint at all — just a browseId
        // to a "non-music audio track page" prefixed MPED<videoId>. That's
        // the actual video id, not a real browsable page.
        val videoId = endpoint.o("watchEndpoint").s("videoId")
            ?: browseId?.takeIf { it.startsWith("MPED") }?.removePrefix("MPED")
        val resolvedBrowseId = browseId?.takeUnless { it.startsWith("MPED") }
        val thumbnails = renderer.o("thumbnailRenderer").o("musicThumbnailRenderer")
            .o("thumbnail").a("thumbnails")
        val subtitle = renderer.o("subtitle").runs()
        // A card with no browse target is a playable track, not an album,
        // playlist or artist; widescreen art on one of those means it's a
        // music-video upload rather than the catalogue track — drop it, same
        // as the equivalent check in parseResponsiveListItem.
        if (resolvedBrowseId == null && videoId != null && thumbnails.isNotSquare()) return null
        // An album/playlist billed as a video chart/compilation — "N videos"
        // in the subtitle, or "video" in the card's own title (e.g. "Daily
        // Top Music Videos") — is the same dead-end as in parseBrowseItem.
        // A plain track card is exempt: a song can legitimately be titled
        // "Video Games" without being a music-video upload.
        if (resolvedBrowseId != null &&
            !resolvedBrowseId.startsWith("VL") &&
            !resolvedBrowseId.startsWith("PL") &&
            !resolvedBrowseId.startsWith("MPRE") &&
            !resolvedBrowseId.startsWith("UC") &&
            (VIDEO_WORD.containsMatchIn(title) || VIDEO_WORD.containsMatchIn(subtitle))
        ) {
            return null
        }
        return ShelfItem(
            title = title,
            subtitle = subtitle,
            thumbnailUrl = thumbnails.best(),
            videoId = videoId,
            browseId = resolvedBrowseId,
            explicit = renderer["subtitleBadges"].hasExplicitBadge() == true,
        )
    }

    /**
     * The credit out of a shelf card's subtitle, which reads "Song • Chelsea
     * Wolfe" rather than just the artist — [parseTwoRowItem] keeps the whole
     * line because the card shows it as billed, but starting a radio off the
     * card and carrying that line into [Song.artist] would print the label
     * everywhere the field is read afterwards: the player, the mini player,
     * a shared link, a scrobble. Same split as [parseResponsiveListItem]'s
     * subtitle, so a "Song" or "Single" heading drops out the same way.
     */
    fun artistFromSubtitle(subtitle: String): String {
        val parts = subtitle.split(" • ").map(String::trim).filter { it.isNotBlank() }
        fun credit(part: String) = part.lowercase() !in TYPE_WORDS && !part.matches(TALLY) && !part.matches(DURATION)
        // Nothing but the kind of item, a length or a count ("Song", "Single • 3:20"): no artist,
        // rather than one called "Song".
        return parts.firstOrNull(::credit).orEmpty()
    }

    /**
     * Playlist-id prefixes nothing can be added to: `LM` is Liked Music (a
     * song joins it by being liked), `SE` is Episodes for Later, `RD` is a
     * generated radio mix, and `OLAK`/`MPRE` are albums wearing a playlist id.
     */
    private val NOT_EDITABLE = listOf("LM", "SE", "RD", "OLAK", "MPRE")

    /** YouTube nests this badge differently across search, album and queue renderers. */
    private fun JsonElement?.hasExplicitBadge(): Boolean? =
        true.takeIf {
            when (this) {
                is JsonPrimitive -> contentOrNull == "MUSIC_EXPLICIT_BADGE"
                is JsonArray -> any { it.hasExplicitBadge() == true }
                is JsonObject -> values.any { it.hasExplicitBadge() == true }
                null -> false
            }
        }

    private val DURATION = Regex("""\d+:\d{2}""")
    private val YEAR = Regex("""\d{4}""")
    /** A number and nothing else: "109K", "1.2M", "8,412". */
    private val BARE_COUNT = Regex("""[\d.,]+\s*[KMB]?""", RegexOption.IGNORE_CASE)
    /**
     * A counted quantity rather than a name — "12.4M plays", "13 songs",
     * "1 hour, 4 minutes". Deliberately narrow: it has to leave "21 Savage"
     * and "50 Cent" alone, so a number only disqualifies a segment when it is
     * counting one of the words YouTube counts with.
     */
    private val TALLY = Regex(
        """[\d.,]+\s*[KMB]?\s+(plays|views|likes|songs|tracks|subscribers|""" +
                """hours?|hrs?|minutes?|mins?|seconds?|secs?)\b.*""",
        RegexOption.IGNORE_CASE,
    )
    /** Header words that mark a page as a release, whose rows share its credit. */
    private val RELEASE_WORDS = setOf("album", "single", "ep")
    private val HEADER_RENDERERS = listOf(
        "musicResponsiveHeaderRenderer",
        "musicDetailHeaderRenderer",
    )
    /** Header lines that name the artist, in either header shape. */
    private val HEADER_CREDIT_LINES = listOf("straplineTextOne", "subtitle")
    private const val EPISODE_TYPE = "MUSIC_VIDEO_TYPE_PODCAST_EPISODE"
    private val TYPE_WORDS = setOf(
        "song", "video", "album", "single", "ep", "artist",
        "playlist", "podcast", "episode",
    )
    /**
     * Flags a browse card as video content: "50 videos" in a subtitle
     * (instead of "50 songs"), or the word right in a title like
     * "Daily Top Music Videos".
     */
    private val VIDEO_WORD = Regex("""\bvideos?\b""", RegexOption.IGNORE_CASE)

    /** YouTube Music's kinds of video that aren't the catalogue track: an official music video, an upload. */
    private val VIDEO_KINDS = setOf("MUSIC_VIDEO_TYPE_OMV", "MUSIC_VIDEO_TYPE_UGC")
}

// ---- Tiny JSON navigation helpers (null-safe, never throw) ------------------

private fun JsonElement?.o(key: String): JsonObject? =
    (this as? JsonObject)?.get(key) as? JsonObject

private fun JsonElement?.a(key: String): JsonArray? =
    (this as? JsonObject)?.get(key) as? JsonArray

private fun JsonElement?.s(key: String): String? =
    ((this as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull

/**
 * The first string under [key] anywhere in the subtree, by name rather than by
 * path — for a value whose position is not promised. See [InnertubeParser.parseAccountChannels].
 */
private fun JsonElement?.findString(key: String): String? = when (this) {
    is JsonObject -> {
        (this[key] as? JsonPrimitive)?.contentOrNull
            ?: values.firstNotNullOfOrNull { it.findString(key) }
    }
    is JsonArray -> firstNotNullOfOrNull { it.findString(key) }
    else -> null
}

private fun JsonElement?.runs(): String =
    this.a("runs")?.joinToString("") { it.s("text").orEmpty() }.orEmpty()

/** The first run's text alone — for a field that is a count or a label, never a sentence. */
private fun JsonElement?.firstRunText(): String? =
    this.a("runs")?.firstOrNull().s("text")

/**
 * Last thumbnail is the largest, taken exactly as offered.
 *
 * This used to rewrite the size hint up to 544px on the way past, on the
 * reasoning that YouTube will serve any size asked for and bigger is better.
 * It is, for the one image drawn full-screen — and it is wasteful for every
 * other, which is most of them: YouTube offers a search row's cover at 120px
 * for 7.8kB and will happily serve the same cover at 544px for 84kB, to fill
 * a square the size of a fingertip.
 *
 * So the size is now decided where the image is drawn rather than here, by
 * [com.opentune.data.model.artworkAt] — which trades up just as freely
 * as it trades down, and is what the player calls.
 */
private fun JsonArray?.best(): String? = this?.lastOrNull().s("url")

/**
 * A video card's frame: the biggest of its widescreen thumbnails, else [best].
 * YouTube offers its 1280x720 `hq720` frame signed down to 800x450; without
 * the signature the same address is the full frame.
 */
private fun JsonArray?.widest(): String? {
    val wide = this.orEmpty().filter { t ->
        val w = t.s("width")?.toDoubleOrNull() ?: return@filter false
        val h = t.s("height")?.toDoubleOrNull() ?: return@filter false
        h > 0 && w / h >= 1.3
    }.maxByOrNull { it.s("width")?.toDoubleOrNull() ?: 0.0 }.s("url") ?: return best()
    return if (HQ720.matches(wide)) wide.substringBefore('?') else wide
}

private val HQ720 = Regex("""https://i\d?\.ytimg\.com/vi/[\w-]+/hq720\.jpg(\?.*)?""")

/**
 * Catalogue art is always square; a music-video upload's thumbnail is
 * widescreen. Missing dimensions default to "square" so a row is never
 * dropped just because the field wasn't present.
 */
private fun JsonArray?.isNotSquare(): Boolean {
    val last = this?.lastOrNull()
    val width = last.s("width")?.toDoubleOrNull() ?: return false
    val height = last.s("height")?.toDoubleOrNull() ?: return false
    if (width <= 0 || height <= 0) return false
    return width / height !in 0.85..1.15
}

/** A YouTube or YouTube Music link, resolved: see [InnertubeParser.parseResolvedUrl]. */
sealed interface ResolvedLink {
    data class Page(val browseId: String) : ResolvedLink
    data class Track(val videoId: String) : ResolvedLink
}
