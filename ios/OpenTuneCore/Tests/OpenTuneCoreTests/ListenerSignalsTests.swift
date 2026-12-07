@testable import OpenTuneCore
import XCTest

/** The engine's signals, as Android's ListenerSignalsTest checks them. */
final class ListenerSignalsTests: XCTestCase {
    private let hour: Int64 = 60 * 60_000
    private var day: Int64 { 24 * hour }
    private var now: Int64 { 400 * day }
    private let utc = TimeZone(identifier: "UTC")!

    private func song(_ id: String, _ artist: String) -> Song {
        Song(videoId: id, title: id, artist: artist, durationText: "3:00")
    }

    private func heard(_ id: String, _ artist: String, _ ms: Int64?, at: Int64) -> PlayRecord {
        PlayRecord(song: song(id, artist), playedAt: Date(timeIntervalSince1970: Double(at) / 1000), listenedMs: ms)
    }

    func testAListenIsThroughSkippedOrPartial() {
        XCTAssertEqual(ListeningSession.outcome(heardMs: 10_000, lengthMs: 180_000), .skipped)
        XCTAssertEqual(ListeningSession.outcome(heardMs: 120_000, lengthMs: 180_000), .through)
        XCTAssertEqual(ListeningSession.outcome(heardMs: 60_000, lengthMs: 180_000), .partial)
        // A long song counts as heard after two minutes.
        XCTAssertEqual(ListeningSession.outcome(heardMs: 125_000, lengthMs: 600_000), .through)
        XCTAssertEqual(ListeningSession.outcome(heardMs: 60_000, lengthMs: nil), .partial)
    }

    func testALongBreakStartsANewSession() {
        let session = ListeningSession()
        session.record(song("a", "A"), tier: .autoplay, heardMs: 5_000, lengthMs: 180_000, familiar: true, now: now)
        XCTAssertEqual(session.snapshot(now: now).events.count, 1)
        XCTAssertTrue(session.snapshot(now: now + ListeningSession.gapMs + 1).events.isEmpty)
        session.record(song("b", "B"), tier: .autoplay, heardMs: 170_000, lengthMs: 180_000, familiar: true, now: now + ListeningSession.gapMs + 1)
        XCTAssertEqual(session.snapshot(now: now + ListeningSession.gapMs + 2).events.map(\.song.videoId), ["b"])
        // Under a second doesn't count.
        session.record(song("c", "C"), tier: .autoplay, heardMs: 500, lengthMs: 180_000, familiar: true, now: now + ListeningSession.gapMs + 3)
        XCTAssertEqual(session.snapshot(now: now + ListeningSession.gapMs + 4).events.count, 1)
    }

    func testTheSessionCountsSkipsAndStreaks() {
        let session = ListeningSession()
        var t = now
        session.record(song("a", "Liked"), tier: .autoplay, heardMs: 170_000, lengthMs: 180_000, familiar: true, now: t)
        for id in ["x", "y"] {
            t += 1
            session.record(song(id, "Skipped"), tier: .autoplay, heardMs: 4_000, lengthMs: 180_000, familiar: false, now: t)
        }
        let s = session.snapshot(now: t)
        XCTAssertEqual(s.skipsOf("Skipped"), 2)
        XCTAssertTrue(s.playedThrough("Liked"))
        XCTAssertEqual(s.autoplaySkipStreak, 2)
        XCTAssertEqual(s.playedThrough.map(\.videoId), ["a"])
        XCTAssertEqual(s.skipped.map(\.videoId), ["y", "x"])
    }

