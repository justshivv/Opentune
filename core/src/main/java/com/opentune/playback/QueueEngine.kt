package com.opentune.playback

import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import com.opentune.data.reco.ListenerProfile
import com.opentune.data.reco.ListeningSession
import com.opentune.data.reco.SongStyle
import com.opentune.data.reco.SongTraits
import com.opentune.data.reco.TasteModel
import kotlin.random.Random

/**
 * How the songs to come are chosen and put in order, for AutoPlay, after a skip, and for both
 * shuffles. It works from three things, all on the phone: the radios' picks, [TasteModel]'s
 * chance that the listener plays each one through (which takes in [ListenerProfile], the long
 * view, and [ListeningSession], this session), and a few rules for a queue that sounds right:
 *
 *  - the likeliest songs first, but not the same artist within [ARTIST_GAP] songs, nor two
 *    from one album in a row, where anything else can go there;
 *  - about [ListeningSession.Snapshot.discoveryShare] of the songs by artists new to the
 *    listener, more or fewer as this session shows they want;
 *  - the next radio follows what they played through rather than what they skipped;
 *  - a skip reorders AutoPlay's songs still to come, so the next ones follow what they let play;
 *  - where how the songs sound has been read ([SongTraits]), each one follows the last smoothly
 *    in tempo, key and energy, as far as the scores allow;
 *  - songs in the language (script) and style (lofi, remix, acoustic, ...) of what the listener
 *    is playing through go first ([SongStyle]), so a radio's detours come later, if at all.
 *
 * Kept free of Android types so it can be tested without a device.
 */
object QueueEngine {
    /** The same artist isn't placed again within this many songs, where it can be helped. */
    const val ARTIST_GAP = 3

    /** How far below the best song a song of the wanted kind (new or familiar) may score and still go first. */
    private const val SLACK = 0.15

    /**
     * AutoPlay's songs in the order to play them: [candidates] in the radios' blended order,
     * scored with [taste], then laid out by [sequence]. [before] is the queue they follow, whose
     * last few artists count for the spacing. [style] is what the songs being played through
     * share (see [SongStyle.target]); a song unlike it loses up to [STYLE] of its score.
     */
    fun upNext(candidates: List<Song>, taste: TasteModel.Taste, before: List<Song> = emptyList(), style: SongStyle.Target? = null): List<Song> {
        if (candidates.size <= 1) return candidates
        val scored = candidates.withIndex().map { (i, s) -> s to styled(s, TasteModel.score(s, 1.0 - i.toDouble() / candidates.size, taste), style) }
        return sequence(scored, before, taste.profile::knows, taste.session.discoveryShare(), { taste.profile.traits(it.videoId) }, TasteModel.smoothness())
    }

    /**
     * [scored] songs (each with its chance of being played through) in play order. Each place
     * takes the best song left that keeps the artist and album rules, preferring a new artist
     * while fewer than [discovery] of the songs so far are new, or a familiar one otherwise, as
     * long as it scores within [SLACK] of the best. When nothing keeps the rules, the rules
     * loosen rather than the queue stopping. [known] says which artists the listener has played.
     *
     * Where [traits] knows how two songs sound, a song that would follow the one before it
     * roughly (a tempo jump, a key clash, a sudden drop or rise in energy; see
     * [SongTraits.roughness]) loses up to [TRANSITION] of its score for that place (times
     * [smoothness]), so a song a little less likely but smoother after this one can go first.
     */
    fun sequence(
        scored: List<Pair<Song, Double>>,
        before: List<Song>,
        known: (String) -> Boolean,
        discovery: Double,
        traits: (Song) -> SongTraits? = { null },
        /** How much flowing matters to this listener (see [TasteModel.smoothness]). */
        smoothness: Double = 1.0,
    ): List<Song> {
        val pool = scored.distinctBy { it.first.videoId }.sortedByDescending { it.second }.toMutableList()
        val out = ArrayList<Song>(pool.size)
        val recent = ArrayDeque(before.takeLast(ARTIST_GAP - 1).map(::artistOf))
        var lastAlbum = before.lastOrNull()?.let(::albumOf)
        var previous = before.lastOrNull()?.let(traits)
        var fresh = 0
        while (pool.isNotEmpty()) {
            fun keeps(s: Song, gap: Int) = artistOf(s) !in recent.takeLast(gap) && (albumOf(s) == null || albumOf(s) != lastAlbum)
            val eligible = pool.filter { keeps(it.first, ARTIST_GAP - 1) }.ifEmpty { pool.filter { keeps(it.first, 1) } }.ifEmpty { pool }
            val from = previous
            val here = if (from == null) eligible
            else eligible.map { (s, score) -> Pair(s, score - TRANSITION * smoothness * SongTraits.roughness(from, traits(s))) }.sortedByDescending { it.second }
            val best = here.first()
            // The first song is a familiar one where the scores allow; new artists come in after.
            val wantNew = fresh < discovery * out.size
            val song = (here.firstOrNull { (s, score) -> !known(s.artist) == wantNew && score >= best.second - SLACK } ?: best).first
            pool.removeAll { it.first.videoId == song.videoId }
            out += song
            if (!known(song.artist)) fresh++
            recent.addLast(artistOf(song))
            while (recent.size > ARTIST_GAP) recent.removeFirst()
            lastAlbum = albumOf(song)
            previous = traits(song)
        }
        return out
    }

