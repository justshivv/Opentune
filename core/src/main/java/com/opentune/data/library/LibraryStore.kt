package com.opentune.data.library

import android.content.Context
import com.opentune.data.DebugLog as Log
import com.opentune.data.account.AccountStore
import com.opentune.data.innertube.Innertube
import com.opentune.data.isYouTubeId
import com.opentune.data.model.LikeStatus
import com.opentune.data.model.PlaylistPrivacy
import com.opentune.data.model.Song
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement


/**
 * The singers a name owns: "Daddy Yankee & Luis Fonsi" holds two, "Ariana
 * Grande feat. Zedd" holds a guest, and a plain name holds one. Everything a
 * name says besides its singers is kept in with them, so "Made famous by Black
 * eyed peas" is one act of its own and not the peas.
 */
internal fun actParts(artist: String): List<String> {
    val parts = ArrayList<String>()
    val singer = StringBuilder()
    actWords(artist).forEach { word ->
        if (word in guests) {
            if (singer.isNotEmpty()) parts += singer.toString()
            singer.setLength(0)
        } else {
            singer.append(word)
        }
    }
    if (singer.isNotEmpty()) parts += singer.toString()
    return parts
}

/**
 * True when Amazon's and YouTube Music's names for a song read as the same act,
 * which they do only when what one names beyond the other is no more than an
 * article or a further singer: "The Black Eyed Peas" and "Black Eyed Peas",
 * "Daddy Yankee & Luis Fonsi" and "Luis Fonsi", "P!nk" and "Pink" are each one
 * act. A name carrying any other word of its own is another act — "LMFAO" and
 * "The True Star", or "Made famous by Black eyed peas" for the peas — which is
 * how a cover or a karaoke take is kept from standing in for the song.
 */
internal fun sameArtist(one: String, other: String): Boolean {
    // Names are the same act only when they run out of things to say: the words
    // left over on the longer one may be an article or a second singer, never
    // anything else the name adds on its own — "Made famous by Black eyed peas"
    // says it is copying the peas, so it is some other act however it reads.
    // The marks a letter wears are not part of the name it spells: "Beyoncé"
    // and "Beyonce" are one act's name written twice, so the words are
    // compared without them.
    val mine = actParts(one).map(::unaccented)
    val theirs = actParts(other).map(::unaccented)
    if (mine.isEmpty() || theirs.isEmpty()) return false
    return mine.any { it in theirs } || aLetterOrTwoLeftOut(mine, theirs)
}

/**
 * True when one name is the other with a letter or two left out, as "pnk" is
 * "pink" and "keha" is "kesha": a name written differently, not another act. A
 * letter changed rather than left out is a different name — "REMONES" for
 * "Ramones" is the karaoke act that stood in for two plays — so it never counts.
 */
private fun aLetterOrTwoLeftOut(one: List<String>, other: List<String>): Boolean {
    val longest = maxOf(one.maxOf { it.length }, other.maxOf { it.length })
    // Three letters or fewer are too few to lose one and still be the same name.
    if (longest < 4) return false
    val room = if (longest <= 8) 1 else 2
    return one.any { mine -> other.any { theirs -> leftOut(mine, theirs, room) } }
}

/** True when one name is the other with no more than [room] of its letters left out. */
private fun leftOut(one: String, other: String, room: Int): Boolean {
    val fewer = if (one.length <= other.length) one else other
    val more = if (one.length <= other.length) other else one
    if (more.length - fewer.length > room) return false
    var at = 0
    for (letter in more) if (at < fewer.length && fewer[at] == letter) at++
    return at == fewer.length
}

/**
 * The songs already here, as an import looks them up: a song under the same
 * title and by an act whose name reads the same is one it already has, however
 * differently the two services name the video.
 */
internal class SongNames(songs: List<SongRef> = emptyList()) {
    private val byTitle = HashMap<String, MutableList<String>>()

    init {
        songs.forEach { add(it) }
    }

    fun add(song: SongRef) {
        byTitle.getOrPut(songTitle(song.title)) { mutableListOf() } += song.artist
    }

    fun add(song: Song) = add(SongRef.of(song))

    /** True when [title] is here, sung by [artist] — or by anyone, when nobody is named. */
    fun holds(title: String, artist: String): Boolean {
        val singers = byTitle[songTitle(title)] ?: return false
        return artist.isBlank() || singers.any { sameArtist(artist, it) }
    }
}

/** The words that say a name holds a further singer: a featuring or a duet. */
private val guests = setOf("feat", "ft", "featuring", "with", "and", "duet", "vs", "x")