    func testSkippingNewArtistsLowersDiscovery() {
        let session = ListeningSession()
        var t = now
        for i in 0..<4 { t += 1; session.record(song("n\(i)", "New \(i)"), tier: .autoplay, heardMs: 4_000, lengthMs: 180_000, familiar: false, now: t) }
        for i in 0..<4 { t += 1; session.record(song("k\(i)", "Known \(i)"), tier: .autoplay, heardMs: 170_000, lengthMs: 180_000, familiar: true, now: t) }
        XCTAssertLessThan(session.snapshot(now: t).discoveryShare(), ListeningSession.Snapshot.discovery)
        session.clear()
        for i in 0..<4 { t += 1; session.record(song("n\(i)", "New \(i)"), tier: .autoplay, heardMs: 170_000, lengthMs: 180_000, familiar: false, now: t) }
        for i in 0..<4 { t += 1; session.record(song("k\(i)", "Known \(i)"), tier: .autoplay, heardMs: 4_000, lengthMs: 180_000, familiar: true, now: t) }
        XCTAssertGreaterThan(session.snapshot(now: t).discoveryShare(), ListeningSession.Snapshot.discovery)
    }

    func testTheSessionFlowsTowardsWhatWasLetPlay() {
        let calm = SongTraits(bpm: 80, energy: 0.2)
        let loud = SongTraits(bpm: 128, energy: 0.9)
        let traits = ["c1": calm, "c2": calm, "l1": loud]
        let session = ListeningSession()
        session.record(song("c1", "A"), tier: .autoplay, heardMs: 170_000, lengthMs: 180_000, familiar: true, now: now + 1)
        session.record(song("c2", "B"), tier: .autoplay, heardMs: 170_000, lengthMs: 180_000, familiar: true, now: now + 2)
        session.record(song("l1", "C"), tier: .autoplay, heardMs: 3_000, lengthMs: 180_000, familiar: true, now: now + 3)
        let s = session.snapshot(now: now + 3)
        XCTAssertGreaterThan(s.flow(SongTraits(bpm: 82, energy: 0.25), traits: { traits[$0] }), 0.5)
        XCTAssertLessThan(s.flow(SongTraits(bpm: 130, energy: 0.85), traits: { traits[$0] }), 0)
        XCTAssertEqual(s.flow(nil, traits: { traits[$0] }), 0)
    }

    func testTheProfileKnowsSongsRepeatedAndSkipped() {
        var records: [PlayRecord] = []
        // Played through, and again an hour later, several days running.
        for d in Int64(1)...4 {
            records.append(heard("loved", "A", 175_000, at: now - d * day))
            records.append(heard("loved", "A", 175_000, at: now - d * day + hour))
        }
        for i in Int64(0)..<3 { records.append(heard("skipped", "B", 4_000, at: now - (i + 1) * day)) }
        records.sort { $0.playedAt > $1.playedAt }
        let p = ListenerProfile(records, now: now, zone: utc)
        XCTAssertGreaterThan(p.songAffinity("loved"), 0.8)
        XCTAssertLessThan(p.songAffinity("skipped"), -0.3)
        XCTAssertEqual(p.songAffinity("never"), 0)
        XCTAssertGreaterThan(p.repeats("loved"), 0.8)
        XCTAssertEqual(p.repeats("skipped"), 0)
        XCTAssertGreaterThan(p.artistAffinity("A"), p.artistAffinity("B"))
        XCTAssertTrue(p.knows("B"))
        // "The A feat. X" is still A.
        XCTAssertTrue(p.knows("the a feat. X"))
    }

    func testRecentListensWeighMoreAndTireSoon() {
        let records = [heard("new", "Recent", 175_000, at: now - hour), heard("old", "Old", 175_000, at: now - 200 * day)]
        let p = ListenerProfile(records, now: now, zone: utc)
        XCTAssertGreaterThan(p.artistAffinity("Recent"), p.artistAffinity("Old"))
        XCTAssertGreaterThan(p.fatigue("new"), 0.8)
        XCTAssertLessThan(p.fatigue("old"), 0.01)
    }

    func testAListenFromBeforeListeningTimeWasKeptCountsAsHeard() {
        let p = ListenerProfile([heard("x", "Old", nil, at: now - hour)], now: now, zone: utc)
        XCTAssertGreaterThan(p.songAffinity("x"), 0)
    }

