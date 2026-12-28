package com.opentune.playback

import android.net.Uri
import android.os.Bundle
import androidx.media3.common.MediaItem
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import com.opentune.data.download.Downloads
import com.opentune.data.settings.AppSettings
import com.opentune.data.innertube.UpgradedTracks
import com.opentune.data.local.LocalMusic
import com.opentune.data.model.QueueTier
import com.opentune.data.model.NOTIFICATION_ART_PX
import com.opentune.data.model.Song
import com.opentune.data.model.artworkAt
import com.opentune.data.subsonic.Subsonic
import com.opentune.data.radio.Radio
import androidx.media3.common.MimeTypes

/**
 * Queue entries point at `opentune://track/<videoId>` rather than at a stream
 * URL. [PlaybackService] swaps that for a real URL only when ExoPlayer opens
 * the item, so queueing twenty-five tracks costs nothing up front and no
 * entry sits in the queue holding a URL that has gone stale by its turn.
 */
private const val TRACK_SCHEME = "opentune"
private const val TRACK_HOST = "track"
private const val EXTRA_DURATION_TEXT = "durationText"
private const val EXTRA_ALBUM = "album"
internal const val EXTRA_THUMB = "thumb"
private const val EXTRA_EXPLICIT = "explicit"

internal val MediaItem.isExplicit: Boolean get() = mediaMetadata.extras?.getBoolean(EXTRA_EXPLICIT) == true
private const val EXTRA_ARTIST_ID = "artistId"
private const val EXTRA_SMART_SHUFFLE = "smartShuffle"
private const val EXTRA_TIER = "tier"
private const val EXTRA_SOURCE = "source"
private const val EXTRA_ALBUM_ID = "albumId"
private const val EXTRA_LIST_POSITION = "listPosition"
private const val EXTRA_VIDEO = "video"

/**
 * Local files play straight from MediaStore and downloads from their file;
 * everything else resolves on open.
 */
fun trackUri(videoId: String): Uri = when {
    LocalMusic.isLocal(videoId) -> LocalMusic.contentUri(videoId)
    // A song from Telegram streams through TDLib from its message; Uri.EMPTY fails the item
    // cleanly when it's gone from the library or Telegram has been signed out since.
    com.opentune.data.telegram.Telegram.isTelegram(videoId) -> com.opentune.data.telegram.Telegram.uriOf(videoId)
    // Your own server streams the stored file directly; Uri.EMPTY fails the
    // item cleanly if the server has been disconnected since it was queued.
    Subsonic.isSubsonic(videoId) -> Subsonic.streamUrl(videoId)?.let(Uri::parse) ?: Uri.EMPTY
    // A station streams from its own server.
    Radio.isRadio(videoId) -> Radio.streamUrl(videoId)?.let(Uri::parse) ?: Uri.EMPTY
    // Prefer the saved enclosure even when the phone streams downloaded music online.
    com.opentune.data.audiobooks.Audiobooks.isChapter(videoId) ->
        Downloads.fileFor(videoId)?.let(Uri::fromFile) ?: Uri.parse(com.opentune.data.audiobooks.Audiobooks.urlOf(videoId))
    com.opentune.data.podcasts.PodcastFeeds.isFeedEpisode(videoId) ->
        Downloads.fileFor(videoId)?.let(Uri::fromFile) ?: Uri.parse(com.opentune.data.podcasts.PodcastFeeds.urlOf(videoId))
    // A download plays its file offline. With internet it streams in the best quality
    // found, on Wi-Fi only or on any network as chosen, unless the file is lossless.
    else -> Downloads.playableFile(videoId)?.let(Uri::fromFile)
        ?: streamUri(videoId, upgraded = UpgradedTracks.contains(videoId))
}

/** A YouTube track's queue URI; [upgraded] asks for the better stream found mid-play. */
fun streamUri(videoId: String, upgraded: Boolean): Uri =
    Uri.Builder().scheme(TRACK_SCHEME).authority(TRACK_HOST).appendPath(videoId)
        .apply { if (upgraded) appendQueryParameter(QUALITY_PARAM, QUALITY_UPGRADED) }
        .build()

/** The video id a [trackUri] stands for, or null for any other URI. */
fun videoIdOf(uri: Uri): String? =
    if (uri.scheme == TRACK_SCHEME && uri.authority == TRACK_HOST) uri.lastPathSegment else null

fun isUpgradedUri(uri: Uri): Boolean = uri.getQueryParameter(QUALITY_PARAM) == QUALITY_UPGRADED

fun externalStreamUri(videoId: String, rendition: String): Uri =
    streamUri(videoId, upgraded = false).buildUpon().appendQueryParameter("external", rendition).build()

fun externalStreamKeyOf(uri: Uri): String? =
    if (videoIdOf(uri) != null) uri.getQueryParameter("external")?.takeIf { it.isNotBlank() } else null