/** A track as stored on the device: enough to show it and play it again. */
@Serializable
data class SongRef(
    val videoId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String? = null,
    val durationText: String? = null,
    val albumName: String? = null,
    /** YouTube Music's "E" mark; null for songs saved before it was kept. */
    val explicit: Boolean? = null,
    /**
     * In a playlist linked to YouTube Music, this entry's id there, which
     * removing or moving it takes; null until YouTube Music has said, and
     * everywhere else. Never copied from a [Song], whose own one names a
     * slot in some other playlist.
     */
    val setVideoId: String? = null,
    /**
     * When the song was liked, in epoch milliseconds, for songs in Liked:
     * the library is shown newest-first by it, so the order lives in the
     * songs themselves and no sync or merge can scramble it. Zero for
     * songs saved before it was kept, and everywhere outside Liked.
     */
    val likedAt: Long = 0,
    /**
     * When the song was added to a Spotify list, in epoch milliseconds, for
     * songs in a playlist kept from Spotify: the list is shown newest-first
     * by it, so the order lives in the songs themselves and no sync can
     * scramble it. Zero when Spotify didn't say, and everywhere else.
     */
    val addedAt: Long = 0,
) {
    fun toSong(): Song {
        // A song taken from storage shows the fullest credit the book
        // knows for it, even before its stored credit itself is healed.
        val fuller = com.opentune.data.model.fullerArtist(artist, LibraryStore.artistLine(videoId))
        return Song(videoId, title, fuller ?: artist, thumbnailUrl, durationText, albumName = albumName, isExplicit = explicit)
    }

    companion object {
        fun of(song: Song) = SongRef(song.videoId, song.title, song.artist, song.thumbnailUrl, song.durationText, song.albumName, song.isExplicit)
    }
}

@Serializable
data class LocalPlaylist(
    val id: String,
    val name: String,
    val songs: List<SongRef> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
    /**
     * The copy on YouTube Music this playlist is kept in step with (its id,
     * no `VL`); null for one that lives only on this phone, or whose copy
     * hasn't been made yet. See [PlaylistSync].
     */
    val remoteId: String? = null,
    /** Who can see the copy on YouTube Music; null when there isn't meant to be one. */
    val privacy: PlaylistPrivacy? = null,
    /** The account (its email) the copy on YouTube Music was made in; null when not known. */
    val account: String? = null,
    /**
     * The Spotify playlist this one is a copy of (its id, or
     * [com.opentune.data.spotify.SpotifyLibrary.LIKED_ID]); null for every
     * other. Its songs are replaced when Spotify's change. See [com.opentune.data.spotify.SpotifySync].
     */
    val spotifyId: String? = null,
    /** Spotify's version of it when last brought over, so an unchanged one isn't read again. */
    val spotifyRevision: String? = null,
    /** Spotify's cover for it. */
    val coverUrl: String? = null,
) {
    /** Kept in step with YouTube Music, or waiting for its copy to be made there. */
    val synced: Boolean get() = remoteId != null || privacy != null
}

/** An album or playlist from YouTube Music saved to the library with its heart. */
@Serializable
data class SavedList(
    val browseId: String,
    val title: String,
    val subtitle: String = "",
    val thumbnailUrl: String? = null,
    val savedAt: Long = System.currentTimeMillis(),
)

@Serializable
internal data class LibraryDocument(
    val liked: List<SongRef> = emptyList(),
    val playlists: List<LocalPlaylist> = emptyList(),
    /** Songs marked "Dislike": kept out of autoplay. */
    val disliked: Set<String> = emptySet(),
    /** Albums and playlists saved with their heart, newest first. */
    val savedLists: List<SavedList> = emptyList(),
    /** "Not interested": kept out of suggestions, newest first. */
    val hiddenSongs: List<HiddenSong> = emptyList(),
    /** "Don't play [artist]": their songs kept out of suggestions, newest first. */
    val hiddenArtists: List<HiddenArtist> = emptyList(),
    /** Lists that fill themselves from rules; see [SmartPlaylists]. */
    val smartPlaylists: List<SmartPlaylist> = emptyList(),
    /**
     * The fullest artist credit known for a song, by id. Every stored list
     * widens it and is healed from it, so a fuller credit learned anywhere
     * shows everywhere.
     */
    val artistLines: Map<String, String> = emptyMap(),
    /** The account the liked sync last ran for; null before the first run. */
    val likedSyncOwner: String? = null,
    /** The liked ids this phone and YouTube Music last agreed on. */
    val likedSyncedIds: Set<String> = emptySet(),
)

/**
 * Liked songs and playlists made in the app, kept on the device. Liking also
 * rates the track on YouTube Music when signed in, so likes follow the
 * account too, and a playlist can be linked to a copy on YouTube Music that
 * every change here is passed on to (see [PlaylistSync]).
 */
object LibraryStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val doc = MutableStateFlow(LibraryDocument())

    private val _liked = MutableStateFlow<List<SongRef>>(emptyList())
    /** Newest like first. */
    val liked: StateFlow<List<SongRef>> = _liked.asStateFlow()

    private val _ready = MutableStateFlow(false)
    /**
     * True once the stored library has been read at startup. Before that,
     * an empty list can mean "not read yet" rather than "nothing there",
     * so a page can show a skeleton instead of an empty state.
     */
    val ready: StateFlow<Boolean> = _ready.asStateFlow()

    private val _playlists = MutableStateFlow<List<LocalPlaylist>>(emptyList())
    val playlists: StateFlow<List<LocalPlaylist>> = _playlists.asStateFlow()

    private val _savedLists = MutableStateFlow<List<SavedList>>(emptyList())
    /** Albums and playlists saved with their heart, newest first. */
    val savedLists: StateFlow<List<SavedList>> = _savedLists.asStateFlow()

    private val _disliked = MutableStateFlow<Set<String>>(emptySet())
    /** The videoIds marked "Dislike". */
    val disliked: StateFlow<Set<String>> = _disliked.asStateFlow()

    private val _smart = MutableStateFlow<List<SmartPlaylist>>(emptyList())
    /** Smart playlists, newest first. */
    val smartPlaylists: StateFlow<List<SmartPlaylist>> = _smart.asStateFlow()

    fun smartPlaylist(id: String): SmartPlaylist? = _smart.value.firstOrNull { it.id == id }

    /** A new smart playlist; returns its id. */
    fun createSmartPlaylist(name: String, rules: SmartRules): String {
        val id = UUID.randomUUID().toString()
        update { d -> d.copy(smartPlaylists = listOf(SmartPlaylist(id, name.trim().ifEmpty { "Smart playlist" }, rules)) + d.smartPlaylists) }
        return id
    }

    fun updateSmartPlaylist(id: String, name: String, rules: SmartRules) = update { d ->
        d.copy(smartPlaylists = d.smartPlaylists.map { if (it.id == id) it.copy(name = name.trim().ifEmpty { it.name }, rules = rules) else it })
    }

    fun deleteSmartPlaylist(id: String) = update { d -> d.copy(smartPlaylists = d.smartPlaylists.filterNot { it.id == id }) }

    private val _hidden = MutableStateFlow(HiddenList.EMPTY)
    /** Songs and artists kept out of autoplay, radio, smart shuffle and Home's picks. */
    val hidden: StateFlow<HiddenList> = _hidden.asStateFlow()

    /** Keeps [song] out of suggestions; undone with [unhideSong]. */
    fun hideSong(song: Song): HiddenSong {
        val entry = HiddenSong(song.videoId, song.title, song.artist, song.thumbnailUrl, System.currentTimeMillis())
        update { d -> d.copy(hiddenSongs = listOf(entry) + d.hiddenSongs.filterNot { it.videoId == song.videoId }) }
        return entry
    }

    fun unhideSong(videoId: String) = update { d -> d.copy(hiddenSongs = d.hiddenSongs.filterNot { it.videoId == videoId }) }

    /**
     * Keeps every song by [song]'s first credited artist out of suggestions;
     * null when the song names no artist. Undone with [unhideArtist].
     */
    fun hideArtist(song: Song): HiddenArtist? {
        val name = HiddenList.mainArtist(song.artist).takeIf { it.isNotBlank() } ?: return null
        val entry = HiddenArtist(name, song.artistId, System.currentTimeMillis())
        update { d -> d.copy(hiddenArtists = listOf(entry) + d.hiddenArtists.filterNot { it.key == entry.key }) }
        return entry
    }

    fun unhideArtist(key: String) = update { d -> d.copy(hiddenArtists = d.hiddenArtists.filterNot { it.key == key }) }

    fun isSaved(browseId: String): Boolean = _savedLists.value.any { it.browseId == browseId }

    /** Saves [list] to the library, or with [saved] false takes it out. */
    fun setSaved(list: SavedList, saved: Boolean) = update { d ->
        val rest = d.savedLists.filterNot { it.browseId == list.browseId }
        d.copy(savedLists = if (saved) listOf(list.copy(savedAt = System.currentTimeMillis())) + rest else rest)
    }

    private var saved: com.opentune.data.SavedFile? = null

    @OptIn(FlowPreview::class)
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        val f = com.opentune.data.SavedFile(File(context.filesDir, "library.json"), "LibraryStore").also { saved = it }
        // A library that won't read is kept aside, never saved over with an empty one.
        synchronized(credited) { credited.clear() }
        publish(f.read(LibraryDocument()) { json.decodeFromString(LibraryDocument.serializer(), it) }.withoutSingleNameLines())
        _ready.value = true
        scope.launch {
            doc.drop(1).onEach { f.dirty = true }.debounce(800).collect { d ->
                runCatching { f.write(json.encodeToString(LibraryDocument.serializer(), d)) }
                    .onFailure { Log.w("LibraryStore", "Couldn't save the library", it) }
            }
        }
    }

    /** Saves at once a change still waiting for its save: the app is leaving the screen or closing. */
    fun flush() { saved?.flushIfDirty { json.encodeToString(LibraryDocument.serializer(), doc.value) } }

    private var pushedLines: Map<String, String> = emptyMap()

    private fun publish(raw: LibraryDocument) {
        val d = healCredits(raw)
        doc.value = d
        // Newest like first, always: the order is read off the songs' own
        // like times, never off where a write happened to leave them.
        _liked.value = d.liked.sortedByDescending { it.likedAt }
        _playlists.value = d.playlists
        _savedLists.value = d.savedLists
        _hidden.value = HiddenList(d.hiddenSongs, d.hiddenArtists)
        _disliked.value = d.disliked
        _smart.value = d.smartPlaylists
        // The covers of saved albums and playlists, and Spotify's for its playlists, too: the
        // library lists them offline, and they're no song's in it.
        LibraryArtwork.keep(d.liked.map { it.thumbnailUrl } + d.playlists.flatMap { p -> p.songs.map { it.thumbnailUrl } } +
            d.savedLists.map { it.thumbnailUrl } + d.playlists.map { it.coverUrl })
        // The other stores heal from the same book, whenever it grows.
        if (d.artistLines != pushedLines) {
            pushedLines = d.artistLines
            com.opentune.data.history.History.applyArtistLines(d.artistLines)
            com.opentune.data.download.Downloads.applyArtistLines(d.artistLines)
        }
    }

    /**
     * Heals every stored credit from the fullest known lines, learning the
     * lines from the document itself first: a fuller credit stored anywhere
     * — a sync, a fresh add — widens the same song in every other list.
     */
    private fun healCredits(d: LibraryDocument): LibraryDocument = synchronized(credited) { healCreditsSince(d, credited) }

    /** Song credits already learned from, as "id\u0000artist", so each publish reads only what's new. */
    private val credited = HashSet<String>()

    /** The fullest artist credit known for [videoId], when any list has named one. */
    fun artistLine(videoId: String): String? = doc.value.artistLines[videoId]

    /** The fullest artist credits known, by song id. */
    fun artistLines(): Map<String, String> = doc.value.artistLines

    /**
     * Learns fuller credits seen outside the library (a play, the account's
     * history). Whatever they widen is healed across the library, the
     * listening history and the downloads by the next publish.
     */
    fun learnArtistLines(lines: Map<String, String>) {
        if (lines.isEmpty()) return
        if (widestArtistLines(doc.value.artistLines, lines.toList()) == doc.value.artistLines) return
        update { d -> d.copy(artistLines = widestArtistLines(d.artistLines, lines.toList())) }
    }

    // Locked: the playlist sync writes back from its own thread.
    @Synchronized
    private fun update(t: (LibraryDocument) -> LibraryDocument) = publish(t(doc.value))

    fun isLiked(videoId: String): Boolean = _liked.value.any { it.videoId == videoId }

    fun isDisliked(videoId: String): Boolean = videoId in doc.value.disliked

    /**
     * Marks [song] as one not to hear again: it's taken out of Liked, kept out
     * of autoplay from now on, and rated down on YouTube Music when signed in.
     */
    fun dislike(song: Song) {
        update { d -> d.copy(liked = d.liked.filterNot { it.videoId == song.videoId }, disliked = d.disliked + song.videoId) }
        if (AccountStore.signedIn.value && !song.videoId.startsWith("local:")) {
            scope.launch {
                runCatching { Innertube.rate(song.videoId, LikeStatus.DISLIKE) }
                    .onFailure { Log.w("LibraryStore", "Couldn't rate ${song.videoId} down on YouTube Music", it) }
            }
        }
    }

    /**
     * Adds [songs] to Liked here in one go, newest first, without rating each
     * one on YouTube Music: these are an import's songs, not hearts tapped one
     * by one. The next liked sync carries them over to the account.
     *
     * A song already liked under its name stays as it is, even when the find
     * landed on another video of it, so a repeat import adds nothing.
     *
     * @return how many of [songs] were new.
     */
    @Synchronized
    fun addLiked(songs: List<Song>): Int {
        if (songs.isEmpty()) return 0
        var added = 0
        update { d ->
            val have = d.liked.mapTo(HashSet()) { it.videoId }
            val named = SongNames(d.liked)
            val fresh = songs.filter { song ->
                if (song.videoId in have || named.holds(song.title, song.artist)) {
                    false
                } else {
                    named.add(song)
                    true
                }
            }
            if (fresh.isEmpty()) return@update d
            added = fresh.size
            val ids = fresh.mapTo(HashSet()) { it.videoId }
            d.copy(liked = fresh.asReversed().map(SongRef::of) + d.liked, disliked = d.disliked - ids)
        }
        return added
    }

    fun setLiked(song: Song, liked: Boolean) {
        update { d ->
            val rest = d.liked.filterNot { it.videoId == song.videoId }
            d.copy(liked = if (liked) listOf(SongRef.of(song).copy(likedAt = System.currentTimeMillis())) + rest else rest, disliked = if (liked) d.disliked - song.videoId else d.disliked)
        }
        tellOfLike(song, liked)
        // Songs only: an episode or a chapter can be hours long.
        if (liked && com.opentune.data.settings.AppSettings.playback.value.downloadOnLike && !com.opentune.data.download.spokenDownload(song.videoId)) {
            appContext?.let { com.opentune.data.download.Downloads.enqueue(it, song) }
        }
    }

    /**
     * [setLiked] for many songs in one write, each new like going in ahead of the one before. One
     * by one, each wrote out the whole library's lists again: hundreds held the app up.
     */
    @Synchronized
    fun setLiked(songs: List<Song>, liked: Boolean) {
        val each = songs.distinctBy { it.videoId }
        if (each.isEmpty()) return
        val ids = each.mapTo(HashSet()) { it.videoId }
        update { d ->
            val rest = d.liked.filterNot { it.videoId in ids }
            val now = System.currentTimeMillis()
            // Liked shows the latest first by its time, so each gets its own.
            val fresh = if (liked) each.mapIndexed { i, song -> SongRef.of(song).copy(likedAt = now - (each.lastIndex - i)) }.asReversed() else emptyList()
            d.copy(liked = fresh + rest, disliked = if (liked) d.disliked - ids else d.disliked)
        }
        each.forEach { tellOfLike(it, liked) }
        if (liked && com.opentune.data.settings.AppSettings.playback.value.downloadOnLike) {
            val songsOnly = each.filterNot { com.opentune.data.download.spokenDownload(it.videoId) }
            appContext?.let { com.opentune.data.download.Downloads.enqueueAll(it, songsOnly) }
        }
    }

    /** Ratings on their way to YouTube Music at once; more waited in line ahead of the song playing's own requests. */
    private val rating = kotlinx.coroutines.sync.Semaphore(2)

    /** Passes a like made or taken back here on to YouTube Music and Spotify, where they're connected. */
    private fun tellOfLike(song: Song, liked: Boolean) {
        if (AccountStore.signedIn.value && !song.videoId.startsWith("local:")) {
            scope.launch {
                runCatching { rating.withPermit { Innertube.rate(song.videoId, if (liked) LikeStatus.LIKE else LikeStatus.INDIFFERENT) } }
                    .onFailure { Log.w("LibraryStore", "Couldn't rate ${song.videoId} on YouTube Music", it) }
            }
        }
        // And in Spotify's Liked Songs, when Spotify is connected.
        com.opentune.data.spotify.SpotifyLikes.liked(song, liked)
    }

    /** Songs [removeLikesUndoably] took out of Liked Music, and where each one was. */
    class RemovedLikes internal constructor(internal val places: List<Pair<Int, SongRef>>, internal val token: Long)

    /**
     * Takes the songs [ids] out of Liked Music here at once, and on YouTube Music and Spotify
     * only once [UNDO_MS] has passed without [undoRemoveLikes].
     */
    @Synchronized
    fun removeLikesUndoably(ids: Set<String>): RemovedLikes? {
        val places = doc.value.liked.withIndex().filter { it.value.videoId in ids }.map { it.index to it.value }
        if (places.isEmpty()) return null
        update { d -> d.copy(liked = d.liked.filterNot { it.videoId in ids }) }
        val removed = RemovedLikes(places, ++removals)
        waiting[removed.token] = scope.launch {
            kotlinx.coroutines.delay(UNDO_MS)
            synchronized(this@LibraryStore) {
                if (waiting.remove(removed.token) == null) return@launch
                // One liked again by hand meanwhile stays liked there too.
                places.forEach { (_, song) -> if (doc.value.liked.none { it.videoId == song.videoId }) tellOfLike(song.toSong(), false) }
            }
        }
        return removed
    }

    /** Puts [removed] back where they were. Called late, they were already unliked elsewhere, so they're liked there again. */
    @Synchronized
    fun undoRemoveLikes(removed: RemovedLikes) {
        update { d ->
            val liked = d.liked.toMutableList()
            removed.places.forEach { (at, song) -> if (liked.none { it.videoId == song.videoId }) liked.add(at.coerceAtMost(liked.size), song) }
            d.copy(liked = liked)
        }
        val held = waiting.remove(removed.token)
        held?.cancel()
        if (held == null) removed.places.forEach { (_, song) -> tellOfLike(song.toSong(), true) }
    }

    // Every change to a playlist below is made here at once and, for one kept
    // in step with YouTube Music, queued to be made there too (see
    // [PlaylistSync]). Each is one locked step, change and queueing both, so
    // the sync never sees a change it wasn't also handed, or the reverse.

    /**
     * A new playlist; with [privacy], also made on YouTube Music with that
     * privacy and kept in step with it from then on.
     */
    @Synchronized
    fun createPlaylist(name: String, first: Song? = null, privacy: PlaylistPrivacy? = null): String {
        val id = UUID.randomUUID().toString()
        val p = LocalPlaylist(id, name.trim().ifEmpty { "New playlist" }, listOfNotNull(first?.let(SongRef::of)), privacy = privacy)
        update { it.copy(playlists = listOf(p) + it.playlists) }
        if (privacy != null) PlaylistSync.enqueue(PlaylistEdit(PlaylistEdit.Kind.CREATE, id))
        return id
    }

    /** Makes a YouTube Music copy of a playlist that so far lived only here, songs and all, and links the two. */
    @Synchronized
    fun saveToAccount(id: String, privacy: PlaylistPrivacy) {
        if (playlist(id)?.synced != false) return
        editPlaylist(id) { it.copy(privacy = privacy) }
        PlaylistSync.enqueue(PlaylistEdit(PlaylistEdit.Kind.CREATE, id))
    }

    /**
     * Adds [songs] in order, skipping any already there; one write for the lot.
     *
     * @return how many of [songs] the playlist took: none for a playlist kept in
     * step with Spotify, which refuses them, so a caller counting what it brought
     * over says what landed rather than what it offered.
     */
    @Synchronized
    fun addAllToPlaylist(id: String, songs: List<Song>): Int {
        if (playlist(id)?.spotifyId != null) {
            com.opentune.data.Pills.info("Edit this playlist in Spotify")
            return 0
        }
        var added = emptyList<SongRef>()
        editPlaylist(id) { p ->
            val have = p.songs.mapTo(HashSet()) { it.videoId }
            added = songs.filter { have.add(it.videoId) }.map(SongRef::of)
            p.copy(songs = p.songs + added)
        }
        mirror(id) { remote -> PlaylistEdit(PlaylistEdit.Kind.ADD, id, remote, videoIds = added.map { it.videoId }.filter(::isYouTubeId)) }
        return added.size
    }

    fun addToPlaylist(id: String, song: Song) = addAllToPlaylist(id, listOf(song))

    /** Only called after the remote service has accepted the write. */
    @Synchronized
    internal fun confirmSpotifyAddition(id: String, spotifyId: String, song: Song) {
        editPlaylist(id) { p ->
            if (p.spotifyId != spotifyId || p.songs.any { it.videoId == song.videoId }) p
            else p.copy(songs = p.songs + SongRef.of(song), spotifyRevision = null)
        }
    }

    @Synchronized
    fun removeFromPlaylist(id: String, index: Int) {
        val gone = playlist(id)?.songs?.getOrNull(index) ?: return
        editPlaylist(id) { p -> p.copy(songs = p.songs.filterIndexed { i, _ -> i != index }) }
        if (!isYouTubeId(gone.videoId)) return
        mirror(id) { remote -> PlaylistEdit(PlaylistEdit.Kind.REMOVE, id, remote, videoIds = listOf(gone.videoId), setVideoId = gone.setVideoId) }
    }

    /** Takes every copy of the songs [videoIds] out of playlist [id], as [removeFromPlaylist] would one by one. */
    @Synchronized
    fun removeSongsFromPlaylist(id: String, videoIds: Collection<String>) {
        val p = playlist(id) ?: return
        val ids = videoIds.toHashSet()
        removeFromPlaylist(id, p.songs.indices.filter { p.songs[it].videoId in ids })
    }

    /** Takes the songs at [indices] out of playlist [id] in one write. */
    @Synchronized
    fun removeFromPlaylist(id: String, indices: Collection<Int>) {
        val songs = playlist(id)?.songs ?: return
        val at = indices.filter { it in songs.indices }.toHashSet()
        if (at.isEmpty()) return
        editPlaylist(id) { p -> p.copy(songs = p.songs.filterIndexed { i, _ -> i !in at }) }
        val p = playlist(id)?.takeIf { it.synced } ?: return
        // From the bottom up, as one by one.
        PlaylistSync.enqueue(at.sortedDescending().map { songs[it] }.filter { isYouTubeId(it.videoId) }
            .map { PlaylistEdit(PlaylistEdit.Kind.REMOVE, id, p.remoteId, videoIds = listOf(it.videoId), setVideoId = it.setVideoId) })
    }

    /** A song just taken out of a playlist, which [undoRemove] can put back where it was. */
    class Removed internal constructor(val playlistId: String, val index: Int, val song: SongRef, internal val token: Long)

    /** How long a removal waits before it reaches YouTube Music, so Undo can call it off there. */
    const val UNDO_MS = 8_000L
    private var removals = 0L
    private val waiting = HashMap<Long, kotlinx.coroutines.Job>()
    /** The playlists the waiting removals are in, by the removal's token. */
    private val removingFrom = HashMap<Long, String>()

    /**
     * Takes the song at [index] out of playlist [id] here at once, and on
     * YouTube Music only once [UNDO_MS] has passed without [undoRemove].
     */
    @Synchronized
    fun removeUndoably(id: String, index: Int): Removed? {
        val gone = playlist(id)?.songs?.getOrNull(index) ?: return null
        editPlaylist(id) { p -> p.copy(songs = p.songs.filterIndexed { i, _ -> i != index }) }
        val removed = Removed(id, index, gone, ++removals)
        if (isYouTubeId(gone.videoId)) {
            removingFrom[removed.token] = id
            waiting[removed.token] = scope.launch {
                kotlinx.coroutines.delay(UNDO_MS)
                synchronized(this@LibraryStore) {
                    removingFrom.remove(removed.token)
                    if (waiting.remove(removed.token) == null) return@launch
                    mirror(id) { remote -> PlaylistEdit(PlaylistEdit.Kind.REMOVE, id, remote, videoIds = listOf(gone.videoId), setVideoId = gone.setVideoId) }
                }
            }
        }
        return removed
    }

    /** Puts [removed] back at its place. Called late, the removal already reached YouTube Music, so it's added there again. */
    @Synchronized
    fun undoRemove(removed: Removed) {
        val p = playlist(removed.playlistId) ?: return
        val at = removed.index.coerceIn(0, p.songs.size)
        val songs = p.songs.toMutableList().apply { add(at, removed.song) }
        editPlaylist(removed.playlistId) { it.copy(songs = songs) }
        removingFrom.remove(removed.token)
        val held = waiting.remove(removed.token)
        held?.cancel()
        if (held != null || !isYouTubeId(removed.song.videoId)) return
        val id = removed.playlistId
        mirror(id) { remote -> PlaylistEdit(PlaylistEdit.Kind.ADD, id, remote, videoIds = listOf(removed.song.videoId)) }
        val before = songs.drop(at + 1).firstOrNull { isYouTubeId(it.videoId) }?.videoId ?: return
        mirror(id) { remote -> PlaylistEdit(PlaylistEdit.Kind.MOVE, id, remote, videoIds = listOf(removed.song.videoId), before = before) }
    }

    @Synchronized
    fun movePlaylistItem(id: String, from: Int, to: Int) {
        val p = playlist(id) ?: return
        if (from !in p.songs.indices || to !in p.songs.indices || from == to) return
        val songs = p.songs.toMutableList().apply { add(to, removeAt(from)) }
        editPlaylist(id) { it.copy(songs = songs) }
        val moved = songs[to].videoId
        if (!isYouTubeId(moved)) return
        // A file on this phone isn't on YouTube Music, so it can't be the one to sit before.
        val before = songs.drop(to + 1).firstOrNull { isYouTubeId(it.videoId) }?.videoId
        mirror(id) { remote -> PlaylistEdit(PlaylistEdit.Kind.MOVE, id, remote, videoIds = listOf(moved), before = before) }
    }

    @Synchronized
    fun renamePlaylist(id: String, name: String) {
        val old = playlist(id)?.name ?: return
        val new = name.trim().ifEmpty { old }
        if (new == old) return
        editPlaylist(id) { it.copy(name = new) }
        mirror(id) { remote -> PlaylistEdit(PlaylistEdit.Kind.RENAME, id, remote, name = new) }
    }

    /** Who can see a linked playlist's copy on YouTube Music. */
    @Synchronized
    fun setPlaylistPrivacy(id: String, privacy: PlaylistPrivacy) {
        val p = playlist(id)?.takeIf { it.synced } ?: return
        if (p.privacy == privacy) return
        editPlaylist(id) { it.copy(privacy = privacy) }
        mirror(id) { remote -> PlaylistEdit(PlaylistEdit.Kind.PRIVACY, id, remote, privacy = privacy) }
    }

    /**
     * Deletes the playlist here; with [alsoOnAccount], its copy on YouTube
     * Music too. A copy not made yet is never made.
     */
    @Synchronized
    fun deletePlaylist(id: String, alsoOnAccount: Boolean = false) {
        val p = playlist(id)
        update { d -> d.copy(playlists = d.playlists.filterNot { it.id == id }) }
        if (p != null && p.synced && (alsoOnAccount || p.remoteId == null)) {
            PlaylistSync.enqueue(PlaylistEdit(PlaylistEdit.Kind.DELETE, id, p.remoteId))
        }
    }

    fun playlist(id: String): LocalPlaylist? = _playlists.value.firstOrNull { it.id == id }

    /**
     * The copy of Spotify playlist [spotifyId]: made at the end of the list the
     * first time, its name, cover and songs replaced after that.
     */
    fun putSpotifyPlaylist(spotifyId: String, name: String, songs: List<Song>, revision: String?, coverUrl: String?) =
        putSpotifyPlaylistRefs(spotifyId, name, songs.map(SongRef::of), revision, coverUrl)

    /** As [putSpotifyPlaylist], with the songs already as refs, so what the refs carry (like when each song was added on Spotify) is kept. */
    fun putSpotifyPlaylistRefs(spotifyId: String, name: String, songs: List<SongRef>, revision: String?, coverUrl: String?) {
        val refs = songs.distinctBy { it.videoId }
        update { d ->
            val existing = d.playlists.firstOrNull { it.spotifyId == spotifyId }
            if (existing == null) {
                val p = LocalPlaylist(UUID.randomUUID().toString(), name, refs, spotifyId = spotifyId, spotifyRevision = revision, coverUrl = coverUrl)
                d.copy(playlists = d.playlists + p)
            } else {
                d.copy(playlists = d.playlists.map {
                    if (it.id == existing.id) it.copy(name = name, songs = refs, spotifyRevision = revision, coverUrl = coverUrl) else it
                })
            }
        }
    }

    /** Takes away the copies of Spotify playlists no longer in the Spotify library. */
    fun dropSpotifyPlaylists(keep: Set<String>) = update { d ->
        d.copy(playlists = d.playlists.filter { it.spotifyId == null || it.spotifyId in keep })
    }

    private fun editPlaylist(id: String, t: (LocalPlaylist) -> LocalPlaylist) = update { d ->
        d.copy(playlists = d.playlists.map { if (it.id == id) t(it) else it })
    }

    /** Queues the edit [make] builds, when playlist [id] is kept in step with YouTube Music. */
    private fun mirror(id: String, make: (remoteId: String?) -> PlaylistEdit) {
        val p = playlist(id)?.takeIf { it.synced } ?: return
        PlaylistSync.enqueue(make(p.remoteId))
    }

    // ---- Written back by [PlaylistSync] --------------------------------------

    /** Records that playlist [id]'s copy on YouTube Music is [remoteId], made in [account]. */
    @Synchronized
    internal fun link(id: String, remoteId: String, account: String?) = editPlaylist(id) { it.copy(remoteId = remoteId, account = account) }

    /**
     * Signed in as [account]: playlists linked in another account go back to
     * living only on this phone (see [PlaylistMerge.forOtherAccount]), and
     * links made before accounts were recorded are taken to be this one's.
     * Returns the ids of the playlists that lost their link.
     */
    @Synchronized
    internal fun keepLinksFor(account: String): Set<String> {
        val dropped = HashSet<String>()
        update { d ->
            d.copy(playlists = d.playlists.map { p ->
                when {
                    !p.synced -> p
                    PlaylistMerge.forOtherAccount(p, account) -> {
                        dropped += p.id
                        p.copy(remoteId = null, privacy = null, account = null, songs = p.songs.map { it.copy(setVideoId = null) })
                    }
                    p.account == null -> p.copy(account = account)
                    else -> p
                }
            })
        }
        return dropped
    }

    /** Takes back a copy that couldn't be made, so "Save to YouTube Music" is offered again. */
    @Synchronized
    internal fun unlink(id: String) = editPlaylist(id) { if (it.remoteId == null) it.copy(privacy = null) else it }

    /** Keeps the set-video-ids YouTube Music gave the entries of playlist [id], by video id. */
    @Synchronized
    internal fun rememberEntries(id: String, setVideoIds: Map<String, String>) {
        if (setVideoIds.isEmpty()) return
        val p = playlist(id) ?: return
        if (p.songs.none { s -> setVideoIds[s.videoId]?.let { it != s.setVideoId } == true }) return
        editPlaylist(id) { pl -> pl.copy(songs = pl.songs.map { s -> setVideoIds[s.videoId]?.let { s.copy(setVideoId = it) } ?: s }) }
    }

    private val missing = MissingSongs()

    /**
     * Folds what YouTube Music has into linked playlist [id] (see
     * [PlaylistMerge.pull]); not while changes made here are still on their
     * way, since YouTube Music is behind until they land.
     */
    @Synchronized
    internal fun applyRemote(id: String, remote: com.opentune.data.RemotePlaylist, followOrder: Boolean = true) {
        // A song just removed, still in its Undo time, is on YouTube Music yet: read back in, it returned.
        if (PlaylistSync.isWaiting(id) || id in removingFrom.values) return
        val p = playlist(id)?.takeIf { it.remoteId != null } ?: return
        missing.seen(id, remote.songs.map { it.videoId })
        val merged = PlaylistMerge.pull(p, remote, followOrder) { missing.gone(id, it) }
        if (merged != p) editPlaylist(id) { merged }
    }

    /** What the liked sync last agreed with YouTube Music: the account key, and the ids both sides shared. */
    fun likedSyncState(): Pair<String?, Set<String>> =
        doc.value.let { it.likedSyncOwner to it.likedSyncedIds }

    /** Records a finished liked sync: the reconciled list, and the ids both sides share now. */
    @Synchronized
    internal fun applyLikedSync(owner: String, startedWith: List<SongRef>, liked: List<SongRef>, agreed: Set<String>) =
        update { d -> d.copy(liked = keepLikedEdits(startedWith, d.liked, liked), likedSyncOwner = owner, likedSyncedIds = agreed) }

    fun exportJson(): JsonElement = json.encodeToJsonElement(LibraryDocument.serializer(), doc.value)

    fun importJson(element: JsonElement) = readImport(element)()

    /** Reads [element] now (throwing if it isn't valid) and returns what applies it, for an import checked whole first. */
    internal fun readImport(element: JsonElement): () -> Unit {
        val read = json.decodeFromJsonElement(LibraryDocument.serializer(), element).withoutSingleNameLines()
        return {
            synchronized(credited) { credited.clear() }
            publish(read)
        }
    }

    /** Lines saved before only lines naming several artists were kept: a single name widens nothing. */
    private fun LibraryDocument.withoutSingleNameLines(): LibraryDocument =
        artistLines.filterValues { com.opentune.data.model.namesSeveral(it) }
            .let { kept -> if (kept.size == artistLines.size) this else copy(artistLines = kept) }
}