    func testLikedArtistsAndTheTimeOfDay() {
        let mornings = (Int64(0)..<10).map { heard("m\($0)", "Morning", 175_000, at: now - ($0 + 1) * day + 8 * hour) }
        let evenings = (Int64(0)..<10).map { heard("e\($0)", "Evening", 175_000, at: now - ($0 + 1) * day + 20 * hour) }
        let p = ListenerProfile((mornings + evenings).sorted { $0.playedAt > $1.playedAt }, now: now, zone: utc,
                                liked: ["Morning", "Morning", "Morning", "Evening"])
        XCTAssertEqual(p.likedArtist("Morning"), 1, accuracy: 1e-9)
        XCTAssertTrue((0.1...0.9).contains(p.likedArtist("Evening")))
        XCTAssertEqual(p.likedArtist("Nobody"), 0)
        XCTAssertGreaterThan(p.timeOfDayLift("Morning", at: now + 8 * hour), 0.3)
        XCTAssertLessThan(p.timeOfDayLift("Morning", at: now + 20 * hour), -0.3)
    }

    func testTheProfileLearnsHowTheListenerLikesItToSound() {
        let calm = SongTraits(bpm: 78, camelot: 5, minor: true, energy: 0.25)
        let records = (Int64(0)..<12).map { heard("c\($0)", "Artist \($0)", 175_000, at: now - $0 * day) }
        let p = ListenerProfile(records, now: now, zone: utc, traits: { $0.hasPrefix("c") ? calm : nil })
        XCTAssertGreaterThan(p.sound.fit(SongTraits(bpm: 80, minor: true, energy: 0.3)), 0.5)
        XCTAssertLessThan(p.sound.fit(SongTraits(bpm: 128, minor: false, energy: 0.95)), 0)
        XCTAssertEqual(p.sound.fit(nil), 0)
        // Too little heard says nothing.
        XCTAssertEqual(ListenerProfile(Array(records.prefix(2)), now: now, traits: { _ in calm }).sound.fit(calm), 0)
    }

    func testTempoKeyAndEnergyMakeASmoothOrRoughStep() {
        XCTAssertEqual(SongTraits.tempoGap(70, 140), 0, accuracy: 1e-9)
        XCTAssertEqual(SongTraits.tempoGap(120, 120), 0, accuracy: 1e-9)
        XCTAssertEqual(SongTraits.tempoGap(90, 128), 1, accuracy: 1e-9)
        XCTAssertEqual(SongTraits.keySteps(8, false, 8, true), 0)
        XCTAssertEqual(SongTraits.keySteps(8, false, 9, false), 1)
        XCTAssertEqual(SongTraits.keySteps(12, true, 1, true), 1)
        let a = SongTraits(bpm: 120, camelot: 8, minor: false, energy: 0.6)
        XCTAssertEqual(SongTraits.roughness(a, a), 0, accuracy: 1e-9)
        XCTAssertGreaterThan(SongTraits.roughness(a, SongTraits(bpm: 85, camelot: 2, minor: true, energy: 0.1)), 0.8)
        XCTAssertEqual(SongTraits.roughness(a, nil), 0)
    }

    func testReadingsOfASongAddUp() {
        let m = SongTraits(bpm: 120, energy: 0.4).merge(SongTraits(bpm: 124, camelot: 3, minor: false, energy: 0.8))
        XCTAssertEqual(m.bpm!, 122, accuracy: 0.01)
        XCTAssertEqual(m.energy, 0.6, accuracy: 0.001)
        XCTAssertEqual(m.camelot, 3)
        XCTAssertEqual(m.reads, 2)
    }

    func testTheTraitStoreReadsBackWhatItWrites() {
        let t = SongTraits(bpm: 121.5, camelot: 11, minor: true, energy: 0.734, reads: 3)
        let back = SongTraitStore.parse(SongTraitStore.format("abc", t, seenAt: 1234))!
        XCTAssertEqual(back.0, "abc")
        XCTAssertEqual(back.1, t)
        XCTAssertEqual(back.2, 1234)
        let bare = SongTraitStore.parse(SongTraitStore.format("x", SongTraits(energy: 0.5), seenAt: 0))!.1
        XCTAssertNil(bare.bpm)
        XCTAssertNil(bare.minor)
        XCTAssertNil(SongTraitStore.parse("junk"))
    }

