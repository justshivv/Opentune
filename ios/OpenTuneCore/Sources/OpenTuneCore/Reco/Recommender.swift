import Foundation

/**
 * The on-device recommendation engine in one place, for the player: what each
 * listen teaches it (see [listened]) and the queue's choices built on it (see
 * [QueueEngine]). Everything stays on the phone: the session in memory, the
 * rest in UserDefaults and one small file of how songs sound.
 */
public final class Recommender: @unchecked Sendable {
    /** How much a listen of a song the listener chose teaches, against one the queue chose (AutoPlay). */
    public static let ownChoiceWeight = 0.4

    public let session = ListeningSession()
    public let playlists: PlaylistListens
    public let habits: ListeningHabits
    public let model: TasteModel
    public let traits: SongTraitStore

    /** Kept in [defaults] and [traitsFile]; both nil keeps everything in memory (for tests). */
    public init(defaults: UserDefaults?, traitsFile: URL?) {
        playlists = PlaylistListens(defaults: defaults)
        habits = ListeningHabits(defaults: defaults)
        model = TasteModel(defaults: defaults)
        traits = SongTraitStore(file: traitsFile)
    }

    /** The long view of [records] (newest first) and [liked], with the songs read so far. */
    public func profile(records: [PlayRecord], liked: [Song], now: Int64 = epochMs()) -> ListenerProfile {
        let store = traits
        return ListenerProfile(records, now: now, liked: liked.map(\.artist), traits: { store.get($0) })
    }

    /** Everything known now: the history, the likes, this session, the playlists played and the songs read. */
    public func taste(records: [PlayRecord], liked: [Song], now: Int64 = epochMs()) -> TasteModel.Taste {
        let lists = playlists.snapshot()
        return TasteModel.Taste(
            records, liked: Set(liked.map(\.videoId)), session: session.snapshot(now: now),
            profile: profile(records: records, liked: liked, now: now), discovery: habits.discovery(),
            playlistLift: { PlaylistListens.lift(in: lists, $0, now: now) }
        )
    }

    /**
     * A listen of [song] ended after [heardMs] of listening: let play, skipped
     * or stopped part way. The taste model learns from it (the queue's own
     * choices most), AutoPlay's songs teach the habits how the listener takes to
     * new artists, and the session and the playlists played from take every song
     * in. [records] is the listening history (newest first); [startedAt] when this
     * listen began, so earlier listens tell whether the artist was familiar.
     * Returns how it went, or nil for a listen too short to count.
     */
    @discardableResult
    public func listened(
        _ song: Song, tier: QueueTier, sourceKey: String?, heardMs: Int64, lengthMs: Int64?, startedAt: Int64,
        records: [PlayRecord], liked: [Song], now: Int64 = epochMs()
    ) -> ListeningSession.Outcome? {
        guard heardMs >= 1_000 else { return nil }
        let outcome = ListeningSession.outcome(heardMs: heardMs, lengthMs: lengthMs)
        let artist = ArtistName.key(song.artist)
        let familiar = records.contains { epochMs($0.playedAt) < startedAt - 1_000 && ArtistName.key($0.song.artist) == artist }
        // Learned before this listen joins the session, so the song is judged as it stood when it was chosen.
        if outcome != .partial {
            let through = outcome == .through
            model.learn(song, playedThrough: through, taste(records: records, liked: liked, now: now),
                        weight: tier == .autoplay ? 1 : Self.ownChoiceWeight)
            if tier == .autoplay { habits.observe(familiar: familiar, through: through) }
        }
        session.record(song, tier: tier, heardMs: heardMs, lengthMs: lengthMs, familiar: familiar, now: now)
        playlists.record(song, tier: tier, sourceKey: sourceKey, outcome: outcome, now: now)
        // Read for a while only: played again, its reading is kept longer (see SongTraitStore.keepMs).
        if outcome != .skipped { traits.touch(song.videoId, now: now) }
        return outcome
    }

    /** The songs to ask radio for next (see [QueueEngine.seeds]). */
    public func seeds(_ queue: [Song], now: Int64 = epochMs()) -> [Song] {
        QueueEngine.seeds(queue, session: session.snapshot(now: now))
    }

    /** The radios' songs, blended and put in the order to play them after [queue] (see [QueueEngine.upNext]). */
    public func upNext(radios: [[Song]], queue: [Song], records: [PlayRecord], liked: [Song]) -> [Song] {
        let blended = Autoplay.blend(radios, queue: queue)
        return QueueEngine.upNext(blended, taste: taste(records: records, liked: liked), model: model,
                                  before: Array(queue.suffix(QueueEngine.artistGap)))
    }

    /** After a skip, AutoPlay's songs in [upcoming] in a new order, or nil (see [QueueEngine.steer]). */
    public func steer(_ upcoming: [Song], tier: (Song) -> QueueTier, before: [Song], records: [PlayRecord], liked: [Song]) -> [Song]? {
        QueueEngine.steer(upcoming, tier: tier, taste: taste(records: records, liked: liked), model: model,
                          before: Array(before.suffix(QueueEngine.artistGap)))
    }

    /** [songs] shuffled with artists spread and what was just heard further back (see [QueueEngine.shuffle]). */
    public func shuffle(_ songs: [Song], records: [PlayRecord], liked: [Song]) -> [Song] {
        QueueEngine.shuffle(songs, profile: profile(records: records, liked: liked)) { $0 }
    }
}