/**
 * The fullest credit per song id: [known] widened by every credit in
 * [credits], under the one rule — a credit is only ever widened by one
 * that names it and more, never narrowed, never rewritten.
 */
internal fun widestArtistLines(known: Map<String, String>, credits: List<Pair<String, String>>): Map<String, String> {
    var out: MutableMap<String, String>? = null
    for ((id, artist) in credits) {
        val wider = com.opentune.data.model.fullerArtist((out ?: known)[id], artist)
        // Only a line naming several artists can widen another; a song's single name is
        // left out, so the book doesn't grow by every song ever played or listed.
        if (wider != null && wider != (out ?: known)[id] && com.opentune.data.model.namesSeveral(wider)) {
            if (out == null) out = LinkedHashMap(known)
            out[id] = wider
        }
    }
    return out ?: known
}

/**
 * [d] with its credits healed, doing only the work this change needs: credits not seen
 * before (the song just liked, a playlist just synced) are learned into the book, and only
 * songs whose credit isn't their stored line are widened. Every change used to read and rewrite every song in the library on the
 * main thread, which on a phone with a big library held a like back by most of a second.
 * [credited] is the set of credits already learned, kept from one publish to the next.
 */
internal fun healCreditsSince(d: LibraryDocument, credited: MutableSet<String>): LibraryDocument {
    val refs = d.liked.asSequence() + d.playlists.asSequence().flatMap { it.songs.asSequence() }
    val fresh = refs.filter { credited.add(it.videoId + '\u0000' + it.artist) }.toList()
    val lines = if (fresh.isEmpty()) d.artistLines else widestArtistLines(d.artistLines, fresh.map { it.videoId to it.artist })
    // Only a song whose credit isn't its stored line can widen: a lookup for the rest, no parsing.
    fun heal(r: SongRef) = lines[r.videoId]?.takeIf { it != r.artist }?.let { widenRef(r, lines) } ?: r
    val liked = d.liked.map(::heal)
    val playlists = d.playlists.map { p -> if (p.songs.none { s -> lines[s.videoId]?.let { it != s.artist } == true }) p else p.copy(songs = p.songs.map(::heal)) }
    return if (lines == d.artistLines && liked == d.liked && playlists == d.playlists) d
    else d.copy(liked = liked, playlists = playlists, artistLines = lines)
}

/** [ref] with its credit widened from [lines], when the book knows a fuller one. */
internal fun widenRef(ref: SongRef, lines: Map<String, String>): SongRef {
    val wider = com.opentune.data.model.fullerArtist(ref.artist, lines[ref.videoId])
    return if (wider != null && wider != ref.artist) ref.copy(artist = wider) else ref
}
