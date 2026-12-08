import Foundation

/**
 * What the listener keeps listening to, learned on the phone from what they
 * let play and what they skip, and used to put the radio's picks in order.
 *
 * Each pick is described by a few numbers (how high the radio placed it, how
 * much of this artist they play and how much of it they finish, whether
 * they've skipped this song before, liked it, whether it's a video or a
 * version; how much of the artist they play lately and at this time of day,
 * whether they skipped or let the artist play earlier this session, and
 * whether they heard the song in the last few hours; how that song itself has
 * gone, and whether they play it again soon after; how many liked songs and
 * how much of their most played playlists are by the artist; and how it sounds
 * against what they let play, over months and this session), and a logistic
 * model turns those into the chance it gets played through. Every song played
 * through or skipped moves the model's weights a little towards the right
 * answer (online gradient descent), so the order improves as they listen. It
 * starts from weights that already lean the sensible way, so it's useful from
 * the first song. Nothing leaves the phone. The same model as Android's.
 */
public final class TasteModel: @unchecked Sendable {
    /** What's known about the listener's history, gathered once per ranking. */
    public final class Taste: @unchecked Sendable {
        public let liked: Set<String>
        /** This session so far (see [ListeningSession]). */
        public let session: ListeningSession.Snapshot
        /** The long view of the same history (see [ListenerProfile]). */
        public let profile: ListenerProfile
        /** The share of new artists the listener's habits ask for (see [ListeningHabits.discovery]). */
        public let discovery: Double
        private let playlistLiftOf: (String) -> Double
        private let lock = NSLock()
        private var lifts: [String: Double] = [:]
        var artistPlays: [String: Int] = [:]
        var artistFinished: [String: Double] = [:]
        var songSkips: [String: Int] = [:]
        var songPlays: [String: Int] = [:]
        let maxArtistPlays: Int

        /** [records] newest first. */
        public init(
            _ records: [PlayRecord],
            liked: Set<String>,
            session: ListeningSession.Snapshot = ListeningSession.Snapshot([]),
            profile: ListenerProfile,
            discovery: Double = ListeningSession.Snapshot.discovery,
            playlistLift: @escaping (String) -> Double = { _ in 0 }
        ) {
            self.liked = liked
            self.session = session
            self.profile = profile
            self.discovery = discovery
            playlistLiftOf = playlistLift
            for r in records {
                let a = ArtistName.key(r.song.artist)
                artistPlays[a, default: 0] += 1
                let length = r.song.durationMs
                // How much of the song was heard; a listen from before that was kept counts as most of it.
                let done = length > 0 && r.listenedMs != nil ? (Double(r.listenedMs!) / Double(length)).clamped(0, 1) : 0.6
                artistFinished[a, default: 0] += done
                songPlays[r.song.videoId, default: 0] += 1
                if let heard = r.listenedMs, heard >= 1, heard < ListeningSession.skipMs { songSkips[r.song.videoId, default: 0] += 1 }
            }
            maxArtistPlays = artistPlays.values.max() ?? 0
        }

        func playlistLift(_ artist: String) -> Double {
            lock.lock()
            if let v = lifts[artist] { lock.unlock(); return v }
            lock.unlock()
            let v = playlistLiftOf(artist)
            lock.lock(); lifts[artist] = v; lock.unlock()
            return v
        }

        func traits(_ song: Song) -> SongTraits? { profile.traits(song.videoId) }
    }

    static let features = 20
    static let start: [Double] = [
        0.2, // bias
        1.6, // the radio's own rank, 1 at the top
        0.9, // how much of this artist is played (log, scaled)
        1.2, // how much of this artist's songs are finished
        -2.2, // skipped this song before
        1.0, // liked
        -0.5, // a music video
        -0.6, // a version (live, slowed, cover...)
        0.3, // never played: something new
        0.8, // how much of this artist is played lately (recent months count more)
        -1.6, // this artist skipped earlier this session (twice counts fully)
        0.5, // this artist played through earlier this session
        0.4, // this artist is played at this time of day more than at others
        -0.8, // this song heard in the last few hours
        1.2, // this song's own record: let play again and again (1) or skipped each time (-1)
        0.8, // played again soon after hearing it, more than once
        0.7, // the artist of many liked songs
        0.5, // the artist of playlists played most lately
        0.6, // sounds like the songs the listener lets play (tempo, energy, key)
        0.7, // sounds like this session's songs let play, and unlike those skipped
    ]
    private static let rate = 0.05
    /** Where the session-flow feature is in [features]. */
    private static let flow = 19
    private static let l2 = 0.001
    private static let key = "reco.tasteWeights"

