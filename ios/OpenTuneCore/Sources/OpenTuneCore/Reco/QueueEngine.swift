import Foundation

/**
 * How the songs to come are chosen and put in order, for AutoPlay, after a
 * skip, and for shuffles. It works from three things, all on the phone: the
 * radios' picks, [TasteModel]'s chance that the listener plays each one through
 * (which takes in [ListenerProfile], the long view, and [ListeningSession],
 * this session), and a few rules for a queue that sounds right:
 *
 *  - the likeliest songs first, but not the same artist within [artistGap]
 *    songs, nor two from one album in a row, where anything else can go there;
 *  - about [ListeningSession.Snapshot.discoveryShare] of the songs by artists
 *    new to the listener, more or fewer as this session shows they want;
 *  - the next radio follows what they played through rather than what they skipped;
 *  - a skip reorders AutoPlay's songs still to come, so the next ones follow what they let play;
 *  - where how the songs sound has been read ([SongTraits]), each one follows
 *    the last smoothly in tempo, key and energy, as far as the scores allow.
 *
 * Foundation only, so it's tested on Linux; the same rules as Android's QueueEngine.
 */
public enum QueueEngine {
    /** The same artist isn't placed again within this many songs, where it can be helped. */
    public static let artistGap = 3

    /** How far below the best song a song of the wanted kind (new or familiar) may score and still go first. */
    private static let slack = 0.15
    /** How far back a song heard just now goes, as a share of the list. */
    private static let fatiguePush = 0.35
    /** How far back a song the listener always skips goes. */
    private static let skippedPush = 0.25
    /** How far forward a song they keep playing comes. */
    private static let lovedPull = 0.08
    /** How much of its score a song can lose for following the one before it roughly. */
    private static let transition = 0.12
    /** Rougher than this, a step is worth easing in a shuffle. */
    private static let jarring = 0.55

    /**
     * AutoPlay's songs in the order to play them: [candidates] in the radios'
     * blended order, scored by [model] with [taste], then laid out by [sequence].
     * [before] is the queue they follow, whose last few artists count for the spacing.
     */
    public static func upNext(_ candidates: [Song], taste: TasteModel.Taste, model: TasteModel, before: [Song] = []) -> [Song] {
        if candidates.count <= 1 { return candidates }
        let w = model.current
        let scored = candidates.enumerated().map {
            ($0.element, TasteModel.score($0.element, radioRank: 1 - Double($0.offset) / Double(candidates.count), taste, w))
        }
        return sequence(scored, before: before, known: taste.profile.knows, discovery: taste.session.discoveryShare(base: taste.discovery),
                        traits: { taste.profile.traits($0.videoId) }, smoothness: TasteModel.smoothness(w))
    }

