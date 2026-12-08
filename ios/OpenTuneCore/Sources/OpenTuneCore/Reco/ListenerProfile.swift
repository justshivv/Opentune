import Foundation

/**
 * The listener's long-run taste, read from their listening history on the phone:
 *  - how much each artist is played, counting recent months more than old ones
 *    (a listen loses half its weight every [halfLifeMs]) and a song let play
 *    more than one skipped;
 *  - which artists they play at this time of day more than at others;
 *  - when each song was last played, so what was heard an hour ago can wait;
 *  - each song's own record: let play or skipped, and played again soon after
 *    (a repeat says more than any single listen);
 *  - which artists their liked songs are by;
 *  - how the songs they let play sound (see [SoundTaste]), where that's been read.
 *
 * Built from a snapshot and never changed, so it can be read from any thread.
 */
public final class ListenerProfile: @unchecked Sendable {
    /** A listen counts half as much after this long. */
    public static let halfLifeMs: Int64 = 45 * 24 * 60 * 60_000
    /** How fast a song played recently becomes fresh again. */
    public static let fatigueMs: Int64 = 8 * 60 * 60_000
    /** Played again within this long counts as a repeat. */
    public static let repeatWithinMs: Int64 = 6 * 60 * 60_000
    /** The most listens read for the sound of the listener's taste. */
    private static let maxHeard = 3_000
    private static let parts = 4
    /** Weighted listens of an artist needed before the time of day says anything. */
    private static let minForTime = 4.0

    public let now: Int64
    /** How a song sounds, where known (see [SongTraitStore]). */
    public let traits: (String) -> SongTraits?
    /** How the songs they let play sound. */
    public let sound: SoundTaste

    private let calendar: Calendar
    private var artistScore: [String: Double] = [:]
    private var artistByPart: [String: [Double]] = [:]
    private var partTotals = [Double](repeating: 0, count: ListenerProfile.parts)
    private var lastPlayed: [String: Int64] = [:]
    private var songScore: [String: Double] = [:]
    private var songRepeats: [String: Double] = [:]
    private var likedArtists: [String: Int] = [:]
    private let maxLiked: Int
    private let maxScore: Double

    /**
     * [records] newest first. [liked] holds the artists of the listener's liked
     * songs, one entry a song.
     */
    public init(
        _ records: [PlayRecord],
        now: Int64 = epochMs(),
        zone: TimeZone = .current,
        liked: [String] = [],
        traits: @escaping (String) -> SongTraits? = { _ in nil }
    ) {
        self.now = now
        self.traits = traits
        var cal = Calendar(identifier: .gregorian)
        cal.timeZone = zone
        calendar = cal
        var heard: [(SongTraits, Double)] = []
        // Records come newest first: the play after each one (in time) is the one seen just before it.
        var nextPlay: [String: Int64] = [:]
        for r in records {
            let artist = ArtistName.key(r.song.artist)
            if artist.isEmpty { continue }
            let id = r.song.videoId
            let playedAt = epochMs(r.playedAt)
            let age = max(now - playedAt, 0)
            let decay = pow(0.5, Double(age) / Double(Self.halfLifeMs))
            let engaged = Self.engagement(r)
            artistScore[artist, default: 0] += decay * engaged
            if engaged > 0 {
                let part = Self.part(of: playedAt, cal)
                artistByPart[artist, default: [Double](repeating: 0, count: Self.parts)][part] += decay
                partTotals[part] += decay
            }
            if playedAt > lastPlayed[id] ?? .min { lastPlayed[id] = playedAt }
            songScore[id, default: 0] += decay * engaged
            // Played again within a few hours of this listen, and this one wasn't a skip: a repeat.
            if let later = nextPlay[id], engaged > 0, (1...Self.repeatWithinMs).contains(later - playedAt) {
                songRepeats[id, default: 0] += decay
            }
            nextPlay[id] = playedAt
            if engaged > 0, heard.count < Self.maxHeard, let t = traits(id) { heard.append((t, decay * engaged)) }
        }
        maxScore = max(artistScore.values.max() ?? 0, 0)
        for artist in liked {
            let a = ArtistName.key(artist)
            if !a.isEmpty { likedArtists[a, default: 0] += 1 }
        }
        maxLiked = likedArtists.values.max() ?? 0
        sound = SoundTaste(heard)
    }

    /** How much one listen says the listener wanted it: a skip takes away, a song let play adds. */
    static func engagement(_ r: PlayRecord) -> Double {
        // A listen from before listening time was kept: heard, but how much isn't known.
        guard let heard = r.listenedMs, heard > 0 else { return 0.6 }
        if heard < ListeningSession.skipMs { return -0.5 }
        let length = r.song.durationMs
        if length > 0 { return 0.25 + (Double(heard) / Double(length)).clamped(0, 1) }
        return 0.85
    }

    /**
     * -1...1: how this song itself has gone, recent listens counting most:
     * towards 1 for one played through again and again, towards -1 for one
     * skipped each time. 0 when never played.
     */
    public func songAffinity(_ videoId: String) -> Double { songScore[videoId].map { tanh($0 / 2.5) } ?? 0 }

    /** 0...1: how often the listener has played this song again soon after hearing it. */
    public func repeats(_ videoId: String) -> Double { songRepeats[videoId].map { 1 - exp(-$0 / 1.5) } ?? 0 }

    /** 0...1: how many of the listener's liked songs are by this artist, the most at 1. */
    public func likedArtist(_ artist: String) -> Double {
        guard let n = likedArtists[ArtistName.key(artist)], maxLiked > 0 else { return 0 }
        return log(1 + Double(n)) / log(1 + Double(maxLiked))
    }

    /** 0...1: how much this artist is played lately, the most played at 1. */
    public func artistAffinity(_ artist: String) -> Double {
        guard let raw = artistScore[ArtistName.key(artist)] else { return 0 }
        let s = max(raw, 0)
        // Listens from long ago decay to almost nothing; log1p keeps tiny weights apart.
        return maxScore <= 1e-12 ? 0 : (log1p(s) / log1p(maxScore)).clamped(0, 1)
    }

    /** Whether the listener has played this artist before. */
    public func knows(_ artist: String) -> Bool { artistScore[ArtistName.key(artist)] != nil }

    /**
     * -1...1: how much more of this artist's listening falls in this part of the
     * day (night, morning, afternoon, evening) than the listener's listening as a
     * whole does. 0 with too little to tell.
     */
    public func timeOfDayLift(_ artist: String, at: Int64? = nil) -> Double {
        guard let parts = artistByPart[ArtistName.key(artist)] else { return 0 }
        let total = parts.reduce(0, +)
        let all = partTotals.reduce(0, +)
        if total < Self.minForTime || all <= 0 { return 0 }
        let part = Self.part(of: at ?? now, calendar)
        return ((parts[part] / total - partTotals[part] / all) * 2).clamped(-1, 1)
    }

    /** 0...1: 1 for a song played just now, falling away over the next day or so. */
    public func fatigue(_ videoId: String, at: Int64? = nil) -> Double {
        guard let last = lastPlayed[videoId] else { return 0 }
        let since = max((at ?? now) - last, 0)
        return exp(-Double(since) / Double(Self.fatigueMs))
    }

    private static func part(of ms: Int64, _ calendar: Calendar) -> Int {
        calendar.component(.hour, from: Date(timeIntervalSince1970: Double(ms) / 1000)) / (24 / parts)
    }
}
