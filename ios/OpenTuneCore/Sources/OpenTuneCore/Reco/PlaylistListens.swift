import Foundation

/**
 * Which playlists and albums the listener plays from, and which artists they
 * let play in each: a playlist they come back to says what they like as
 * plainly as the songs do. Kept on the phone (a few kilobytes), each listen
 * losing half its weight every [halfLifeMs].
 *
 * [lift] is how much a song's artist belongs to the playlists the listener plays most.
 */
public final class PlaylistListens: @unchecked Sendable {
    /** One playlist: its weight as of [at], and its artists' weights as of the same time. */
    struct Entry {
        var weight: Double
        var at: Int64
        var artists: [String: Double] = [:]
    }

    public static let halfLifeMs: Int64 = 30 * 24 * 60 * 60_000
    private static let maxLists = 60
    private static let maxArtists = 40
    private static let key = "reco.playlistListens"

    private let lock = NSLock()
    private var lists: [String: Entry] = [:]
    private let defaults: UserDefaults?
    public private(set) var version = 0

    /** Kept in [defaults], or in memory only when nil. */
    public init(defaults: UserDefaults?) {
        self.defaults = defaults
        if let text = defaults?.string(forKey: Self.key) { lists = Self.decode(text) }
    }

    /** Where a song was queued from, as a key: a playlist or album by its id, anything else by its name. */
    public static func keyOf(sourceId: String?, sourceName: String? = nil) -> String? {
        if let id = sourceId?.trimmingCharacters(in: .whitespaces), !id.isEmpty { return "id:" + id }
        if let name = sourceName?.trimmingCharacters(in: .whitespaces), !name.isEmpty { return "name:" + name.lowercased() }
        return nil
    }

    /**
     * A song from a playlist ended. A song let play adds to the playlist and its
     * artist there; a skip adds a little to the playlist (they did choose it) and
     * takes from the artist. Only songs the listener started from a list count;
     * [sourceKey] is the list's, from [keyOf].
     */
    public func record(_ song: Song, tier: QueueTier, sourceKey: String?, outcome: ListeningSession.Outcome, now: Int64 = epochMs()) {
        guard tier == .context, let key = sourceKey else { return }
        let artist = ArtistName.key(song.artist)
        guard !artist.isEmpty else { return }
        lock.lock()
        var e = lists[key] ?? Entry(weight: 0, at: now)
        let keep = Self.decay(now - e.at)
        e.weight *= keep
        e.artists = e.artists.mapValues { $0 * keep }
        e.at = now
        switch outcome {
        case .through: e.weight += 1.0; e.artists[artist, default: 0] += 1.0
        case .partial: e.weight += 0.5; e.artists[artist, default: 0] += 0.4
        case .skipped: e.weight += 0.15; e.artists[artist, default: 0] -= 0.5
        }
        if e.artists.count > Self.maxArtists {
            for (a, _) in e.artists.sorted(by: { $0.value < $1.value }).prefix(e.artists.count - Self.maxArtists) { e.artists[a] = nil }
        }
        lists[key] = e
        if lists.count > Self.maxLists, let least = lists.min(by: { $0.value.weight * Self.decay(now - $0.value.at) < $1.value.weight * Self.decay(now - $1.value.at) }) {
            lists[least.key] = nil
        }
        version += 1
        let text = Self.encode(lists)
        lock.unlock()
        defaults?.set(text, forKey: Self.key)
    }

    /**
     * 0...1: how much [artist] belongs to the playlists the listener plays most,
     * each playlist counting by how much it's played lately, the artist by its
     * share of what's let play there.
     */
    public func lift(_ artist: String, now: Int64 = epochMs()) -> Double { Self.lift(in: snapshot(), artist, now: now) }

    /** A copy for reading many songs at once without holding the lock. */
    func snapshot() -> [String: Entry] { lock.lock(); defer { lock.unlock() }; return lists }