    private let lock = NSLock()
    private var weights: [Double]
    private let defaults: UserDefaults?

    /** Kept in [defaults], or in memory only when nil. */
    public init(defaults: UserDefaults?) {
        self.defaults = defaults
        let saved = defaults?.array(forKey: Self.key) as? [Double]
        weights = saved?.count == Self.features ? saved! : Self.start
    }

    static func features(_ song: Song, radioRank: Double, _ taste: Taste) -> [Double] {
        let a = ArtistName.key(song.artist)
        let plays = taste.artistPlays[a] ?? 0
        let finished = plays > 0 ? (taste.artistFinished[a] ?? 0) / Double(plays) : 0.5
        let p = taste.profile
        return [
            1,
            radioRank,
            taste.maxArtistPlays > 0 ? log(1 + Double(plays)) / log(1 + Double(taste.maxArtistPlays)) : 0,
            finished - 0.5,
            (taste.songSkips[song.videoId] ?? 0) > 0 ? 1 : 0,
            taste.liked.contains(song.videoId) ? 1 : 0,
            song.isVideo ? 1 : 0,
            SongVersion.isVersion(song) ? 1 : 0,
            (taste.songPlays[song.videoId] ?? 0) == 0 ? 1 : 0,
            p.artistAffinity(song.artist),
            Double(min(taste.session.skipsOf(song.artist), 2)) / 2,
            taste.session.playedThrough(song.artist) ? 1 : 0,
            p.timeOfDayLift(song.artist),
            p.fatigue(song.videoId),
            p.songAffinity(song.videoId),
            p.repeats(song.videoId),
            p.likedArtist(song.artist),
            taste.playlistLift(song.artist),
            p.sound.fit(taste.traits(song)),
            taste.session.flow(taste.traits(song), traits: p.traits),
        ]
    }

    /** The weights now. */
    var current: [Double] { lock.lock(); defer { lock.unlock() }; return weights }

    /** The chance [song] is played through, 0...1. */
    public func score(_ song: Song, radioRank: Double, _ taste: Taste) -> Double {
        Self.score(song, radioRank: radioRank, taste, current)
    }

    static func score(_ song: Song, radioRank: Double, _ taste: Taste, _ w: [Double]) -> Double {
        let x = features(song, radioRank: radioRank, taste)
        var z = 0.0
        for i in 0..<Self.features { z += w[i] * x[i] }
        return 1 / (1 + exp(-z))
    }

    /** [picks] (the radio's order) put in the order they're most likely to be played through. */
    public func rank(_ picks: [Song], _ taste: Taste) -> [Song] {
        if picks.count <= 1 { return picks }
        let w = current
        return picks.enumerated()
            .map { ($0.element, Self.score($0.element, radioRank: 1 - Double($0.offset) / Double(picks.count), taste, w)) }
            .stableSorted(descending: true) { $0.1 }
            .map(\.0)
    }

    /**
     * A song finished: [playedThrough] when it was listened to, false when it
     * was skipped early. The weights take one small step towards that, [weight]
     * of a full step: a full one for a song the queue chose (AutoPlay), less for
     * one the listener chose, which says less about the queue's choices but
     * still says what they like now. So the model keeps following their habits.
     */
    public func learn(_ song: Song, playedThrough: Bool, _ taste: Taste, radioRank: Double = 0.5, weight: Double = 1) {
        lock.lock()
        var w = weights
        let x = Self.features(song, radioRank: radioRank, taste)
        let p = Self.score(song, radioRank: radioRank, taste, w)
        let err = (playedThrough ? 1.0 : 0.0) - p
        for i in 0..<Self.features { w[i] += Self.rate * weight * (err * x[i] - Self.l2 * w[i]) }
        weights = w
        lock.unlock()
        defaults?.set(w, forKey: Self.key)
    }

    /**
     * How much this listener cares that each song flows from the last (tempo,
     * key, energy), as the model has learned it: 1 to start, more as songs that
     * flowed were let play and ones that jarred were skipped, less if it made no
     * difference. 0.25...2.
     */
    public func smoothness() -> Double { Self.smoothness(current) }

    static func smoothness(_ w: [Double]) -> Double { (w[flow] / start[flow]).clamped(0.25, 2) }

    func reset() { lock.lock(); weights = Self.start; lock.unlock() }
}
