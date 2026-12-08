import Foundation

/**
 * What the listener did with each song since they sat down to listen: played
 * it through, skipped it, or stopped part way. A pause of more than [gapMs]
 * starts a new session. It stays in memory only; [ListenerProfile] is the long
 * view, this is the mood right now, so the songs to come can follow it (see
 * [QueueEngine]).
 */
public final class ListeningSession: @unchecked Sendable {
    public enum Outcome: String, Sendable { case through, skipped, partial }

    /**
     * One song's end. [familiar] when the listener had played its artist before
     * this listen of it, so the engine can tell how they take to artists new to them.
     */
    public struct Event: Sendable {
        public var song: Song
        public var artist: String
        public var tier: QueueTier
        public var outcome: Outcome
        public var familiar: Bool
        public var at: Int64
    }

    /** A break this long starts a new session. */
    public static let gapMs: Int64 = 30 * 60_000
    /** Under this, a song was skipped (the same line [TasteModel] learns from). */
    public static let skipMs: Int64 = 30_000
    /** A long song counts as played through after this much. */
    public static let throughCapMs: Int64 = 120_000
    private static let maxEvents = 200

    private let lock = NSLock()
    private var events: [Event] = []

    public init() {}

    /** How a listen of [heardMs] went, for a song [lengthMs] long (nil when unknown). */
    public static func outcome(heardMs: Int64, lengthMs: Int64?) -> Outcome {
        if heardMs < skipMs { return .skipped }
        if let lengthMs, lengthMs > 0, heardMs >= min(lengthMs * 6 / 10, throughCapMs) { return .through }
        return .partial
    }

    /** A song ended after [heardMs] of listening. Songs barely started (under a second) don't count. */
    public func record(_ song: Song, tier: QueueTier, heardMs: Int64, lengthMs: Int64?, familiar: Bool, now: Int64 = epochMs()) {
        guard heardMs >= 1_000 else { return }
        let event = Event(song: song, artist: ArtistName.key(song.artist), tier: tier,
                          outcome: Self.outcome(heardMs: heardMs, lengthMs: lengthMs), familiar: familiar, at: now)
        lock.lock(); defer { lock.unlock() }
        if let last = events.last, now - last.at > Self.gapMs { events.removeAll() }
        events.append(event)
        if events.count > Self.maxEvents { events.removeFirst(events.count - Self.maxEvents) }
    }

    /** This session as it stands; empty after a long enough break. */
    public func snapshot(now: Int64 = epochMs()) -> Snapshot {
        lock.lock(); defer { lock.unlock() }
        guard let last = events.last, now - last.at <= Self.gapMs else { return Snapshot([]) }
        return Snapshot(events)
    }

    func clear() { lock.lock(); events.removeAll(); lock.unlock() }

    /** A session's events, oldest first, and what they add up to. */
    public struct Snapshot: Sendable {
        public static let discovery = 0.3
        public static let minDiscovery = 0.1
        public static let maxDiscovery = 0.5
        /** How many recent songs set the session's sound. */
        static let moodSongs = 3

        public let events: [Event]
        /** Skips per artist this session. */
        public let artistSkips: [String: Int]
        /** Artists played through this session. */
        public let artistsThrough: Set<String>
        public let skippedIds: Set<String>
        /** Songs played through, the latest first. */
        public let playedThrough: [Song]
        /** Songs skipped, the latest first. */
        public let skipped: [Song]
        /** AutoPlay's songs skipped in a row, counting back from the latest of its songs. */
        public let autoplaySkipStreak: Int

        public init(_ events: [Event]) {
            self.events = events
            let skips = events.filter { $0.outcome == .skipped }
            artistSkips = skips.reduce(into: [:]) { $0[$1.artist, default: 0] += 1 }
            artistsThrough = Set(events.filter { $0.outcome == .through }.map(\.artist))
            skippedIds = Set(skips.map(\.song.videoId))
            playedThrough = events.reversed().filter { $0.outcome == .through }.map(\.song).distinct(by: \.videoId)
            skipped = events.reversed().filter { $0.outcome == .skipped }.map(\.song).distinct(by: \.videoId)
            autoplaySkipStreak = events.reversed().filter { $0.tier == .autoplay }.prefix { $0.outcome == .skipped }.count
        }

        public func skipsOf(_ artist: String) -> Int { artistSkips[ArtistName.key(artist)] ?? 0 }
        public func playedThrough(_ artist: String) -> Bool { artistsThrough.contains(ArtistName.key(artist)) }

        /**
         * -1...1: how [t] fits the sound of this session: close to the last few
         * songs let play (tempo, key, energy; see [SongTraits.roughness]) and away
         * from the last few skipped. 0 when [t] or this session's songs haven't been read.
         */
        public func flow(_ t: SongTraits?, traits: (String) -> SongTraits?) -> Double {
            guard let t else { return 0 }
            func closeness(_ songs: [Song]) -> Double? {
                var read: [SongTraits] = []
                for s in songs {
                    if let r = traits(s.videoId) { read.append(r) }
                    if read.count >= Self.moodSongs { break }
                }
                if read.isEmpty { return nil }
                var sum = 0.0, weight = 0.0
                for (i, r) in read.enumerated() {
                    let w = 1.0 / Double(i + 1)
                    sum += (1 - SongTraits.roughness(r, t)) * w
                    weight += w
                }
                return sum / weight
            }
            let liked = closeness(playedThrough)
            let disliked = closeness(skipped)
            if liked == nil, disliked == nil { return 0 }
            let toward = liked.map { $0 * 2 - 1 } ?? 0
            let away = disliked.map { max($0 * 2 - 1, 0) } ?? 0
            return (toward - 0.5 * away).clamped(-1, 1)
        }

        /**
         * The share of AutoPlay's songs that should be by artists new to the
         * listener: [base], what their habits over many sessions say (see
         * [ListeningHabits.discovery]), fewer when they skip new artists more than
         * familiar ones this session, more when they let new ones play. Needs a
         * couple of each before this session moves it.
         */
        public func discoveryShare(base: Double = Snapshot.discovery) -> Double {
            let auto = events.filter { $0.tier == .autoplay && $0.outcome != .partial }
            let fresh = auto.filter { !$0.familiar }
            let known = auto.filter(\.familiar)
            if fresh.count < 2 { return base }
            func rate(_ list: [Event], otherwise: Double) -> Double {
                list.count < 2 ? otherwise : Double(list.filter { $0.outcome == .through }.count) / Double(list.count)
            }
            let freshRate = rate(fresh, otherwise: 0.5)
            let knownRate = rate(known, otherwise: 0.7)
            // Against what's usual (half of new artists let play, seven in ten of known ones).
            let ratio = ((freshRate + 0.1) / (knownRate + 0.1)) / ((0.5 + 0.1) / (0.7 + 0.1))
            return (base * ratio).clamped(Self.minDiscovery, Self.maxDiscovery)
        }
    }
}
