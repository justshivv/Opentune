import Foundation

/**
 * How a song sounds: its tempo, its key, and how much is going on in it.
 * [energy] is 0 (sparse and quiet) to 1 (busy and loud). Any part can be
 * unknown; [reads] counts the stretches of the song it was read from.
 *
 * The iOS app doesn't read songs' audio yet (AVPlayer plays the stream with no
 * tap on the decoded sound), so nothing fills [SongTraitStore] today and every
 * use of traits here treats an unknown song as neutral. The store is ready for
 * when it does.
 */
public struct SongTraits: Hashable, Sendable {
    /** Beats per minute, when the beat was clear. */
    public var bpm: Double?
    /** Position on the Camelot wheel, 1...12, when the key was clear. */
    public var camelot: Int?
    public var minor: Bool?
    public var energy: Double
    public var reads: Int

    public init(bpm: Double? = nil, camelot: Int? = nil, minor: Bool? = nil, energy: Double, reads: Int = 1) {
        self.bpm = bpm
        self.camelot = camelot
        self.minor = minor
        self.energy = energy
        self.reads = reads
    }

    private static let maxReads = 8

    /** This reading and [other] of the same song taken together. */
    public func merge(_ other: SongTraits) -> SongTraits {
        let n = reads + other.reads
        let tempo: Double?
        if let a = bpm, let b = other.bpm { tempo = (a * Double(reads) + b * Double(other.reads)) / Double(n) } else { tempo = bpm ?? other.bpm }
        return SongTraits(
            bpm: tempo,
            camelot: camelot ?? other.camelot,
            minor: minor ?? other.minor,
            energy: (energy * Double(reads) + other.energy * Double(other.reads)) / Double(n),
            reads: min(n, Self.maxReads)
        )
    }

    /**
     * 0...1: how far apart two tempos feel. Half and double time count as close
     * (a song at 70 and one at 140 share a pulse), and 8 % apart already feels
     * like a change.
     */
    public static func tempoGap(_ a: Double, _ b: Double) -> Double {
        if a <= 0 || b <= 0 { return 0 }
        let r = abs(log(a / b))
        let folded = min(r, abs(r - log(2.0)))
        return (folded / 0.25).clamped(0, 1)
    }

    /** Steps round the Camelot wheel between two keys: 0 the same or relative, 1 a neighbour. */
    public static func keySteps(_ a: Int, _ aMinor: Bool, _ b: Int, _ bMinor: Bool) -> Int {
        let raw = abs(a - b)
        let d = min(raw, 12 - raw)
        return aMinor == bMinor ? d : d == 0 ? 0 : d + 1
    }

    /**
     * 0...1: how rough going from [from] to [to] sounds: a tempo jump, a key
     * clash, a drop or jump in energy. Only what's known of both counts; 0 when
     * nothing is.
     */
    public static func roughness(_ from: SongTraits?, _ to: SongTraits?) -> Double {
        guard let from, let to else { return 0 }
        var sum = 0.0
        var weight = 0.0
        if let a = from.bpm, let b = to.bpm { sum += tempoGap(a, b) * 0.35; weight += 0.35 }
        if let a = from.camelot, let b = to.camelot, let am = from.minor, let bm = to.minor {
            let steps = keySteps(a, am, b, bm)
            sum += min(Double(max(0, steps - 1)) / 3.0, 1) * 0.25; weight += 0.25
        }
        sum += min(abs(from.energy - to.energy) / 0.5, 1) * 0.4; weight += 0.4
        return sum / weight
    }
}

/**
 * The listener's taste in sound, from the songs they let play whose traits are
 * known: the tempo and energy they settle on, and how much of it is in minor
 * keys. [fit] says how well a song matches it.
 */
public struct SoundTaste: Sendable {
    /** Songs' worth of listening needed before this says anything. */
    public static let minWeight = 5.0

    private let energyMean: Double
    private let energySpread: Double
    private let bpmMean: Double?
    private let minorShare: Double?
    /** How much was heard: under [minWeight] it says nothing. */
    public let weight: Double

