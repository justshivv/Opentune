@testable import OpenTuneCore
import XCTest

/** The same random numbers for the same seed, so a shuffle can be checked. */
private struct SeededRandom: RandomNumberGenerator {
    private var state: UInt64
    init(_ seed: UInt64) { state = seed &+ 0x9E37_79B9_7F4A_7C15 }
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}

/** The queue's choices, as Android's QueueEngineTest checks them. */
final class QueueEngineTests: XCTestCase {
    private let utc = TimeZone(identifier: "UTC")!

    private func song(_ id: String, _ artist: String, album: String? = nil) -> Song {
        Song(videoId: id, title: id, artist: artist, durationText: "3:00", albumName: album)
    }

    private func record(_ id: String, _ artist: String, at: Int64, heard: Int64) -> PlayRecord {
        PlayRecord(song: song(id, artist), playedAt: Date(timeIntervalSince1970: Double(at) / 1000), listenedMs: heard)
    }

    private func noAdjacentArtists(_ list: [Song]) -> Bool { zip(list, list.dropFirst()).allSatisfy { $0.artist != $1.artist } }

    func testTheLikeliestComeFirstButArtistsAreSpread() {
        let scored = [
            (song("a1", "A"), 0.9), (song("a2", "A"), 0.85), (song("a3", "A"), 0.8),
            (song("b1", "B"), 0.5), (song("c1", "C"), 0.4), (song("d1", "D"), 0.3),
        ]
        let out = QueueEngine.sequence(scored, before: [], known: { _ in true }, discovery: 0)
        XCTAssertEqual(out.first?.videoId, "a1")
        // Not the same artist within three songs while others are there.
        XCTAssertEqual(out.map(\.videoId), ["a1", "b1", "c1", "a2", "d1", "a3"])
    }

    func testTheQueueBeforeCountsForTheSpacingAndAlbums() {
        let before = [song("x", "A", album: "Album")]
        let scored = [(song("a2", "A"), 0.9), (song("b2", "B", album: "Album"), 0.8), (song("c", "C"), 0.5)]
        XCTAssertEqual(QueueEngine.sequence(scored, before: before, known: { _ in true }, discovery: 0).first?.videoId, "c")
    }

    func testAFamiliarArtistLeadsAndNewOnesComeInAtTheShareAsked() {
        let scored = [
            (song("n1", "New1"), 0.9), (song("n2", "New2"), 0.88), (song("k1", "Known1"), 0.85),
            (song("k2", "Known2"), 0.84), (song("n3", "New3"), 0.83), (song("k3", "Known3"), 0.82),
        ]
        let known: (String) -> Bool = { $0.hasPrefix("Known") }
        let out = QueueEngine.sequence(scored, before: [], known: known, discovery: 0.5)
        XCTAssertEqual(out.first?.videoId, "k1")
        XCTAssertEqual(out.prefix(6).filter { $0.artist.hasPrefix("New") }.count, 3)
        // A song far below the best isn't brought up for being new.
        let far = [(song("k", "Known"), 0.9), (song("n", "New"), 0.2), (song("k2", "Known2"), 0.85)]
        XCTAssertEqual(QueueEngine.sequence(far, before: [], known: known, discovery: 0.9).map(\.videoId), ["k", "k2", "n"])
    }

    func testASmootherNextSongWinsWhenTheScoresAreClose() {
        let calm = SongTraits(bpm: 80, camelot: 5, minor: true, energy: 0.2)
        let loud = SongTraits(bpm: 140, camelot: 11, minor: false, energy: 0.95)
        var calmer = calm
        calmer.bpm = 82
        let traits = ["prev": calm, "loud": loud, "calm": calmer]
        let prev = [song("prev", "P")]
        let scored = [(song("loud", "L"), 0.8), (song("calm", "C"), 0.75)]
        XCTAssertEqual(QueueEngine.sequence(scored, before: prev, known: { _ in true }, discovery: 0, traits: { traits[$0.videoId] }).first?.videoId, "calm")
        // Without knowing how they sound, the score decides.
        XCTAssertEqual(QueueEngine.sequence(scored, before: prev, known: { _ in true }, discovery: 0).first?.videoId, "loud")
        // A much likelier song still wins over a smoother one.
        let apart = [(song("loud", "L"), 0.95), (song("calm", "C"), 0.5)]
        XCTAssertEqual(QueueEngine.sequence(apart, before: prev, known: { _ in true }, discovery: 0, traits: { traits[$0.videoId] }).first?.videoId, "loud")
    }