    /**
     * [scored] songs (each with its chance of being played through) in play
     * order. Each place takes the best song left that keeps the artist and album
     * rules, preferring a new artist while fewer than [discovery] of the songs so
     * far are new, or a familiar one otherwise, as long as it scores within
     * [slack] of the best. When nothing keeps the rules, the rules loosen rather
     * than the queue stopping. [known] says which artists the listener has played.
     *
     * Where [traits] knows how two songs sound, a song that would follow the one
     * before it roughly (see [SongTraits.roughness]) loses up to [transition] of
     * its score for that place (times [smoothness], how much flowing matters to
     * this listener), so a song a little less likely but smoother can go first.
     */
    public static func sequence(
        _ scored: [(Song, Double)],
        before: [Song],
        known: (String) -> Bool,
        discovery: Double,
        traits: (Song) -> SongTraits? = { _ in nil },
        smoothness: Double = 1
    ) -> [Song] {
        var pool = scored.distinct(by: \.0.videoId).stableSorted(descending: true) { $0.1 }
        var out: [Song] = []
        var recent = before.suffix(artistGap - 1).map(ArtistName.of)
        var lastAlbum = before.last.flatMap(albumOf)
        var previous = before.last.flatMap(traits)
        var fresh = 0
        while !pool.isEmpty {
            func keeps(_ s: Song, _ gap: Int) -> Bool {
                !recent.suffix(gap).contains(ArtistName.of(s)) && (albumOf(s) == nil || albumOf(s) != lastAlbum)
            }
            var eligible = pool.filter { keeps($0.0, artistGap - 1) }
            if eligible.isEmpty { eligible = pool.filter { keeps($0.0, 1) } }
            if eligible.isEmpty { eligible = pool }
            let here: [(Song, Double)]
            if let from = previous {
                here = eligible.map { ($0.0, $0.1 - transition * smoothness * SongTraits.roughness(from, traits($0.0))) }
                    .stableSorted(descending: true) { $0.1 }
            } else {
                here = eligible
            }
            let best = here[0]
            // The first song is a familiar one where the scores allow; new artists come in after.
            let wantNew = Double(fresh) < discovery * Double(out.count)
            let song = (here.first { !known($0.0.artist) == wantNew && $0.1 >= best.1 - slack } ?? best).0
            pool.removeAll { $0.0.videoId == song.videoId }
            out.append(song)
            if !known(song.artist) { fresh += 1 }
            recent.append(ArtistName.of(song))
            if recent.count > artistGap { recent.removeFirst(recent.count - artistGap) }
            lastAlbum = albumOf(song)
            previous = traits(song)
        }
        return out
    }

    /**
     * The songs to base more radio on, the first counting most. Normally the
     * queue's last song and earlier ones by other artists (see [Autoplay.seeds]);
     * songs the listener skipped this session make way for ones they played
     * through. After two or more of AutoPlay's songs skipped in a row, the last
     * song they played through leads instead, so the radio turns back towards
     * what they wanted.
     */
    public static func seeds(_ queue: [Song], session: ListeningSession.Snapshot, usable: (Song) -> Bool = { _ in true }) -> [Song] {
        let base = Autoplay.seeds(queue, usable: usable)
        guard let last = base.first, !session.events.isEmpty else { return base }
        let liked = session.playedThrough.filter(usable)
        let others = (base.dropFirst().filter { !session.skippedIds.contains($0.videoId) } + liked)
            .filter { $0.videoId != last.videoId }
            .distinct(by: ArtistName.of)
            .filter { ArtistName.of($0) != ArtistName.of(last) }
        if let leader = liked.first, session.autoplaySkipStreak >= 2, leader.videoId != last.videoId {
            return Array(([leader, last] + others.filter { $0.videoId != leader.videoId }).prefix(Autoplay.maxSeeds))
        }
        return Array(([last] + others).prefix(Autoplay.maxSeeds))
    }

    /**
     * After a skip: AutoPlay's songs in [upcoming] (the songs after the next
     * one, which stays as it is: it may be loading already) put back in order
     * with what the listener just did taken in. Other songs keep their places;
     * AutoPlay's take the places AutoPlay's had. Nil when nothing would move.
     */
    public static func steer(_ upcoming: [Song], tier: (Song) -> QueueTier, taste: TasteModel.Taste, model: TasteModel, before: [Song]) -> [Song]? {
        let slots = upcoming.indices.filter { tier(upcoming[$0]) == .autoplay }
        if slots.count < 2 { return nil }
        let auto = slots.map { upcoming[$0] }
        let order = upNextOrder(auto, taste: taste, model: model, before: before)
        if order.map(\.videoId) == auto.map(\.videoId) { return nil }
        var out = upcoming
        for (k, at) in slots.enumerated() { out[at] = order[k] }
        return out
    }

    /** [upNext] for songs already in the queue: the same scoring and order, every song kept. */
    private static func upNextOrder(_ songs: [Song], taste: TasteModel.Taste, model: TasteModel, before: [Song]) -> [Song] {
        let order = upNext(songs, taste: taste, model: model, before: before)
        // Repeats of one song (added twice) are kept, after the order.
        var left = songs
        for s in order { if let i = left.firstIndex(where: { $0.videoId == s.videoId }) { left.remove(at: i) } }
        return order + left
    }

