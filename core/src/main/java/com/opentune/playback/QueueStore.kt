package com.opentune.playback

import android.content.Context
import com.opentune.data.library.SongRef
import com.opentune.data.model.QueueTier
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The queue as it was, so the app reopens on the song you left off at,
 * paused at the same point, with each song's part of the queue (the list,
 * queued by hand, autoplay) and shuffle and repeat as they were. Written by
 * [PlaybackService].
 */
object QueueStore {
    @Serializable
    data class Saved(
        val songs: List<SongRef>,
        val index: Int,
        val positionMs: Long,
        val source: String? = null,
        /** Each song's [QueueTier], in [songs]' order; null when all are the list's. */
        val tiers: List<QueueTier>? = null,
        val shuffle: Boolean = false,
        /** With [shuffle], the songs are in the order they play in; else the player mixes them itself, as every queue saved before this was. */
        val mixed: Boolean = false,
        /** With [mixed], the ids of the songs shuffle moved, in the order turning it off puts them back in. */
        val order: List<String>? = null,
        /** Each song's track number, or else its place in its list, in [songs]' order: which songs of an album run on (see [albumRunsOn]). */
        val places: List<Int?>? = null,
        val repeat: Int = 0,
    )

    private val json = Json { ignoreUnknownKeys = true }
    private var file: File? = null

    fun init(context: Context) {
        file = File(context.filesDir, "queue.json")
    }

    fun load(): Saved? = file?.takeIf { it.exists() }?.let { f ->
        runCatching { json.decodeFromString(Saved.serializer(), f.readText()) }.getOrNull()
    }?.takeIf { it.songs.isNotEmpty() }

    fun save(saved: Saved) {
        val f = file ?: return
        runCatching {
            val tmp = File(f.parentFile, "queue.json.tmp")
            tmp.writeText(json.encodeToString(Saved.serializer(), trimmed(saved)))
            tmp.renameTo(f)
        }
    }

    /**
     * [saved] cut to [max] songs around the one playing, its index moved with them. Cut from
     * the front, a long playlist left past its 200th song reopened on the 200th, at the
     * place reached in another song.
     */
    internal fun trimmed(saved: Saved, max: Int = MAX_SONGS): Saved {
        if (saved.songs.size <= max) return saved
        val index = saved.index.coerceIn(saved.songs.indices)
        val start = window(saved.songs.size, index, max).first
        return saved.copy(
            songs = saved.songs.subList(start, start + max).toList(),
            index = index - start,
            tiers = saved.tiers?.drop(start)?.take(max),
            places = saved.places?.drop(start)?.take(max),
            order = saved.order?.let { ids -> saved.songs.subList(start, start + max).mapTo(HashSet()) { it.videoId }.let { kept -> ids.filter { it in kept } } },
        )
    }

    /** The places of a queue of [size] songs, at [index], that are kept: a few already played, for Previous, and the ones to come. */
    internal fun window(size: Int, index: Int, max: Int = MAX_SONGS): IntRange {
        if (size <= max) return 0 until size
        val start = (index.coerceIn(0, size - 1) - PLAYED_KEPT).coerceIn(0, size - max)
        return start until start + max
    }

    /**
     * Whether the queue should be looked at and saved again on this check. [touched]: the songs,
     * the song playing, shuffle, repeat or the place changed by a seek, a pause or a play since
     * the last save; those are saved at the next check. A song simply playing on only moves its
     * place, and that is saved every [PLAYING_PLACE_MS]: saved on every check, the whole queue
     * was written to the phone's storage every few seconds for as long as music played.
     */
    fun due(touched: Boolean, playing: Boolean, sinceSaveMs: Long): Boolean =
        touched || (playing && sinceSaveMs >= PLAYING_PLACE_MS)

    /** While a song plays on with nothing else changing, how often its place is saved. */
    const val PLAYING_PLACE_MS = 60_000L

    /** Forgets the saved queue: the next start opens with no player. */
    fun clear() {
        runCatching { file?.delete() }
    }

    private const val MAX_SONGS = 200
    /** Songs already played kept before the current one when a long queue is cut. */
    private const val PLAYED_KEPT = 20
}

/**
 * Where song [i] of [saved] says it is in its list, so songs of an album still run on where they
 * did (see [albumRunsOn]). A shuffled one with no place kept gets one next to no other's.
 */
internal fun placeAfterRestart(saved: QueueStore.Saved, i: Int): Int? =
    saved.places?.getOrNull(i) ?: (UNPLACED + i * 2).takeIf { saved.shuffle && saved.mixed }

private const val UNPLACED = 1_000_000
