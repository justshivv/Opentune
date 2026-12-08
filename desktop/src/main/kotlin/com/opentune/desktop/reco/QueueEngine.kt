package com.opentune.desktop.reco

import com.opentune.data.model.QueueTier
import com.opentune.data.model.Song
import kotlin.random.Random

/**
 * How the songs to come are chosen and put in order, for a radio and autoplay, after a skip, and
 * for shuffle. The phone's engine (QueueEngine there), on the desktop's queue. It works from three
 * things, all on this computer: the radios' picks, [TasteModel]'s chance that the listener plays
 * each one through (which takes in [ListenerProfile], the long view, and [ListeningSession], this
 * session), and a few rules for a queue that sounds right:
 *
 *  - the likeliest songs first, but not the same artist within [ARTIST_GAP] songs, nor two
 *    from one album in a row, where anything else can go there;
 *  - about [ListeningSession.Snapshot.discoveryShare] of the songs by artists new to the
 *    listener, more or fewer as this session shows they want;
 *  - the next radio follows what they played through rather than what they skipped;
 *  - a skip reorders AutoPlay's songs still to come, so the next ones follow what they let play;
 *  - where how the songs sound has been read ([SongTraits]), each one follows the last smoothly
 *    in tempo, key and energy, as far as the scores allow.
 */
object QueueEngine {
    /** The same artist isn't placed again within this many songs, where it can be helped. */
    const val ARTIST_GAP = 3

    /** How many songs the next radio is based on, the last queued one included. */
    const val MAX_SEEDS = 3

    /** How far back through the queue the other seeds can come from. */
    const val SEED_WINDOW = 12

    /** How far below the best song a song of the wanted kind (new or familiar) may score and still go first. */
    private const val SLACK = 0.15