    /**
     * The songs to base more radio on, the first counting most. Normally the queue's last song
     * and earlier ones by other artists (see [Autoplay.seeds]); songs the listener skipped this
     * session make way for ones they played through. After two or more of AutoPlay's songs
     * skipped in a row, the last song they played through leads instead, so the radio turns
     * back towards what they wanted.
     */
    fun seeds(queue: List<Song>, session: ListeningSession.Snapshot, usable: (Song) -> Boolean): List<Song> {
        val base = Autoplay.seeds(queue, usable)
        if (base.isEmpty() || session.events.isEmpty()) return base
        val last = base.first()
        val liked = session.playedThrough.filter(usable)
        val others = (base.drop(1).filterNot { it.videoId in session.skippedIds } + liked)
            .filter { it.videoId != last.videoId }
            .distinctBy { artistOf(it) }
            .filter { artistOf(it) != artistOf(last) }
        val leader = liked.firstOrNull()?.takeIf { session.autoplaySkipStreak >= 2 && it.videoId != last.videoId }
        return if (leader != null) (listOf(leader, last) + others.filter { it.videoId != leader.videoId }).take(Autoplay.MAX_SEEDS)
        else (listOf(last) + others).take(Autoplay.MAX_SEEDS)
    }

    /**
     * After a skip: AutoPlay's songs in [upcoming] (the songs after the next one, which stays
     * as it is: it may be loading or mixing in already) put back in order with what the
     * listener just did taken in. Other songs keep their places; AutoPlay's take the places
     * AutoPlay's had. Null when nothing would move.
     */
    fun steer(upcoming: List<Song>, taste: TasteModel.Taste, before: List<Song>, style: SongStyle.Target? = null): List<Song>? {
        // Smart shuffle's picks stay by the songs they were picked for.
        val slots = upcoming.indices.filter { upcoming[it].queueTier == QueueTier.AUTOPLAY && !upcoming[it].smartShuffle }
        if (slots.size < 2) return null
        val auto = slots.map { upcoming[it] }
        val scored = auto.withIndex().map { (i, s) -> s to styled(s, TasteModel.score(s, 1.0 - i.toDouble() / auto.size, taste), style) }
        val order = sequence(scored, before, taste.profile::knows, taste.session.discoveryShare(), { taste.profile.traits(it.videoId) }, TasteModel.smoothness())
        if (order.map { it.videoId } == auto.map { it.videoId }) return null
        val out = upcoming.toMutableList()
        slots.forEachIndexed { k, at -> out[at] = order[k] }
        return out
    }

    /**
     * A shuffled order for [songs] that doesn't bunch artists: each artist's songs are spread
     * evenly through the list from a random start, with a little jitter so it doesn't feel
     * like a pattern. With a [profile], songs heard in the last few hours and songs the listener
     * usually skips go further back. Every other song is as likely to come early as the next.
     * Different every time, by [random].
     *
     * [smart] is Smart Shuffle's order: songs they play again and again come a little sooner, and
     * where how the songs sound is known, a song that would jar after the one before swaps with
     * its neighbour when that flows better. Plain shuffle leaves both out: the same favourites
     * kept opening a long playlist, and the same pairs kept following each other (#213, #264).
     */
    fun <T> shuffle(songs: List<T>, random: Random, profile: ListenerProfile?, smart: Boolean = false, song: (T) -> Song): List<T> {
        if (songs.size < 2) return songs
        fun push(item: T): Double {
            val p = profile ?: return 0.0
            val id = song(item).videoId
            val affinity = p.songAffinity(id)
            val back = p.fatigue(id) * FATIGUE_PUSH + (-affinity).coerceAtLeast(0.0) * SKIPPED_PUSH
            return if (smart) back - (affinity.coerceAtLeast(0.0) + p.repeats(id)) * LOVED_PULL else back
        }
        val placed = songs.groupBy { artistOf(song(it)) }.values.flatMap { group ->
            val n = group.size
            val start = random.nextDouble() / n
            group.shuffled(random)
                .sortedBy(::push)
                .mapIndexed { i, item ->
                    val jitter = (random.nextDouble() - 0.5) * 0.2 / n
                    item to (start + i.toDouble() / n + jitter + push(item))
                }
        }
        val spread = spaced(placed.sortedBy { it.second }.map { it.first }) { artistOf(song(it)) }
        return if (profile == null || !smart) spread else smoothed(spread, { artistOf(song(it)) }) { profile.traits(song(it).videoId) }
    }