    func testRadioFollowsWhatWasLetPlayAfterSkips() {
        let session = ListeningSession()
        let liked = song("liked", "Liked")
        var t: Int64 = 1_000_000
        t += 1; session.record(liked, tier: .context, heardMs: 170_000, lengthMs: 180_000, familiar: true, now: t)
        let s1 = song("s1", "S1"), s2 = song("s2", "S2")
        t += 1; session.record(s1, tier: .autoplay, heardMs: 3_000, lengthMs: 180_000, familiar: false, now: t)
        t += 1; session.record(s2, tier: .autoplay, heardMs: 3_000, lengthMs: 180_000, familiar: false, now: t)
        let queue = [liked, s1, s2, song("last", "Last")]
        let seeds = QueueEngine.seeds(queue, session: session.snapshot(now: t))
        XCTAssertEqual(seeds.first?.videoId, "liked")
        XCTAssertTrue(seeds.contains { $0.videoId == "last" })
        XCTAssertFalse(seeds.contains { $0.videoId == "s1" || $0.videoId == "s2" })
        XCTAssertLessThanOrEqual(seeds.count, Autoplay.maxSeeds)
        // With nothing this session, the queue's own seeds.
        session.clear()
        XCTAssertEqual(QueueEngine.seeds(queue, session: session.snapshot(now: t)), Autoplay.seeds(queue))
    }

    func testSteeringMovesOnlyAutoplaysSongs() {
        let records = ((0..<10).map { record("f\($0)", "Fav", at: 1_000 * Int64($0), heard: 175_000) }
            + (0..<5).map { record("x\($0)", "Skipper", at: 1_000 * Int64($0), heard: 3_000) })
            .sorted { $0.playedAt > $1.playedAt }
        let profile = ListenerProfile(records, now: 100_000, zone: utc)
        let taste = TasteModel.Taste(records, liked: [], profile: profile)
        let model = TasteModel(defaults: nil)
        let upcoming = [song("u1", "Skipper"), song("mine", "Mine"), song("u2", "Fav"), song("u3", "Other")]
        let tier: (Song) -> QueueTier = { $0.videoId == "mine" ? .user : .autoplay }
        let out = QueueEngine.steer(upcoming, tier: tier, taste: taste, model: model, before: [])!
        XCTAssertEqual(out[1].videoId, "mine")
        XCTAssertEqual(Set(out.map(\.videoId)), Set(upcoming.map(\.videoId)))
        XCTAssertLessThan(out.firstIndex { $0.videoId == "u2" }!, out.firstIndex { $0.videoId == "u1" }!)
        // Nothing to move.
        XCTAssertNil(QueueEngine.steer([song("only", "A"), song("mine", "M")], tier: tier, taste: taste, model: model, before: []))
    }

    func testShuffleSpreadsArtistsAndIsDifferentEachTime() {
        let songs = (0..<30).map { song("s\($0)", "Artist \($0 % 5)") }
        var r1 = SeededRandom(1), r2 = SeededRandom(2)
        let a = QueueEngine.shuffle(songs, using: &r1, profile: nil) { $0 }
        let b = QueueEngine.shuffle(songs, using: &r2, profile: nil) { $0 }
        XCTAssertEqual(Set(a), Set(songs))
        XCTAssertEqual(a.count, songs.count)
        XCTAssertNotEqual(a, b)
        XCTAssertTrue(noAdjacentArtists(a))
        XCTAssertTrue(noAdjacentArtists(b))
        // One artist with most of the list still never bunches more than it must.
        let lopsided = (0..<8).map { song("m\($0)", "Main") } + (0..<4).map { song("o\($0)", "Other \($0)") }
        var r3 = SeededRandom(3)
        let c = QueueEngine.shuffle(lopsided, using: &r3, profile: nil) { $0 }
        XCTAssertEqual(c.count, 12)
        XCTAssertLessThanOrEqual(zip(c, c.dropFirst()).filter { $0.artist == $1.artist }.count, 4)
    }