    /**
     * A shuffled order for [items] that doesn't bunch artists: each artist's
     * songs are spread evenly through the list from a random start, with a
     * little jitter so it doesn't feel like a pattern. With a [profile], what the
     * listener does with each song moves it: songs heard in the last few hours
     * and songs they usually skip go further back, songs they play again and
     * again come a little sooner. Then, where how the songs sound is known, a
     * song that would jar after the one before swaps with its neighbour when that
     * flows better. Different every time, by [random].
     */
    public static func shuffle<T, R: RandomNumberGenerator>(_ items: [T], using random: inout R, profile: ListenerProfile?, song: (T) -> Song) -> [T] {
        if items.count < 2 { return items }
        func push(_ item: T) -> Double {
            guard let p = profile else { return 0 }
            let id = song(item).videoId
            let affinity = p.songAffinity(id)
            return p.fatigue(id) * fatiguePush + (affinity < 0 ? -affinity * skippedPush : -affinity * lovedPull) - p.repeats(id) * lovedPull
        }
        var groups: [String: [T]] = [:]
        var order: [String] = []
        for item in items {
            let k = ArtistName.of(song(item))
            if groups[k] == nil { order.append(k) }
            groups[k, default: []].append(item)
        }
        var placed: [(T, Double)] = []
        for k in order {
            let group = groups[k]!
            let n = Double(group.count)
            let start = Double.random(in: 0..<1, using: &random) / n
            let mixed = group.shuffled(using: &random).stableSorted(by: push)
            for (i, item) in mixed.enumerated() {
                let jitter = (Double.random(in: 0..<1, using: &random) - 0.5) * 0.2 / n
                placed.append((item, start + Double(i) / n + jitter + push(item)))
            }
        }
        let spread = spaced(placed.stableSorted { $0.1 }.map(\.0)) { ArtistName.of(song($0)) }
        guard let profile else { return spread }
        return smoothed(spread, key: { ArtistName.of(song($0)) }) { profile.traits(song($0).videoId) }
    }

    /** [shuffle] with the system's random numbers. */
    public static func shuffle<T>(_ items: [T], profile: ListenerProfile?, song: (T) -> Song) -> [T] {
        var random = SystemRandomNumberGenerator()
        return shuffle(items, using: &random, profile: profile, song: song)
    }

    /**
     * [ordered] with jarring steps eased: where going from one song to the next
     * is rough (see [SongTraits.roughness]) and swapping the second with the one
     * after it makes the three flow better, without putting an artist next to
     * itself, they swap. One pass, so the order stays mostly as it was.
     */
    static func smoothed<T>(_ ordered: [T], key: (T) -> String, traits: (T) -> SongTraits?) -> [T] {
        if ordered.count < 3 { return ordered }
        var out = ordered
        func rough(_ a: Int, _ b: Int) -> Double { a < 0 || b >= out.count ? 0 : SongTraits.roughness(traits(out[a]), traits(out[b])) }
        func sameArtist(_ a: Int, _ b: Int) -> Bool { a >= 0 && b < out.count && key(out[a]) == key(out[b]) }
        for i in 1..<(out.count - 1) {
            if rough(i - 1, i) < jarring { continue }
            let now = rough(i - 1, i) + rough(i, i + 1) + rough(i + 1, i + 2)
            out.swapAt(i, i + 1)
            let swapped = rough(i - 1, i) + rough(i, i + 1) + rough(i + 1, i + 2)
            let clash = sameArtist(i - 1, i) || sameArtist(i, i + 1) || sameArtist(i + 1, i + 2)
            if swapped >= now - 0.05 || clash { out.swapAt(i, i + 1) }
        }
        return out
    }