    static func lift(in lists: [String: Entry], _ artist: String, now: Int64) -> Double {
        let a = ArtistName.key(artist)
        if a.isEmpty || lists.isEmpty { return 0 }
        let weights = lists.mapValues { $0.weight * decay(now - $0.at) }
        guard let top = weights.values.max(), top > 0 else { return 0 }
        var best = 0.0
        for (key, e) in lists {
            guard let share = e.artists[a], share > 0 else { continue }
            let total = e.artists.values.filter { $0 > 0 }.reduce(0, +)
            guard total > 0 else { continue }
            // An artist that is the whole of a playlist counts fully; one of many, a little.
            let within = min(share / total * 3, 1)
            best = max(best, (weights[key]! / top) * within)
        }
        return best.clamped(0, 1)
    }

    func clear() { lock.lock(); lists = [:]; version += 1; lock.unlock() }

    private static func decay(_ ms: Int64) -> Double { pow(0.5, Double(max(ms, 0)) / Double(halfLifeMs)) }

    // One playlist a line: key, weight, time, then artist=weight pairs; tabs between (as on Android).
    static func encode(_ lists: [String: Entry]) -> String {
        lists.map { k, e in
            ([clean(k), String(format: "%.4f", e.weight), String(e.at)]
                + e.artists.map { clean($0.key).replacingOccurrences(of: "=", with: " ") + "=" + String(format: "%.4f", $0.value) })
                .joined(separator: "\t")
        }.joined(separator: "\n")
    }

    static func decode(_ text: String) -> [String: Entry] {
        var out: [String: Entry] = [:]
        for line in text.split(separator: "\n") {
            let p = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
            guard p.count >= 3, let w = Double(p[1]), let at = Int64(p[2]) else { continue }
            var e = Entry(weight: w, at: at)
            for pair in p.dropFirst(3) {
                guard let i = pair.lastIndex(of: "="), i > pair.startIndex, let v = Double(pair[pair.index(after: i)...]) else { continue }
                e.artists[String(pair[..<i])] = v
            }
            out[p[0]] = e
        }
        return out
    }

    private static func clean(_ s: String) -> String {
        s.replacingOccurrences(of: "\t", with: " ").replacingOccurrences(of: "\n", with: " ")
    }
}

/**
 * How this listener takes to what the queue offers, learned over every session
 * and kept on the phone: how often they let a song by an artist new to them
 * play, against one they know. Each AutoPlay song moves it a little ([rate]),
 * so it follows them as their habits change, and [discovery] turns it into how
 * much new music the queue should bring.
 */
public final class ListeningHabits: @unchecked Sendable {
    /** How far each listen moves the rates: about the last hundred listens count. */
    private static let rate = 0.02
    private static let startNew = 0.5
    private static let startKnown = 0.7

    private let lock = NSLock()
    private var newRate = ListeningHabits.startNew
    private var knownRate = ListeningHabits.startKnown
    private let defaults: UserDefaults?

    /** Kept in [defaults], or in memory only when nil. */
    public init(defaults: UserDefaults?) {
        self.defaults = defaults
        if let n = defaults?.object(forKey: "reco.habitNew") as? Double { newRate = n }
        if let k = defaults?.object(forKey: "reco.habitKnown") as? Double { knownRate = k }
    }

    /** An AutoPlay song by an artist [familiar] or not was let play ([through]) or skipped. */
    public func observe(familiar: Bool, through: Bool) {
        let x = through ? 1.0 : 0.0
        lock.lock()
        if familiar { knownRate += Self.rate * (x - knownRate) } else { newRate += Self.rate * (x - newRate) }
        let (n, k) = (newRate, knownRate)
        lock.unlock()
        defaults?.set(n, forKey: "reco.habitNew")
        defaults?.set(k, forKey: "reco.habitKnown")
    }

    /**
     * The share of AutoPlay's songs to bring from artists new to the listener:
     * three in ten to start, less for someone who skips new artists more than
     * known ones, more for someone who lets them play as often.
     */
    public func discovery() -> Double {
        lock.lock(); defer { lock.unlock() }
        return Self.discovery(newRate: newRate, knownRate: knownRate)
    }

    static func discovery(newRate: Double, knownRate: Double) -> Double {
        let ratio = (newRate + 0.1) / (knownRate + 0.1)
        let start = (startNew + 0.1) / (startKnown + 0.1)
        typealias S = ListeningSession.Snapshot
        return (S.discovery * ratio / start).clamped(S.minDiscovery, S.maxDiscovery)
    }

    func reset() { lock.lock(); newRate = Self.startNew; knownRate = Self.startKnown; lock.unlock() }
}