    /**
     * AutoPlay's songs in the order to play them: [candidates] in the radios' blended order,
     * scored with [taste], then laid out by [sequence]. [before] is the queue they follow, whose
     * last few artists count for the spacing.
     */
    fun upNext(candidates: List<Song>, taste: TasteModel.Taste, before: List<Song> = emptyList()): List<Song> {
        if (candidates.size <= 1) return candidates
        val scored = candidates.withIndex().map { (i, s) -> s to TasteModel.score(s, 1.0 - i.toDouble() / candidates.size, taste) }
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
     * and earlier ones by other artists (see [queueSeeds]); songs the listener skipped this
     * session make way for ones they played through. After two or more of AutoPlay's songs
     * skipped in a row, the last song they played through leads instead, so the radio turns
     * back towards what they wanted.
     */
    fun seeds(queue: List<Song>, session: ListeningSession.Snapshot, usable: (Song) -> Boolean): List<Song> {
        val base = queueSeeds(queue, usable)
        if (base.isEmpty() || session.events.isEmpty()) return base
        val last = base.first()
        val liked = session.playedThrough.filter(usable)
        val others = (base.drop(1).filterNot { it.videoId in session.skippedIds } + liked)
            .filter { it.videoId != last.videoId }
            .distinctBy { artistOf(it) }
            .filter { artistOf(it) != artistOf(last) }
        val leader = liked.firstOrNull()?.takeIf { session.autoplaySkipStreak >= 2 && it.videoId != last.videoId }
        return if (leader != null) (listOf(leader, last) + others.filter { it.videoId != leader.videoId }).take(MAX_SEEDS)
        else (listOf(last) + others).take(MAX_SEEDS)
    }

    /**
     * The songs to base more radio on from the queue alone: the last one queued, then earlier
     * ones walking back through the end of the queue, one per artist, so a queue that moved
     * between artists carries on from all of them. [usable] says which songs have radio at all.
     */
    fun queueSeeds(queue: List<Song>, usable: (Song) -> Boolean): List<Song> {
        val last = queue.lastOrNull()?.takeIf(usable) ?: return emptyList()
        val picked = mutableListOf(last)
        val artists = mutableSetOf(artistOf(last))
        for (song in queue.dropLast(1).takeLast(SEED_WINDOW).asReversed()) {
            if (picked.size >= MAX_SEEDS) break
            if (!usable(song) || picked.any { it.videoId == song.videoId }) continue
            if (artists.add(artistOf(song))) picked += song
        }
        return picked
    }

    /**
     * One list from the radios of the seeds, [radios] in the seeds' order, the first seed's
     * first. A song scores for how high it sits in each radio (the first seed's radio counts
     * most), more when several radios agree on it, and a little more when its artist is already
     * in [queue]. Then no artist plays twice in a row where another can go between.
     */
    fun blend(radios: List<List<Song>>, queue: List<Song>): List<Song> {
        if (radios.size <= 1) return radios.firstOrNull().orEmpty()
        val known = queue.mapTo(HashSet()) { artistOf(it) }
        val scores = LinkedHashMap<String, Double>()
        val seen = HashMap<String, Int>()
        val songs = HashMap<String, Song>()
        radios.forEachIndexed { r, radio ->
            val weight = if (r == 0) 1.0 else OTHER_SEED_WEIGHT
            val list = radio.distinctBy { it.videoId }
            list.forEachIndexed { i, song ->
                songs.putIfAbsent(song.videoId, song)
                val agreeing = seen.merge(song.videoId, 1, Int::plus)!! - 1
                scores[song.videoId] = (scores[song.videoId] ?: 0.0) + weight * (1.0 - i.toDouble() / list.size) + agreeing * AGREE_BONUS
            }
        }
        val ranked = scores.entries
            .sortedByDescending { (id, score) -> score + if (artistOf(songs.getValue(id)) in known) FAMILIAR_BONUS else 0.0 }
            .map { songs.getValue(it.key) }
        return spaced(ranked, ::artistOf)
    }

    /**
     * After a skip: AutoPlay's songs in [upcoming] (the songs after the next one, which stays
     * as it is: it may be loading or fading in already) put back in order with what the
     * listener just did taken in. Other songs keep their places; AutoPlay's take the places
     * AutoPlay's had. Null when nothing would move.
     */
    fun steer(upcoming: List<Song>, taste: TasteModel.Taste, before: List<Song>): List<Song>? {
        val slots = upcoming.indices.filter { upcoming[it].queueTier == QueueTier.AUTOPLAY && !upcoming[it].smartShuffle }
        if (slots.size < 2) return null
        val auto = slots.map { upcoming[it] }
        val scored = auto.withIndex().map { (i, s) -> s to TasteModel.score(s, 1.0 - i.toDouble() / auto.size, taste) }
        val order = sequence(scored, before, taste.profile::knows, taste.session.discoveryShare(), { taste.profile.traits(it.videoId) }, TasteModel.smoothness())
        if (order.map { it.videoId } == auto.map { it.videoId }) return null
        val out = upcoming.toMutableList()
        slots.forEachIndexed { k, at -> out[at] = order[k] }
        return out
    }

    /**
     * A shuffled order for [songs] that doesn't bunch artists: each artist's songs are spread
     * evenly through the list from a random start, with a little jitter so it doesn't feel
     * like a pattern. With a [profile], what the listener does with each song moves it: songs
     * heard in the last few hours and songs they usually skip go further back, songs they play
     * again and again come a little sooner. Then, where how the songs sound is known, a song
     * that would jar after the one before swaps with its neighbour when that flows better.
     * Different every time, by [random].
     */
    fun <T> shuffle(songs: List<T>, random: Random, profile: ListenerProfile?, song: (T) -> Song): List<T> {
        if (songs.size < 2) return songs
        fun push(item: T): Double {
            val p = profile ?: return 0.0
            val id = song(item).videoId
            val affinity = p.songAffinity(id)
            return p.fatigue(id) * FATIGUE_PUSH +
                (if (affinity < 0) -affinity * SKIPPED_PUSH else -affinity * LOVED_PULL) -
                p.repeats(id) * LOVED_PULL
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
        return if (profile == null) spread else smoothed(spread, { artistOf(song(it)) }) { profile.traits(song(it).videoId) }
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
        val out = ArrayList<T>(ordered.size)
        val waiting = ArrayList<T>()
        for (item in ordered) {
            val k = key(item)
            if (out.isNotEmpty() && key(out.last()) == k) waiting += item
            else {
                out += item
                val next = waiting.indexOfFirst { key(it) != k }
                if (next >= 0) out += waiting.removeAt(next)
            }
        }
        // What's left goes where it breaks the fewest runs.
        for (item in waiting) {
            val k = key(item)
            val at = (0..out.size).firstOrNull { i -> (i == 0 || key(out[i - 1]) != k) && (i == out.size || key(out[i]) != k) } ?: out.size
            out.add(at, item)
        }
        return out
    }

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
    /** How much the other seeds' radios count against the first one's. */
    private const val OTHER_SEED_WEIGHT = 0.6
    private const val AGREE_BONUS = 0.25
    private const val FAMILIAR_BONUS = 0.15

    // A song with no artist named is nobody else's.
    private fun artistOf(song: Song) = ListeningSession.artistKey(song.artist).ifEmpty { "#" + song.videoId }
    private fun albumOf(song: Song) = (song.albumId ?: song.albumName?.lowercase())?.takeIf { it.isNotBlank() }
}
