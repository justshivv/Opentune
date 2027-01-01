package com.opentune.playback

/**
 * The recording a song is playing from, as far as whose loudness figure applies to it.
 * The same song can be YouTube's master, an add-on's FLAC of another master, or a
 * downloaded file of either, and each is as loud as itself, not as the others.
 */
internal sealed interface PlayingRendition {
    /** YouTube's own stream, audio or music video. */
    data object YouTube : PlayingRendition

    /** An add-on's or JioSaavn's stream: [key] is its rendition, [provider] and [codec] as it named them. */
    data class External(val key: String, val provider: String?, val codec: String?) : PlayingRendition

    /** A downloaded file at [path]. */
    data class Downloaded(val path: String) : PlayingRendition

    /** A music file on the phone, at its content address [uri]: measured on the phone (see LocalLoudness). */
    data class Local(val uri: String) : PlayingRendition

    /** Anything else (podcasts, Telegram files, radio, a server's stream): nothing measures it. */
    data object Other : PlayingRendition
}

/**
 * What a download knows of its own loudness. [db] is YouTube's figure for a file that
 * came from YouTube ([fromYouTube]); for any other file it's the measurement of the file
 * itself, or null when it has none (an add-on or JioSaavn file never stored YouTube's).
 * [measuredDb] and [truePeakDb] are the whole file's measurement, when it's been taken on
 * the file there now.
 */
internal data class DownloadedLoudness(
    val path: String?,
    val db: Double?,
    val fromYouTube: Boolean,
    val renditionKey: String?,
    val provider: String?,
    val codec: String?,
    val measuredDb: Double? = null,
    val truePeakDb: Double? = null,
)

/**
 * Whose measurement a loudness figure is: YouTube's, the file's own, (for its stream) the
 * download of the same recording, or an earlier play of the stream.
 */
enum class LoudnessOrigin { YOUTUBE, FILE, DOWNLOAD, STREAM }

/**
 * A loudness figure in dB over the -14 LUFS reference, and whose measurement it is, with
 * the recording's true peak in dBTP when that was measured too.
 */
internal data class LoudnessPick(val db: Double, val origin: LoudnessOrigin, val truePeakDb: Double? = null)

/**
 * The loudness figure for the recording [playing], or null when none belongs to it.
 * [youtubeDb] is YouTube's figure for the song's own master and [download] what its
 * download knows. A downloaded file never borrows another recording's figure: it's measured
 * itself. A stream from an add-on or JioSaavn goes by the download of that same file, then by
 * [stream], what an earlier play of it measured. One that nothing has measured does go by YouTube's
 * for the song. It's nearly always the same master, and with no figure at all a loud song
 * lost its cut the moment a better stream took over: the volume jumped up mid-song.
 */
internal fun pickLoudness(playing: PlayingRendition, youtubeDb: Double?, download: DownloadedLoudness?, stream: LoudnessPick? = null): LoudnessPick? =
    when (playing) {
        PlayingRendition.YouTube ->
            (youtubeDb ?: download?.takeIf { it.fromYouTube }?.db)?.let { LoudnessPick(it, LoudnessOrigin.YOUTUBE) }
        // The file's own whole measurement first: it's this very file, peaks and all.
        is PlayingRendition.Downloaded -> download?.takeIf { it.path == playing.path }?.let {
            it.measured()
                ?: if (it.fromYouTube) (it.db ?: youtubeDb)?.let { db -> LoudnessPick(db, LoudnessOrigin.YOUTUBE) }
                else it.db?.let { db -> LoudnessPick(db, LoudnessOrigin.FILE) }
        }
        is PlayingRendition.External -> download
            ?.takeIf { !it.fromYouTube && sameRecording(playing, it) }
            ?.let { it.measured(LoudnessOrigin.DOWNLOAD) ?: it.db?.let { db -> LoudnessPick(db, LoudnessOrigin.DOWNLOAD) } }
            ?: stream
            ?: youtubeDb?.let { LoudnessPick(it, LoudnessOrigin.YOUTUBE) }
        // Not the download's or YouTube's business: its own figure comes from LocalLoudness.
        is PlayingRendition.Local, PlayingRendition.Other -> null
    }

/**
 * Whether a stream levelled by [pick] is still to be measured as it plays: YouTube's figure only
 * stands in for its own. One from part of a play is taken again while a [better] one can be had.
 */
internal fun measuresStream(pick: LoudnessPick?, better: () -> Boolean): Boolean = when (pick?.origin) {
    null, LoudnessOrigin.YOUTUBE -> true
    LoudnessOrigin.STREAM -> pick.truePeakDb == null && better()
    else -> false
}

private fun DownloadedLoudness.measured(origin: LoudnessOrigin = LoudnessOrigin.FILE): LoudnessPick? =
    measuredDb?.let { LoudnessPick(it, origin, truePeakDb) }

/**
 * Whether the stream [playing] is the file [download] holds: the same rendition, or for a
 * download from before renditions were kept with it, the same provider's file in the same codec.
 */
internal fun sameRecording(playing: PlayingRendition.External, download: DownloadedLoudness): Boolean =
    if (download.renditionKey != null) download.renditionKey == playing.key
    else playing.provider != null && playing.codec != null &&
        playing.provider == download.provider && playing.codec.equals(download.codec, ignoreCase = true)
