import Foundation

/**
 * The three parts of a queue, as on Android. [context] is the album, playlist
 * or song that was started; [user] the songs added by hand with Play next or
 * Add to queue; [autoplay] the radio added after them so the music doesn't stop.
 */
public enum QueueTier: String, Codable, Sendable {
    case context, user, autoplay
}

/** Milliseconds since 1970: the engine's clock, as on Android. */
public func epochMs(_ date: Date = Date()) -> Int64 { Int64((date.timeIntervalSince1970 * 1000).rounded()) }

/** Artist names as the engine compares them. */
public enum ArtistName {
    /** The first artist of a credit line: "A, B", "A & B", "A feat. B" and "A x B" are A. */
    public static func main(_ line: String) -> String {
        line.before(",").before(" & ").before(" feat").before(" ft.").before(" x ").trimmingCharacters(in: .whitespaces)
    }

    /** Case, spacing and a leading "The" don't make a different artist. */
    public static func normalize(_ name: String) -> String {
        let folded = name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            .replacingOccurrences(of: #"\s+"#, with: " ", options: .regularExpression)
        return folded.hasPrefix("the ") ? String(folded.dropFirst(4)) : folded
    }

    /** One artist, however the credit line is written. */
    public static func key(_ artist: String) -> String { normalize(main(artist)) }

    /** [song]'s artist, or the song itself when no artist is named, so it's nobody else's. */
    static func of(_ song: Song) -> String {
        let k = key(song.artist)
        return k.isEmpty ? "#" + song.videoId : k
    }
}

/** Whether a song is another take of a song: "Song (Live)", "Song - Slowed", not "Live Forever". */
public enum SongVersion {
    private static let dressing = try! NSRegularExpression(pattern: #"\s*[(\[【]([^)\]】]*)[)\]】]"#)
    private static let dash = try! NSRegularExpression(pattern: #"\s+[-–—|]\s+"#)
    private static let version = try! NSRegularExpression(
        pattern: #"\b(live|remix|mix|edit|cover|acoustic|unplugged|slowed|reverb|sped\s*up|speed\s*up|nightcore|lofi|lo-fi|karaoke|instrumental|8d|bass\s*boosted|mashup|reprise|demo|version|rendition|tribute|piano|orchestral)\b"#,
        options: .caseInsensitive
    )

    public static func isVersion(_ song: Song) -> Bool {
        let title = song.title as NSString
        let whole = NSRange(location: 0, length: title.length)
        var asides = dressing.matches(in: song.title, range: whole).map { title.substring(with: $0.range(at: 1)) }
        // The parts after a dash, as Kotlin's split(...).drop(1).
        var start = 0
        var parts: [String] = []
        for m in dash.matches(in: song.title, range: whole) {
            parts.append(title.substring(with: NSRange(location: start, length: m.range.location - start)))
            start = m.range.location + m.range.length
        }
        parts.append(title.substring(from: start))
        asides += parts.dropFirst()
        return asides.contains { version.firstMatch(in: $0, range: NSRange(location: 0, length: ($0 as NSString).length)) != nil }
    }
}

extension String {
    /** The text before the first [separator], or all of it. */
    func before(_ separator: String) -> String {
        guard let r = range(of: separator) else { return self }
        return String(self[..<r.lowerBound])
    }
}

extension Array {
    /** Sorted by [key], keeping the order of equal ones (as Kotlin's sortedBy does). */
    func stableSorted<K: Comparable>(descending: Bool = false, by key: (Element) -> K) -> [Element] {
        let keyed = enumerated().map { (offset: $0.offset, key: key($0.element), element: $0.element) }
        return keyed.sorted { a, b in
            if a.key == b.key { return a.offset < b.offset }
            return descending ? a.key > b.key : a.key < b.key
        }.map(\.element)
    }

    /** The first of each [key], in order. */
    func distinct<K: Hashable>(by key: (Element) -> K) -> [Element] {
        var seen = Set<K>()
        return filter { seen.insert(key($0)).inserted }
    }
}

extension Comparable {
    func clamped(_ low: Self, _ high: Self) -> Self { Swift.min(Swift.max(self, low), high) }
}