    /**
     * [ordered] with jarring steps eased: where going from one song to the next is rough (see
     * [SongTraits.roughness]) and swapping the second with the one after it makes the three
     * flow better, without putting an artist next to itself, they swap. One pass, so the order
     * stays mostly as it was.
     */
    internal fun <T> smoothed(ordered: List<T>, key: (T) -> String, traits: (T) -> SongTraits?): List<T> {
        if (ordered.size < 3) return ordered
        val out = ordered.toMutableList()
        fun rough(a: Int, b: Int) = if (a < 0 || b >= out.size) 0.0 else SongTraits.roughness(traits(out[a]), traits(out[b]))
        fun sameArtist(a: Int, b: Int) = a >= 0 && b < out.size && key(out[a]) == key(out[b])
        for (i in 1 until out.size - 1) {
            if (rough(i - 1, i) < JARRING) continue
            val now = rough(i - 1, i) + rough(i, i + 1) + rough(i + 1, i + 2)
            java.util.Collections.swap(out, i, i + 1)
            val swapped = rough(i - 1, i) + rough(i, i + 1) + rough(i + 1, i + 2)
            val clash = sameArtist(i - 1, i) || sameArtist(i, i + 1) || sameArtist(i + 1, i + 2)
            if (swapped >= now - 0.05 || clash) java.util.Collections.swap(out, i, i + 1)
        }
        return out
    }

    /** [ordered] with a song that would follow its own artist moved to the next place where it doesn't. */
    internal fun <T> spaced(ordered: List<T>, key: (T) -> String): List<T> {
        // Each key worked out once: asked again at every comparison, a long list mostly by one
        // artist took seconds.
        val out = ArrayList<Pair<T, String>>(ordered.size)
        val waiting = ArrayList<Pair<T, String>>()
        for (item in ordered) {
            val k = key(item)
            if (out.isNotEmpty() && out.last().second == k) waiting += item to k
            else {
                out += item to k
                val next = waiting.indexOfFirst { it.second != k }
                if (next >= 0) out += waiting.removeAt(next)
            }
        }
        // What's left goes where it breaks the fewest runs. A key with no such place has none
        // until another key's song goes in.
        val noPlace = HashSet<String>()
        for (entry in waiting) {
            val k = entry.second
            val at = if (k in noPlace) null else (0..out.size).firstOrNull { i -> (i == 0 || out[i - 1].second != k) && (i == out.size || out[i].second != k) }
            noPlace.retainAll(setOf(k))
            if (at == null) noPlace += k
            out.add(at ?: out.size, entry)
        }
        return out.map { it.first }
    }

    /** [score] less what [song] loses for being unlike [style]. */
    internal fun styled(song: Song, score: Double, style: SongStyle.Target?): Double =
        if (style == null) score else score - STYLE * (1.0 - SongStyle.fit(SongStyle.of(song), style))

    /**
     * How much of its score (a chance, 0..1) a song can lose for being unlike what's being
     * played through. A song in another script than songs all in one loses about 0.16: enough
     * to go after the songs that match, not out of the queue.
     */
    const val STYLE = 0.25

    /** How far back a song heard just now goes, as a share of the list. */
    private const val FATIGUE_PUSH = 0.35
    /** How far back a song the listener always skips goes. */
    private const val SKIPPED_PUSH = 0.25
    /** How far forward a song they keep playing comes. */
    private const val LOVED_PULL = 0.08
    /** How much of its score a song can lose for following the one before it roughly. */
    private const val TRANSITION = 0.12
    /** Rougher than this, a step is worth easing in a shuffle. */
    private const val JARRING = 0.55

    private fun artistOf(song: Song) = ListeningSession.artistKey(song.artist).ifEmpty { "#" + song.videoId }
    private fun albumOf(song: Song) = (song.albumId ?: song.albumName?.lowercase())?.takeIf { it.isNotBlank() }
}