/**
 * The same song as its music video: an alternate rendition, like an external stream. [step] counts the
 * picture's stall step-downs (see PlaybackService's video stall watch); [height] is a picture size the
 * listener chose (720 for 720p), 0 for Auto.
 */
fun videoStreamUri(videoId: String, step: Int = 0, height: Int = 0): Uri =
    streamUri(videoId, upgraded = false).buildUpon().appendQueryParameter("video", "1")
        .apply { if (step > 0) appendQueryParameter("vstep", step.toString()) }
        .apply { if (height > 0) appendQueryParameter("vh", height.toString()) }
        .build()

fun isVideoUri(uri: Uri): Boolean =
    videoIdOf(uri) != null && uri.getQueryParameter("video") == "1"

/** The video rendition's picture alone, without its own audio: the factory's video side. */
fun videoOnlyUri(videoId: String, step: Int = 0, height: Int = 0): Uri =
    streamUri(videoId, upgraded = false).buildUpon().appendQueryParameter("video", "only")
        .apply { if (step > 0) appendQueryParameter("vstep", step.toString()) }
        .apply { if (height > 0) appendQueryParameter("vh", height.toString()) }
        .build()

/** How many times a video item's picture has stepped down after a stall. */
fun videoStepOf(uri: Uri): Int =
    if (videoIdOf(uri) != null) uri.getQueryParameter("vstep")?.toIntOrNull() ?: 0 else 0

/** The picture size a video item was built for, 0 for Auto. */
fun videoHeightOf(uri: Uri): Int =
    if (videoIdOf(uri) != null) uri.getQueryParameter("vh")?.toIntOrNull() ?: 0 else 0

fun isVideoOnlyUri(uri: Uri): Boolean =
    videoIdOf(uri) != null && uri.getQueryParameter("video") == "only"

/** The song cache key: the video id, kept apart for an upgraded or video copy. */
fun cacheKeyOf(uri: Uri): String? = videoIdOf(uri)?.let { id ->
    externalStreamKeyOf(uri)?.let { "$id:external:$it" }
        ?: if (isVideoUri(uri) || isVideoOnlyUri(uri)) {
            // Each size its own entry: a picture half cached from one format and finished from another never parses.
            val step = videoStepOf(uri)
            val height = videoHeightOf(uri)
            "$id:video" + (if (step > 0) ":s$step" else "") + (if (height > 0) ":h$height" else "")
        } else if (isUpgradedUri(uri)) "$id:hq" else id
}

private const val QUALITY_PARAM = "q"
private const val QUALITY_UPGRADED = "hq"

fun Song.toMediaItem(): MediaItem {
    Downloads.rememberCopy(this)
    return MediaItem.Builder()
        .setMediaId(videoId)
        .setUri(trackUri(videoId))
        .apply { if (Radio.isRadio(videoId) && Radio.station(videoId)?.hls == true) setMimeType(MimeTypes.APPLICATION_M3U8) }
        .setMediaMetadata(
            MediaMetadata.Builder()
                .setTitle(title)
                .setArtist(artist)
                // A downloaded cover keeps the notification and lock screen right offline. A song from
                // a list carries the list's small thumbnail (60 to 120 px): asked for at the size the
                // media card draws, not stretched over it in blocks.
                .setArtworkUri(Downloads.artFor(videoId)?.let(Uri::fromFile) ?: Subsonic.resolveCover(thumbnailUrl).artworkAt(NOTIFICATION_ART_PX)?.let(Uri::parse))
                .setAlbumTitle(albumName)
                .setExtras(
                    Bundle().apply {
                        putString(EXTRA_DURATION_TEXT, durationText)
                        putString(EXTRA_ALBUM, albumName)
                        // Kept for the gapless-album guard (see albumRunsOn), and for the album's page.
                        albumId?.let { putString(EXTRA_ALBUM_ID, it) }
                        // The cover as the song stores it: a server's carries no credentials.
                        putString(EXTRA_THUMB, thumbnailUrl)
                        isExplicit?.let { putBoolean(EXTRA_EXPLICIT, it) }
                        // Kept so "Don't play [artist]" from the player knows the artist by id too.
                        artistId?.let { putString(EXTRA_ARTIST_ID, it) }
                        if (smartShuffle) putBoolean(EXTRA_SMART_SHUFFLE, true)
                        // A music video's runtime vouches for less than a track's: lossless matching needs to know.
                        if (isVideo) putBoolean(EXTRA_VIDEO, true)
                        if (queueTier != QueueTier.CONTEXT) putString(EXTRA_TIER, queueTier.name)
                        queueSource?.let { putString(EXTRA_SOURCE, it) }
                    },
                )
                .build(),
        )
        .build()
}