    func testShuffleSendsBackWhatWasJustHeardAndWhatIsAlwaysSkipped() {
        let now: Int64 = 100 * 24 * 60 * 60_000
        let records = [record("heard", "A0", at: now - 60_000, heard: 175_000)]
            + (0..<4).map { record("skip", "A1", at: now - Int64($0 + 2) * 86_400_000, heard: 3_000) }
        let profile = ListenerProfile(records, now: now, zone: utc)
        let songs = (0..<20).map { song($0 == 0 ? "heard" : $0 == 1 ? "skip" : "s\($0)", "A\($0)") }
        var heardPlace = 0, skipPlace = 0
        for seed in 0..<40 {
            var random = SeededRandom(UInt64(seed))
            let out = QueueEngine.shuffle(songs, using: &random, profile: profile) { $0 }
            heardPlace += out.firstIndex { $0.videoId == "heard" }!
            skipPlace += out.firstIndex { $0.videoId == "skip" }!
        }
        // On average in the back half of the list.
        XCTAssertGreaterThan(Double(heardPlace) / 40, 11)
        XCTAssertGreaterThan(Double(skipPlace) / 40, 10)
    }

    func testAJarringStepIsEasedBySwappingNeighbours() {
        let calm = SongTraits(bpm: 80, energy: 0.2)
        let loud = SongTraits(bpm: 140, energy: 0.95)
        let t = ["c1": calm, "l1": loud, "c2": calm, "l2": loud]
        let ordered = [song("c1", "A"), song("l1", "B"), song("c2", "C"), song("l2", "D")]
        XCTAssertEqual(QueueEngine.smoothed(ordered, key: \.artist) { t[$0.videoId] }.map(\.videoId), ["c1", "c2", "l1", "l2"])
        // Unknown songs stay as they are.
        XCTAssertEqual(QueueEngine.smoothed(ordered, key: \.artist) { _ in nil }, ordered)
    }

    func testRadiosAreBlendedWithAgreementAndArtistsSpread() {
        let a = [song("x", "X"), song("y", "Y"), song("z", "Z")]
        let b = [song("z", "Z"), song("w", "W")]
        let out = Autoplay.blend([a, b], queue: [])
        XCTAssertEqual(Set(out.map(\.videoId)), ["x", "y", "z", "w"])
        // Both radios have z: it comes before y, which only one has.
        XCTAssertLessThan(out.firstIndex { $0.videoId == "z" }!, out.firstIndex { $0.videoId == "y" }!)
        XCTAssertEqual(Autoplay.spreadArtists([song("1", "A"), song("2", "A"), song("3", "B")]).map(\.videoId), ["1", "3", "2"])
        // Seeds walk back through the queue, one per artist.
        let queue = [song("p", "P"), song("q", "Q"), song("q2", "Q"), song("last", "L")]
        XCTAssertEqual(Autoplay.seeds(queue).map(\.videoId), ["last", "q2", "p"])
    }

    func testUpNextRanksTheRadiosForThisListener() {
        let reco = Recommender(defaults: nil, traitsFile: nil)
        let now = epochMs()
        let day: Int64 = 86_400_000
        var records: [PlayRecord] = []
        for i in Int64(1)...6 {
            records.append(record("f\(i)", "Fav", at: now - i * day, heard: 175_000))
            records.append(record("x\(i)", "Skipper", at: now - i * day - 1_000, heard: 3_000))
        }
        let radio = [song("bad", "Skipper"), song("good", "Fav"), song("other", "Other")]
        let out = reco.upNext(radios: [radio], queue: [song("seed", "Seed")], records: records, liked: [])
        XCTAssertEqual(Set(out.map(\.videoId)), Set(radio.map(\.videoId)))
        XCTAssertLessThan(out.firstIndex { $0.videoId == "good" }!, out.firstIndex { $0.videoId == "bad" }!)
    }
}