    public init(_ heard: [(SongTraits, Double)]) {
        weight = heard.reduce(0) { $0 + $1.1 }
        let w = max(weight, 1e-9)
        let mean = heard.reduce(0) { $0 + $1.0.energy * $1.1 } / w
        energyMean = mean
        let variance = heard.reduce(0) { $0 + ($1.0.energy - mean) * ($1.0.energy - mean) * $1.1 } / w
        energySpread = variance.squareRoot().clamped(0.08, 0.35)
        let timed = heard.filter { $0.0.bpm != nil }
        let timedWeight = timed.reduce(0) { $0 + $1.1 }
        // In logs, so 70 and 140 aren't averaged into 105.
        bpmMean = timedWeight >= Self.minWeight
            ? exp(timed.reduce(0) { $0 + log(Self.folded($1.0.bpm!)) * $1.1 } / timedWeight) : nil
        let keyed = heard.filter { $0.0.minor != nil }
        let keyedWeight = keyed.reduce(0) { $0 + $1.1 }
        minorShare = keyedWeight >= Self.minWeight
            ? keyed.filter { $0.0.minor == true }.reduce(0) { $0 + $1.1 } / keyedWeight : nil
    }

    /** -1...1: how well [t] matches what the listener plays; 0 when either says too little. */
    public func fit(_ t: SongTraits?) -> Double {
        guard let t, weight >= Self.minWeight else { return 0 }
        var sum = 0.0
        var parts = 0.0
        let z = abs(t.energy - energyMean) / energySpread
        sum += 1 - min(2, z); parts += 1
        if let bpmMean, let bpm = t.bpm {
            sum += 1 - 2 * SongTraits.tempoGap(Self.folded(bpm), bpmMean); parts += 0.6
        }
        if let minorShare, let minor = t.minor {
            let share = minor ? minorShare : 1 - minorShare
            sum += (share - 0.5) * 2 * 0.4; parts += 0.4
        }
        return (sum / parts).clamped(-1, 1)
    }

    /** A tempo moved into 80..<160, so half and double time land together. */
    public static func folded(_ bpm: Double) -> Double {
        var b = bpm
        while b < 80, b > 0 { b *= 2 }
        while b >= 160 { b /= 2 }
        return b
    }
}

/**
 * How songs sound ([SongTraits]), kept on the phone in one small file for a
 * while only: a song's reading goes [keepMs] after it was last read or played,
 * so what's kept follows what the listener plays now and nothing builds up for
 * good. At most [maxSongs]; the least recently used go first.
 */
public final class SongTraitStore: @unchecked Sendable {
    /** How long a song's reading is kept after it was last read or played. */
    public static let keepMs: Int64 = 30 * 24 * 60 * 60_000
    static let maxSongs = 4_000

    private struct Kept { var traits: SongTraits; var seenAt: Int64; var used: UInt64 }

    private let lock = NSLock()
    private var songs: [String: Kept] = [:]
    /** Bumped on each use, for dropping the least recently used. */
    private var tick: UInt64 = 0
    private let file: URL?
    private let writer = DispatchQueue(label: "opentune.songtraits")
    private var dirty = false
    /** Bumped on every change, so what's built from the store knows when to build again. */
    public private(set) var version = 0

    /** Kept in [file], or in memory only when nil. */
    public init(file: URL?, now: Int64 = epochMs()) {
        self.file = file
        guard let file, let text = try? String(contentsOf: file, encoding: .utf8) else { return }
        let read = text.split(separator: "\n").compactMap { Self.parse(String($0), now: now) }
        for (id, t, at) in read where songs[id] == nil && now - at < Self.keepMs {
            tick += 1
            songs[id] = Kept(traits: t, seenAt: at, used: tick)
        }
        version += 1
        // What had run out goes from the file too.
        if read.contains(where: { now - $0.2 >= Self.keepMs }) { save(now) }
    }