/** A restored queue can have a plain stream URI from before the download index was ready. */
internal fun MediaItem.offlineCopy(): MediaItem? {
    if (AppSettings.isOnline()) return null
    val entry = Downloads.copyOf(toSong()) ?: return null
    val file = Downloads.fileFor(entry.song.videoId) ?: return null
    return buildUpon().setUri(Uri.fromFile(file)).setMimeType(null).build()
}

fun MediaItem.toSong(): Song =
    Song(
        videoId = mediaId,
        title = mediaMetadata.title?.toString().orEmpty(),
        artist = mediaMetadata.artist?.toString().orEmpty(),
        thumbnailUrl = mediaMetadata.extras?.getString(EXTRA_THUMB) ?: mediaMetadata.artworkUri?.toString(),
        durationText = mediaMetadata.extras?.getString(EXTRA_DURATION_TEXT),
        albumName = mediaMetadata.extras?.getString(EXTRA_ALBUM) ?: mediaMetadata.albumTitle?.toString(),
        albumId = mediaMetadata.extras?.getString(EXTRA_ALBUM_ID),
        isExplicit = mediaMetadata.extras?.takeIf { it.containsKey(EXTRA_EXPLICIT) }?.getBoolean(EXTRA_EXPLICIT),
        artistId = mediaMetadata.extras?.getString(EXTRA_ARTIST_ID),
        smartShuffle = mediaMetadata.extras?.getBoolean(EXTRA_SMART_SHUFFLE) == true,
        isVideo = mediaMetadata.extras?.getBoolean(EXTRA_VIDEO) == true,
        queueTier = mediaMetadata.extras?.getString(EXTRA_TIER)?.let { t -> QueueTier.entries.firstOrNull { it.name == t } } ?: QueueTier.CONTEXT,
        queueSource = mediaMetadata.extras?.getString(EXTRA_SOURCE),
    )

/** Update credits for this exact recording without touching its selected audio or queue extras. */
internal fun MediaItem.withTrackArtistCredit(credit: Song): MediaItem {
    if (mediaId != credit.videoId || !com.opentune.data.model.isPlaceholderArtist(mediaMetadata.artist?.toString()) ||
        com.opentune.data.model.isPlaceholderArtist(credit.artist)) return this
    val extras = Bundle(mediaMetadata.extras ?: Bundle()).apply {
        remove(EXTRA_ARTIST_ID)
        credit.artistId?.let { putString(EXTRA_ARTIST_ID, it) }
    }
    return buildUpon().setMediaMetadata(mediaMetadata.buildUpon().setArtist(credit.artist).setExtras(extras).build()).build()
}

/** This entry marked as the [position]th song of the list it was queued from. */
fun MediaItem.atListPosition(position: Int): MediaItem {
    val extras = Bundle(mediaMetadata.extras ?: Bundle()).apply { putInt(EXTRA_LIST_POSITION, position) }
    return buildUpon().setMediaMetadata(mediaMetadata.buildUpon().setExtras(extras).build()).build()
}

/** Where this entry sits on its album, for the gapless-album guard. */
val MediaItem.albumSpot: AlbumSpot
    get() {
        val extras = mediaMetadata.extras
        return AlbumSpot(
            albumId = extras?.getString(EXTRA_ALBUM_ID),
            albumName = extras?.getString(EXTRA_ALBUM) ?: mediaMetadata.albumTitle?.toString(),
            artist = mediaMetadata.albumArtist?.toString() ?: mediaMetadata.artist?.toString(),
            trackNumber = mediaMetadata.trackNumber,
            listPosition = extras?.takeIf { it.containsKey(EXTRA_LIST_POSITION) }?.getInt(EXTRA_LIST_POSITION),
            tier = queueTier,
        )
    }

/** Which part of the queue this entry is in. */
val MediaItem.queueTier: QueueTier
    get() = mediaMetadata.extras?.getString(EXTRA_TIER)?.let { t -> QueueTier.entries.firstOrNull { it.name == t } } ?: QueueTier.CONTEXT

/** The "Playing from" label this entry was queued under, if it carries one. */
val MediaItem.queueSource: String?
    get() = mediaMetadata.extras?.getString(EXTRA_SOURCE)

/**
 * Queue indices in the order they will play from here: the current item
 * first, then what follows it with shuffle applied and repeat ignored.
 * Only the first [most] of them, for a look at the songs just ahead that
 * shouldn't walk a queue of thousands.
 */
fun Player.upcomingPlayOrder(most: Int = Int.MAX_VALUE): List<Int> {
    val timeline = currentTimeline
    if (timeline.isEmpty) return emptyList()
    val out = mutableListOf(currentMediaItemIndex)
    var index = currentMediaItemIndex
    while (out.size < most) {
        index = timeline.getNextWindowIndex(index, Player.REPEAT_MODE_OFF, shuffleModeEnabled)
        if (index == C.INDEX_UNSET || out.size > timeline.windowCount) break
        out += index
    }
    return out
}