    /** [ordered] with a song that would follow its own artist moved to the next place where it doesn't. */
    static func spaced<T>(_ ordered: [T], key: (T) -> String) -> [T] {
        var out: [T] = []
        var waiting: [T] = []
        for item in ordered {
            let k = key(item)
            if let last = out.last, key(last) == k {
                waiting.append(item)
            } else {
                out.append(item)
                if let next = waiting.firstIndex(where: { key($0) != k }) { out.append(waiting.remove(at: next)) }
            }
        }
        // What's left goes where it breaks the fewest runs.
        for item in waiting {
            let k = key(item)
            let at = (0...out.count).first { i in (i == 0 || key(out[i - 1]) != k) && (i == out.count || key(out[i]) != k) } ?? out.count
            out.insert(item, at: at)
        }
        return out
    }

    private static func albumOf(_ song: Song) -> String? {
        guard let a = song.albumId ?? song.albumName?.lowercased(), !a.trimmingCharacters(in: .whitespaces).isEmpty else { return nil }
        return a
    }
}

/** The radio that carries the music on once the queue runs out: which songs it's asked for, and how their radios are blended. */
public enum Autoplay {
    /** How many songs' radios are asked for at once. */
    public static let maxSeeds = 3
    /** How far back through the queue the other seeds can come from. */
    static let seedWindow = 12
    private static let otherSeedWeight = 0.6
    private static let agreeBonus = 0.25
    private static let familiarBonus = 0.15

    /**
     * The songs to base more radio on: the last one queued, then earlier ones
     * walking back through the end of the queue, one per artist, so a queue
     * that moved between artists carries on from all of them, not only the
     * last. [usable] says which songs have radio at all.
     */
    public static func seeds(_ queue: [Song], usable: (Song) -> Bool = { _ in true }) -> [Song] {
        guard let last = queue.last, usable(last) else { return [] }
        var picked = [last]
        var artists: Set<String> = [ArtistName.of(last)]
        for song in queue.dropLast().suffix(seedWindow).reversed() {
            if picked.count >= maxSeeds { break }
            if !usable(song) || picked.contains(where: { $0.videoId == song.videoId }) { continue }
            if artists.insert(ArtistName.of(song)).inserted { picked.append(song) }
        }
        return picked
    }

    /**
     * One list from the radios of [seeds]' songs, [radios] in the same order,
     * the last song's first. A song scores for how high it sits in each radio
     * (the last song's radio counts most), more when several radios agree on
     * it, and a little more when its artist is already in [queue]. Then no
     * artist plays twice in a row where another can go between.
     */
    public static func blend(_ radios: [[Song]], queue: [Song]) -> [Song] {
        if radios.count <= 1 { return radios.first ?? [] }
        let known = Set(queue.map(ArtistName.of))
        var scores: [String: Double] = [:]
        var firstSeen: [String] = []
        var seen: [String: Int] = [:]
        var songs: [String: Song] = [:]
        for (r, radio) in radios.enumerated() {
            let weight = r == 0 ? 1 : otherSeedWeight
            let list = radio.distinct(by: \.videoId)
            for (i, song) in list.enumerated() {
                if songs[song.videoId] == nil { songs[song.videoId] = song; firstSeen.append(song.videoId) }
                let agreeing = seen[song.videoId, default: 0]
                seen[song.videoId] = agreeing + 1
                scores[song.videoId, default: 0] += weight * (1 - Double(i) / Double(list.count)) + Double(agreeing) * agreeBonus
            }
        }
        let ranked = firstSeen.stableSorted(descending: true) { id in
            scores[id]! + (known.contains(ArtistName.of(songs[id]!)) ? familiarBonus : 0)
        }.map { songs[$0]! }
        return spreadArtists(ranked)
    }

    /** [ranked] in order, except a song by the artist just placed waits for the next song by someone else. */
    static func spreadArtists(_ ranked: [Song]) -> [Song] {
        var out: [Song] = []
        var waiting: [Song] = []
        for song in ranked {
            if let last = out.last, ArtistName.of(last) == ArtistName.of(song) {
                waiting.append(song)
                continue
            }
            out.append(song)
            if let next = waiting.firstIndex(where: { ArtistName.of($0) != ArtistName.of(song) }) { out.append(waiting.remove(at: next)) }
        }
        return out + waiting
    }
}
