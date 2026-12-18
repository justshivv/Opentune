package com.opentune.data.library

import com.opentune.data.model.LikeStatus
import com.opentune.data.model.Song

internal data class LikedMergeResult(val songs: List<SongRef>, val agreed: Set<String>)

/** A first sign-in is a union; subsequent syncs reconcile against the last successful agreement. */
internal suspend fun mergeLikedSongs(
    local: List<SongRef>,
    remote: List<Song>,
    agreed: Set<String>?,
    disliked: Set<String>,
    rate: suspend (String, LikeStatus) -> Boolean,
): LikedMergeResult {
    val localIds = local.mapTo(HashSet()) { it.videoId }.filterNotTo(HashSet()) { it.startsWith("local:") }
    val remoteIds = remote.mapTo(HashSet()) { it.videoId }.filterNotTo(HashSet()) { it.startsWith("local:") }
    val baseline = agreed.orEmpty()
    val addedHere = localIds - remoteIds - baseline - disliked
    val removedHere = if (agreed == null) emptySet() else (baseline intersect remoteIds) - localIds - disliked
    val removedThere = if (agreed == null) emptySet() else (baseline intersect localIds) - remoteIds
    val addedThere = remoteIds - localIds - baseline - disliked
    val pushedLikes = addedHere.filterTo(HashSet()) { rate(it, LikeStatus.LIKE) }
    val pushedUnlikes = removedHere.filterTo(HashSet()) { rate(it, LikeStatus.INDIFFERENT) }
    val songs = (remote.filter { it.videoId in addedThere }.map { SongRef.of(it) } +
            local.filterNot { it.videoId in removedThere }).distinctBy { it.videoId }
    // Give every song that has no like time one, so the library's order
    // can be read off the times and no merge can scramble it again. The
    // account's list is itself in like order, so each of its songs is
    // stamped just above the one liked before it there (see likedTimes):
    // a song liked weeks ago on the computer lands among the songs of
    // weeks ago, not on top as if liked at this sync. Local songs the
    // account doesn't have keep their own order just above this moment:
    // they were liked here. A song already stamped keeps its time:
    // stamping it again on a later sync would move a song that didn't move.
    val now = System.currentTimeMillis()
    val known = songs.filter { it.likedAt != 0L }.associate { it.videoId to it.likedAt }
    val remoteTimes = likedTimes(remote.map { it.videoId }, known, now)
    val localOnly = songs.filter { it.likedAt == 0L && it.videoId !in remoteTimes }
    val stamped = songs.map { ref ->
        when {
            ref.likedAt != 0L -> ref
            ref.videoId in remoteTimes -> ref.copy(likedAt = remoteTimes.getValue(ref.videoId))
            else -> ref.copy(likedAt = now + (localOnly.size - localOnly.indexOf(ref)))
        }
    }
    // A fresh read of the account's list also widens a credit stored when
    // only the first performer was named: the new parse names everyone the
    // row links, and a stored credit is only ever widened by one that names
    // it and more — never rewritten, never narrowed.
    val remoteById = remote.associateBy { it.videoId }
    val refreshed = stamped.map { ref ->
        val fresh = remoteById[ref.videoId] ?: return@map ref
        val wider = com.opentune.data.model.fullerArtist(ref.artist, fresh.artist)
        if (wider != null && wider != ref.artist) ref.copy(artist = wider) else ref
    }
    // A failed write stays outside the agreement, and will be retried on the next sync.
    val shared = refreshed.mapTo(HashSet()) { it.videoId }.intersect(remoteIds + pushedLikes - pushedUnlikes)
    // Remember unsuccessful unlikes too, so the next run can still remove them remotely.
    return LikedMergeResult(refreshed, shared + (removedHere - pushedUnlikes))
}

/**
 * Like times for the songs of the account's list [order] (newest first) that have none in
 * [known]: each one millisecond above the nearest song liked before it there, and songs
 * older than any known one just under the oldest known (or under [now], on a first sync),
 * so the account's order holds among the times already given.
 */
internal fun likedTimes(order: List<String>, known: Map<String, Long>, now: Long): Map<String, Long> {
    val ids = order.distinct()
    val floorStart = (ids.mapNotNull { known[it] }.minOrNull() ?: now) - ids.size
    val out = HashMap<String, Long>()
    var floor: Long? = null
    var older = 0
    for (id in ids.asReversed()) {
        val time = known[id]
        if (time != null) { floor = time; continue }
        older++
        val t = floor?.plus(1) ?: (floorStart + older)
        out[id] = t
        floor = t
    }
    return out
}

/** Preserve heart taps made while the remote list or writes were in flight. */
internal fun keepLikedEdits(start: List<SongRef>, current: List<SongRef>, merged: List<SongRef>): List<SongRef> {
    val before = start.mapTo(HashSet()) { it.videoId }
    val now = current.mapTo(HashSet()) { it.videoId }
    val removed = before - now
    return (current.filter { it.videoId !in before } + merged.filterNot { it.videoId in removed }).distinctBy { it.videoId }
}