    func testASongsSoundIsKeptForAWhileOnly() {
        let store = SongTraitStore(file: nil)
        let t = SongTraits(bpm: 100, energy: 0.5)
        store.add("a", t, now: now)
        XCTAssertEqual(store.get("a", now: now + SongTraitStore.keepMs - 1), t)
        XCTAssertNil(store.get("a", now: now + SongTraitStore.keepMs))
        // Played again, it's kept longer.
        store.add("b", t, now: now)
        store.touch("b", now: now + SongTraitStore.keepMs / 2)
        XCTAssertEqual(store.get("b", now: now + SongTraitStore.keepMs + 1), t)
        // A run-out reading isn't merged into a new one.
        store.add("c", SongTraits(bpm: 80, energy: 0.1), now: now)
        store.add("c", t, now: now + SongTraitStore.keepMs)
        XCTAssertEqual(store.get("c", now: now + SongTraitStore.keepMs), t)
    }

    func testTheTraitFileDropsWhatHasRunOut() throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let file = dir.appendingPathComponent("song_traits.tsv")
        let t = SongTraits(bpm: 100, energy: 0.5)
        let lines = [SongTraitStore.format("fresh", t, seenAt: now - 1_000), SongTraitStore.format("stale", t, seenAt: now - SongTraitStore.keepMs - 1)]
        try lines.joined(separator: "\n").write(to: file, atomically: true, encoding: .utf8)
        let store = SongTraitStore(file: file, now: now)
        XCTAssertEqual(store.count, 1)
        XCTAssertEqual(store.get("fresh", now: now), t)
        // The run-out song went from the file too.
        XCTAssertFalse(try String(contentsOf: file, encoding: .utf8).contains("stale"))
    }

    func testHabitsMoveHowMuchNewMusicComes() {
        let habits = ListeningHabits(defaults: nil)
        let start = habits.discovery()
        XCTAssertEqual(start, ListeningSession.Snapshot.discovery, accuracy: 1e-9)
        for _ in 0..<100 { habits.observe(familiar: false, through: false); habits.observe(familiar: true, through: true) }
        XCTAssertLessThan(habits.discovery(), start)
        habits.reset()
        for _ in 0..<100 { habits.observe(familiar: false, through: true) }
        XCTAssertGreaterThan(habits.discovery(), start)
        // The session starts from the habit.
        XCTAssertEqual(ListeningSession.Snapshot([]).discoveryShare(base: habits.discovery()), habits.discovery(), accuracy: 1e-9)
    }

    func testSmoothnessFollowsWhatTheModelLearns() {
        let model = TasteModel(defaults: nil)
        XCTAssertEqual(model.smoothness(), 1, accuracy: 1e-9)
        let calm = SongTraits(bpm: 80, energy: 0.2)
        let loud = SongTraits(bpm: 140, energy: 0.95)
        let traits = ["c": calm, "c2": calm, "l": loud]
        let session = ListeningSession()
        session.record(song("c", "A"), tier: .autoplay, heardMs: 170_000, lengthMs: 180_000, familiar: true, now: now + 1)
        let profile = ListenerProfile([], now: now, zone: utc, traits: { traits[$0] })
        let taste = TasteModel.Taste([], liked: [], session: session.snapshot(now: now + 1), profile: profile)
        // Songs that flowed are let play, songs that jarred are skipped: flowing counts for more.
        for _ in 0..<60 {
            model.learn(song("c2", "B"), playedThrough: true, taste)
            model.learn(song("l", "C"), playedThrough: false, taste)
        }
        XCTAssertGreaterThan(model.smoothness(), 1)
    }

    func testPlaylistsPlayedMostLiftTheirArtists() {
        let lists = PlaylistListens(defaults: nil)
        let gym = PlaylistListens.keyOf(sourceId: nil, sourceName: "Gym")
        for i in 0..<10 { lists.record(song("g\(i)", "Gym Artist"), tier: .context, sourceKey: gym, outcome: .through, now: now) }
        lists.record(song("o", "Once"), tier: .context, sourceKey: "name:rare", outcome: .through, now: now)
        for i in 0..<3 { lists.record(song("s\(i)", "Skipped Artist"), tier: .context, sourceKey: gym, outcome: .skipped, now: now) }
        // AutoPlay's songs aren't a playlist the listener chose.
        lists.record(song("a", "Auto"), tier: .autoplay, sourceKey: gym, outcome: .through, now: now)
        XCTAssertGreaterThan(lists.lift("Gym Artist", now: now), 0.9)
        XCTAssertLessThan(lists.lift("Once", now: now), 0.3)
        XCTAssertEqual(lists.lift("Skipped Artist", now: now), 0)
        XCTAssertEqual(lists.lift("Auto", now: now), 0)
        // Months later it has faded relative to a playlist played since.
        let later = now + 4 * PlaylistListens.halfLifeMs
        lists.record(song("n", "New Love"), tier: .context, sourceKey: "name:fresh", outcome: .through, now: later)
        XCTAssertGreaterThan(lists.lift("New Love", now: later), lists.lift("Gym Artist", now: later))
        let copy = PlaylistListens.decode(PlaylistListens.encode(lists.snapshot()))
        XCTAssertEqual(PlaylistListens.lift(in: copy, "Gym Artist", now: later), lists.lift("Gym Artist", now: later), accuracy: 1e-3)
    }

    func testAPlaylistIsKnownByItsIdOrName() {
        XCTAssertEqual(PlaylistListens.keyOf(sourceId: "PL1", sourceName: "Mine"), "id:PL1")
        XCTAssertEqual(PlaylistListens.keyOf(sourceId: nil, sourceName: " Mine "), "name:mine")
        XCTAssertNil(PlaylistListens.keyOf(sourceId: nil, sourceName: nil))
    }

    func testWhatIsLearnedIsKeptInUserDefaults() throws {
        let suite = "reco-test-" + UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let first = Recommender(defaults: defaults, traitsFile: nil)
        first.listened(song("a", "A"), tier: .context, sourceKey: "id:PL", heardMs: 170_000, lengthMs: 180_000,
                       startedAt: now, records: [], liked: [], now: now)
        first.habits.observe(familiar: false, through: false)
        let again = Recommender(defaults: defaults, traitsFile: nil)
        XCTAssertEqual(again.model.current, first.model.current)
        XCTAssertNotEqual(again.model.current, TasteModel.start)
        XCTAssertEqual(again.habits.discovery(), first.habits.discovery(), accuracy: 1e-9)
        XCTAssertGreaterThan(again.playlists.lift("A", now: now), 0.9)
    }

    func testAListenFeedsTheSessionHabitsAndModel() {
        let reco = Recommender(defaults: nil, traitsFile: nil)
        let before = reco.model.current
        // A listener's own pick that's skipped teaches the model less than one AutoPlay chose.
        XCTAssertEqual(reco.listened(song("u", "U"), tier: .user, sourceKey: nil, heardMs: 3_000, lengthMs: 180_000,
                                     startedAt: now, records: [], liked: [], now: now), .skipped)
        let ownStep = zip(reco.model.current, before).map { abs($0 - $1) }.reduce(0, +)
        reco.model.reset()
        reco.listened(song("u", "U"), tier: .autoplay, sourceKey: nil, heardMs: 3_000, lengthMs: 180_000,
                      startedAt: now, records: [], liked: [], now: now)
        let autoStep = zip(reco.model.current, before).map { abs($0 - $1) }.reduce(0, +)
        XCTAssertGreaterThan(autoStep, ownStep)
        XCTAssertEqual(reco.session.snapshot(now: now).events.count, 2)
        // A song stopped part way joins the session but teaches the model nothing.
        let after = reco.model.current
        XCTAssertEqual(reco.listened(song("p", "P"), tier: .autoplay, sourceKey: nil, heardMs: 60_000, lengthMs: 180_000,
                                     startedAt: now, records: [], liked: [], now: now), .partial)
        XCTAssertEqual(reco.model.current, after)
        // Barely started: nothing.
        XCTAssertNil(reco.listened(song("q", "Q"), tier: .autoplay, sourceKey: nil, heardMs: 400, lengthMs: 180_000,
                                   startedAt: now, records: [], liked: [], now: now))
        XCTAssertEqual(reco.session.snapshot(now: now).events.count, 3)
        // An artist heard before this listen is familiar.
        reco.listened(song("k", "Known"), tier: .autoplay, sourceKey: nil, heardMs: 170_000, lengthMs: 180_000, startedAt: now,
                      records: [heard("old", "Known", 170_000, at: now - day)], liked: [], now: now)
        XCTAssertEqual(reco.session.snapshot(now: now).events.last?.familiar, true)
    }

    func testRepeatsLikesAndSoundRaiseTheChanceOfPlayingThrough() {
        var records: [PlayRecord] = []
        for d in Int64(1)...3 {
            records.append(heard("loved", "A", 175_000, at: now - d * day))
            records.append(heard("loved", "A", 175_000, at: now - d * day + hour))
        }
        records.append(heard("meh", "A", 175_000, at: now - 10 * day))
        records.sort { $0.playedAt > $1.playedAt }
        let model = TasteModel(defaults: nil)
        let profile = ListenerProfile(records, now: now, zone: utc)
        let taste = TasteModel.Taste(records, liked: [], profile: profile)
        XCTAssertGreaterThan(model.score(song("loved", "A"), radioRank: 0.5, taste), model.score(song("meh", "A"), radioRank: 0.5, taste))
        let lifted = TasteModel.Taste(records, liked: [], profile: profile, playlistLift: { _ in 1 })
        XCTAssertGreaterThan(model.score(song("n", "Z"), radioRank: 0.5, lifted), model.score(song("n", "Z"), radioRank: 0.5, taste))
    }

    func testVersionsAndArtistNames() {
        XCTAssertTrue(SongVersion.isVersion(Song(videoId: "a", title: "Song (Live)", artist: "A")))
        XCTAssertTrue(SongVersion.isVersion(Song(videoId: "a", title: "Song - Slowed + Reverb", artist: "A")))
        XCTAssertFalse(SongVersion.isVersion(Song(videoId: "a", title: "Live Forever", artist: "A")))
        XCTAssertFalse(SongVersion.isVersion(Song(videoId: "a", title: "Song (feat. B)", artist: "A")))
        XCTAssertEqual(ArtistName.key("The Weeknd, Daft Punk"), "weeknd")
        XCTAssertEqual(ArtistName.key("  Simon  & Garfunkel"), "simon")
        XCTAssertEqual(ArtistName.key("A x B"), "a")
    }

    func testSkipsAreKeptApartFromHistory() {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = LibraryStore(directory: dir)
        let start = Date(timeIntervalSince1970: 1_000_000)
        let a = song("a", "A"), b = song("b", "B")
        store.recordPlay(a, at: start.addingTimeInterval(30))
        store.finishListen(a, startedAt: start, listenedMs: 170_000, at: start.addingTimeInterval(170))
        store.finishListen(b, startedAt: start.addingTimeInterval(200), listenedMs: 4_000, at: start.addingTimeInterval(204))
        XCTAssertEqual(store.history.map(\.song.videoId), ["a"])
        XCTAssertEqual(store.history.first?.listenedMs, 170_000)
        XCTAssertEqual(store.skips.map(\.song.videoId), ["b"])
        XCTAssertEqual(store.listens.map(\.song.videoId), ["b", "a"])
        // Kept on disk, and cleared with the history.
        XCTAssertEqual(LibraryStore(directory: dir).skips.count, 1)
        store.clearHistory()
        XCTAssertTrue(store.listens.isEmpty)
    }
}