    /** How [videoId] sounds, if it was read in the last [keepMs]. */
    public func get(_ videoId: String, now: Int64 = epochMs()) -> SongTraits? {
        lock.lock(); defer { lock.unlock() }
        guard var kept = songs[videoId] else { return nil }
        if now - kept.seenAt >= Self.keepMs { songs[videoId] = nil; return nil }
        tick += 1
        kept.used = tick
        songs[videoId] = kept
        return kept.traits
    }

    public var count: Int { lock.lock(); defer { lock.unlock() }; return songs.count }

    /** A reading of [videoId], taken together with what was read of it before. */
    public func add(_ videoId: String, _ traits: SongTraits, now: Int64 = epochMs()) {
        lock.lock()
        let before = songs[videoId].flatMap { now - $0.seenAt < Self.keepMs ? $0.traits : nil }
        tick += 1
        songs[videoId] = Kept(traits: before?.merge(traits) ?? traits, seenAt: now, used: tick)
        if songs.count > Self.maxSongs, let eldest = songs.min(by: { $0.value.used < $1.value.used }) { songs[eldest.key] = nil }
        version += 1
        lock.unlock()
        changed()
    }

    /** [videoId] was played again: its reading is kept another [keepMs]. */
    public func touch(_ videoId: String, now: Int64 = epochMs()) {
        lock.lock()
        guard var kept = songs[videoId], now - kept.seenAt < Self.keepMs else { lock.unlock(); return }
        tick += 1
        kept.seenAt = now
        kept.used = tick
        songs[videoId] = kept
        lock.unlock()
        changed()
    }

    func clear() {
        lock.lock(); songs = [:]; version += 1; lock.unlock()
    }

    private func changed() {
        guard file != nil else { return }
        lock.lock()
        let first = !dirty
        dirty = true
        lock.unlock()
        guard first else { return }
        // A moment's wait gathers readings made close together into one write.
        writer.asyncAfter(deadline: .now() + 2) { [weak self] in
            guard let self else { return }
            self.lock.lock(); self.dirty = false; self.lock.unlock()
            self.save(epochMs())
        }
    }

    private func save(_ now: Int64) {
        guard let file else { return }
        lock.lock()
        songs = songs.filter { now - $0.value.seenAt < Self.keepMs }
        let lines = songs.map { Self.format($0.key, $0.value.traits, seenAt: $0.value.seenAt) }
        lock.unlock()
        try? lines.joined(separator: "\n").write(to: file, atomically: true, encoding: .utf8)
    }

    /** One song a line: id, bpm, camelot, m/M, energy, reads, last seen; tabs between, the same as Android's file. */
    static func format(_ id: String, _ t: SongTraits, seenAt: Int64) -> String {
        [
            id, t.bpm.map { String(format: "%.1f", $0) } ?? "", t.camelot.map(String.init) ?? "",
            t.minor.map { $0 ? "m" : "M" } ?? "", String(format: "%.3f", t.energy), String(t.reads), String(seenAt),
        ].joined(separator: "\t")
    }

    /** A line [format] wrote: the song, its reading and when it was last seen ([now] when the line doesn't say). */
    static func parse(_ line: String, now: Int64 = epochMs()) -> (String, SongTraits, Int64)? {
        let p = line.split(separator: "\t", omittingEmptySubsequences: false).map(String.init)
        guard p.count >= 6, !p[0].trimmingCharacters(in: .whitespaces).isEmpty, let energy = Double(p[4]) else { return nil }
        let traits = SongTraits(
            bpm: Double(p[1]),
            camelot: Int(p[2]).flatMap { (1...12).contains($0) ? $0 : nil },
            minor: p[3] == "m" ? true : p[3] == "M" ? false : nil,
            energy: energy.clamped(0, 1),
            reads: max(Int(p[5]) ?? 1, 1)
        )
        return (p[0], traits, p.count > 6 ? Int64(p[6]) ?? now : now)
    }
}
