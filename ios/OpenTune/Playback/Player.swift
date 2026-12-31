import AVFoundation
import Combine
import MediaPlayer
import OpenTuneCore
import UIKit

/** What happens at the end of the queue, or of the song. */
enum RepeatMode: String {
    case off, all, one

    var next: RepeatMode { self == .off ? .all : self == .all ? .one : .off }
}

@MainActor final class PlaybackClock: ObservableObject {
    @Published var position: Double = 0
}

/**
 * What's playing and what's next. One AVPlayer, fed a stream URL per song as
 * its turn comes (URLs go stale, so nothing is resolved ahead of time except
 * the very next song). When the queue runs out it carries on with YouTube
 * Music's radio, the way the Android app's autoplay does: the radios of the
 * last few songs, put in the order this listener most likely plays through by
 * the engine on the phone (see Recommender), which learns from every listen.
 */
@MainActor
final class Player: ObservableObject {
    @Published private(set) var queue: [Song] = []
    @Published private(set) var index: Int = 0
    @Published private(set) var isPlaying = false
    @Published private(set) var isBuffering = false
    /** Apart from the rest: it changes four times a second, and only the progress bar and lyrics should redraw that often. */
    let clock = PlaybackClock()
    private(set) var position: Double {
        get { clock.position }
        set { clock.position = newValue }
    }
    @Published private(set) var duration: Double = 0
    @Published private(set) var error: String?
    @Published private(set) var lyrics: Lyrics?
    @Published private(set) var lyricsLoading = false
    @Published var repeatMode: RepeatMode = RepeatMode(rawValue: UserDefaults.standard.string(forKey: "player.repeat") ?? "") ?? .off {
        didSet { UserDefaults.standard.set(repeatMode.rawValue, forKey: "player.repeat") }
    }
    /** How fast songs play, 0.5 to 2. */
    @Published var speed: Float = Player.savedSpeed {
        didSet {
            UserDefaults.standard.set(speed, forKey: "player.speed")
            applyRate()
        }
    }
    /** Off, a faster song also sounds higher, as a record does; on, it keeps its key. */
    @Published var keepPitch: Bool = UserDefaults.standard.object(forKey: "player.keepPitch") as? Bool ?? true {
        didSet {
            UserDefaults.standard.set(keepPitch, forKey: "player.keepPitch")
            player.currentItem?.audioTimePitchAlgorithm = pitchAlgorithm
        }
    }
    /** When the sleep timer stops the music; nil when it's off or waiting for the song's end. */
    @Published private(set) var sleepAt: Date?
    /** The sleep timer stops the music when this song ends. */
    @Published private(set) var sleepAtSongEnd = false
    @Published var autoplay = true
    @Published private(set) var shuffled = false

    var current: Song? { queue.indices.contains(index) ? queue[index] : nil }
    var upNext: ArraySlice<Song> { queue.indices.contains(index + 1) ? queue[(index + 1)...] : [] }

    private let player = AVPlayer()
    private let library: Library
    /** What chooses and orders the songs to come, learned on the phone from what's let play and what's skipped. */
    private let reco = Recommender(defaults: .standard, traitsFile: Library.folder.appendingPathComponent("song_traits.tsv"))
    /** Where each song in the queue came from (see QueueTier), and the list it was started from. */
    private var origins: [String: (tier: QueueTier, source: String?)] = [:]
    /** The listen under way: its song, where it came from, when it began and how long it has played. */
    private var listenSong: Song?
    private var listenTier: QueueTier = .context
    private var listenSource: String?
    private var listenStartedAt = Date()
    private var listenedMs: Int64 = 0
    private var listenSince: Date?
    private var timeObserver: Any?
    private var itemObservers: [NSKeyValueObservation] = []
    private var endObserver: NSObjectProtocol?
    private var loadTask: Task<Void, Never>?
    private var radioTask: Task<Void, Never>?
    /** Bumped whenever a new queue is started, so a radio still loading for the old one is dropped. */
    private var radioRun = 0
    /** The queue ran out, or Next was pressed on its last song, while the radio was loading: its first song plays once it's here. */
    private var advanceAfterRadio = false
    private var lyricsTask: Task<Void, Never>?
    private var countedPlay = false
    /** The streams already tried for the song playing now, so a failed one is passed over on a retry. */
    private var triedSources: Set<String> = []
    private var failObserver: NSObjectProtocol?
    private var artworkFor: String?
    /**
     * Whether the listener wants music: set by playing, cleared by pausing, the sleep timer or the
     * headphones coming out. A stream still loading, or one taking over from a stream that failed,
     * asks this when it's ready, or it started playing after a pause.
     */
    private var wantsToPlay = false
    /** The music was on when a call or another app cut it off, so it may come back after. */
    private var playingBeforeInterruption = false
    /** The queue's order before Shuffle, to go back to; songs added or removed since are added or removed here too. */
    private var unshuffled: [Song]?
    private var cancellables = Set<AnyCancellable>()
    /** The song's loudness level, and the sleep timer's fade on top of it. */
    private var baseVolume: Float = 1
    private var fade: Float = 1

    nonisolated private static var savedSpeed: Float {
        let v = UserDefaults.standard.float(forKey: "player.speed")
        return v >= 0.5 && v <= 2 ? v : 1
    }

    init(library: Library) {
        self.library = library
        player.automaticallyWaitsToMinimizeStalling = true
        player.defaultRate = speed
        configureSession()
        configureRemoteCommands()
        timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(seconds: 0.25, preferredTimescale: 600), queue: .main) { [weak self] time in
            MainActor.assumeIsolated { self?.tick(time.seconds) }
        }
        player.publisher(for: \.timeControlStatus).receive(on: RunLoop.main).sink { [weak self] status in
            guard let self else { return }
            // Only the time the music is actually playing counts as listening.
            if status == .playing { if self.listenSince == nil { self.listenSince = Date() } } else { self.pauseListen() }
            self.isPlaying = status == .playing || (status == .waitingToPlayAtSpecifiedRate && self.player.rate > 0)
            self.isBuffering = status == .waitingToPlayAtSpecifiedRate
            self.updateNowPlaying()
        }.store(in: &cancellables)
    }

    // MARK: Queue

    /**
     * Plays [songs] from [start]; a lone song gets a radio queue after it.
     * [source] is the album or playlist they come from (its browse id, or the
     * phone's own playlist id), so the playlists played most can count.
     */
    func play(_ songs: [Song], from start: Int = 0, source: String? = nil) {
        guard songs.indices.contains(start) else { return }
        // The radio for the song before is dropped at once, so this song gets one of its own.
        radioTask?.cancel()
        radioTask = nil
        radioRun += 1
        queue = songs
        index = start
        unshuffled = nil
        shuffled = false
        if let source, library.playlist(source) != nil { RecentItem.add(RecentItem(kind: .playlist, id: source)) }
        // A song picked on its own.
        if source == nil, songs.count == 1, let song = songs.first {
            RecentItem.add(RecentItem(kind: .song, id: song.videoId, title: song.title, song: song))
        }
        let key = PlaylistListens.keyOf(sourceId: source)
        origins = Dictionary(songs.map { ($0.videoId, (tier: QueueTier.context, source: key)) }, uniquingKeysWith: { a, _ in a })
        load()
        if songs.count == 1 { extendWithRadio() }
    }

    /** Plays [songs] shuffled by the engine (see QueueEngine.shuffle), with Shuffle on so it can be turned back off. */
    func playShuffled(_ songs: [Song], source: String? = nil) {
        guard !songs.isEmpty else { return }
        play(reco.shuffle(songs, records: library.listens, liked: library.liked), source: source)
        unshuffled = songs
        shuffled = true
    }

    func playNext(_ song: Song) {
        guard current != nil else { return play([song]) }
        if song.videoId != current?.videoId {
            // Taken from before the song playing, that one moves up.
            let before = queue[..<index].filter { $0.videoId == song.videoId }.count
            queue.removeAll { $0.videoId == song.videoId }
            index -= before
            unshuffled?.removeAll { $0.videoId == song.videoId }
        }
        queue.insert(song, at: min(index + 1, queue.count))
        unshuffled?.append(song)
        origins[song.videoId] = (tier: .user, source: nil)
    }

    func addToQueue(_ song: Song) {
        guard current != nil else { return play([song]) }
        queue.append(song)
        unshuffled?.append(song)
        origins[song.videoId] = (tier: .user, source: nil)
    }

    func jump(to i: Int) {
        guard queue.indices.contains(i) else { return }
        index = i
        load()
    }

    func remove(at offsets: IndexSet) {
        // Offsets are within upNext.
        let absolute = IndexSet(offsets.map { $0 + index + 1 })
        for i in absolute where queue.indices.contains(i) {
            if let at = unshuffled?.lastIndex(where: { $0.videoId == queue[i].videoId }) { unshuffled?.remove(at: at) }
        }
        queue.remove(atOffsets: absolute)
    }

    func move(from source: IndexSet, to destination: Int) {
        let base = index + 1
        var tail = Array(queue[base...])
        tail.move(fromOffsets: source, toOffset: destination)
        queue.replaceSubrange(base..., with: tail)
    }

    func toggleShuffle() {
        guard let cur = current else { return }
        if shuffled, let original = unshuffled {
            queue = original
            index = original.firstIndex { $0.videoId == cur.videoId } ?? 0
            unshuffled = nil
            shuffled = false
        } else {
            unshuffled = queue
            let rest = queue.enumerated().filter { $0.offset != index }.map(\.element)
            // Artists spread out, songs heard in the last few hours and songs usually skipped further back.
            queue = [cur] + reco.shuffle(rest, records: library.listens, liked: library.liked)
            index = 0
            shuffled = true
        }
    }

    // MARK: Transport

    func toggle() {
        // Still finding a stream counts as playing: the tap is to stop it.
        if isPlaying || (isBuffering && wantsToPlay) { pause() } else {
            // A timer that ran out while paused doesn't stop the music the moment it starts again.
            if let sleepAt, sleepAt.timeIntervalSinceNow <= 0 { sleep(inMinutes: nil) }
            if player.currentItem == nil || error != nil { retry() } else { wantsToPlay = true; player.play() }
        }
    }

    func pause() {
        advanceAfterRadio = false
        wantsToPlay = false
        player.pause()
    }

    /**
     * For the screenshot tests (launched with `-uiTestDemo`): a real song from a
     * search, shown paused partway through, with nothing streamed.
     */
    func showDemo() {
        Task {
            let found = (try? await MusicRepository.search("Daft Punk Get Lucky")) ?? []
            let songs: [Song] = found.compactMap { r in
                switch r { case let .topTrack(s), let .track(s): return s; default: return nil }
            }
            let queue = [songs.first ?? Song(videoId: "5NV6Rdv1a3I", title: "Get Lucky", artist: "Daft Punk", thumbnailUrl: "https://i.ytimg.com/vi/5NV6Rdv1a3I/hqdefault.jpg", durationText: "4:08")]
            self.queue = queue
            self.index = 0
            self.duration = Double(queue[0].durationMs) / 1000
            self.position = min(72, self.duration / 3)
            self.loadLyrics(for: queue[0])
            self.updateNowPlaying()
            // Up next is the song's own radio, as when a song is played.
            self.extendWithRadio()
        }
    }

    /** Tries the song playing now again from the start, every stream afresh. */
    func retry() { load(sameListen: true, at: position > 1 ? position : nil) }

    func next() {
        if index + 1 < queue.count {
            index += 1
            load()
        } else if repeatMode == .all, !queue.isEmpty {
            index = 0
            load()
        } else if autoplay {
            extendWithRadio(thenAdvance: true)
        }
    }

    func previous() {
        // Past the opening seconds, back to the start of this song first.
        if position > 3 || index == 0 {
            seek(to: 0)
        } else {
            index -= 1
            load()
        }
    }

    func seek(to seconds: Double) {
        let t = CMTime(seconds: max(0, seconds), preferredTimescale: 600)
        position = max(0, seconds)
        player.seek(to: t, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] _ in
            Task { @MainActor in self?.updateNowPlaying() }
        }
    }

    // MARK: Loading

    private func load(autoplay play: Bool = true, sameListen: Bool = false, at: Double? = nil) {
        guard let song = current else { return }
        // The song before ends here (skipped, or played to its end) and this one's listen begins.
        if !sameListen || listenSong?.videoId != song.videoId {
            finishListen()
            beginListen(song)
        }
        loadTask?.cancel()
        advanceAfterRadio = false
        wantsToPlay = play
        error = nil
        countedPlay = false
        position = at ?? 0
        duration = Double(song.durationMs) / 1000
        isBuffering = true
        player.pause()
        player.replaceCurrentItem(with: nil)
        updateNowPlaying()
        loadLyrics(for: song)
        // A saved song plays from its file, with or without the network.
        if let offline = library.offline(song.videoId) {
            let item = AVPlayerItem(url: offline.url)
            // A video's listed length can differ from its audio, so only a song's own is trusted.
            if !song.isVideo, song.durationMs > 0 { Self.end(item, after: song.durationMs) }
            setLoudness(offline.loudnessDb)
            start(item, playing: play, at: at)
            return
        }
        triedSources = []
        resolve(song, resumeAt: at)
    }

    /** AVPlayer reads some of YouTube's AAC as twice its length, and plays the extra as silence. */
    private static func end(_ item: AVPlayerItem, after ms: Int64) {
        // A second over, as YouTube gives whole seconds.
        item.forwardPlaybackEndTime = CMTime(value: ms + 1000, timescale: 1000)
    }

    /**
     * Finds a stream for [song] that hasn't failed yet and plays it, from
     * [resumeAt] when it takes over from one that failed partway.
     */
    private func resolve(_ song: Song, resumeAt: Double?) {
        loadTask?.cancel()
        loadTask = Task { [weak self] in
            do {
                let tried = self?.triedSources ?? []
                let stream = try await Innertube.shared.stream(song.videoId, skipping: tried)
                guard !Task.isCancelled, let self, self.current?.videoId == song.videoId else { return }
                self.triedSources.insert(stream.source)
                var options: [String: Any] = [:]
                if let ua = stream.userAgent { options[AVURLAssetHTTPUserAgentKey] = ua }
                let asset = AVURLAsset(url: stream.url, options: options)
                let item = AVPlayerItem(asset: asset)
                item.preferredForwardBufferDuration = 30
                self.setLoudness(stream.loudnessDb)
                if let ms = stream.durationMs, ms > 0 {
                    self.duration = Double(ms) / 1000
                    Self.end(item, after: ms)
                }
                self.start(item, playing: self.wantsToPlay, at: resumeAt)
            } catch {
                guard !Task.isCancelled, let self, self.current?.videoId == song.videoId else { return }
                self.isBuffering = false
                self.error = Self.describe(error)
                // A refusal (403) is YouTube's mood, not the song: with the app on screen, stay on it so
                // Retry or Play picks up where it stopped. A stream already tried and failed counts, since
                // running out of others reads as "no stream". In the background or on the lock screen
                // nobody is there to tap Retry, so the music moves on to the next song instead.
                var refused = !self.triedSources.isEmpty
                if case Innertube.Failure.refused = error { refused = true }
                if refused, UIApplication.shared.applicationState == .active { return }
                // Skip what can't be played rather than stopping the music.
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                if self.wantsToPlay, self.current?.videoId == song.videoId, self.index + 1 < self.queue.count { self.next() }
            }
        }
    }

    /**
     * A stream that AVPlayer couldn't open, or that stopped partway (YouTube
     * can refuse a stream after its opening megabyte): the next one is tried
     * from where the music got to. Only once every stream has failed is the
     * reason shown.
     */
    private func streamFailed(_ item: AVPlayerItem, _ failure: Error?) {
        guard player.currentItem === item, let song = current else { return }
        if library.offline(song.videoId) == nil, triedSources.count < 4 {
            isBuffering = true
            resolve(song, resumeAt: position > 1 ? position : nil)
            return
        }
        isBuffering = false
        error = Self.describe(failure)
    }

    /** What went wrong, in words, with the system's code kept for a bug report. */
    static func describe(_ error: Error?) -> String {
        guard let error else { return "Couldn't play this song." }
        if let failure = error as? Innertube.Failure { return failure.description }
        let ns = error as NSError
        let root = (ns.userInfo[NSUnderlyingErrorKey] as? NSError) ?? ns
        if ns.domain == NSURLErrorDomain, [NSURLErrorNotConnectedToInternet, NSURLErrorNetworkConnectionLost, NSURLErrorTimedOut].contains(ns.code) {
            return "No connection. Check your network and try again."
        }
        // CoreMedia's "HTTP 403" and "HTTP 4xx" codes: the stream itself was refused.
        if root.domain == "CoreMediaErrorDomain", [-12660, -12938, -16845].contains(root.code) {
            return "YouTube refused the song's audio. Try again in a while, or on another network. (\(root.domain) \(root.code))"
        }
        return "Couldn't play this song. (\(root.domain) \(root.code))"
    }

    private func start(_ item: AVPlayerItem, playing: Bool, at resumeAt: Double? = nil) {
        item.audioTimePitchAlgorithm = pitchAlgorithm
        observe(item)
        player.replaceCurrentItem(with: item)
        if let resumeAt { player.seek(to: CMTime(seconds: resumeAt, preferredTimescale: 600)) }
        if playing { player.play() } else { isBuffering = false }
    }

    /** YouTube's loudness measure: loud masters come down, as on Android. */
    private func setLoudness(_ db: Double?) {
        baseVolume = db.map { Float(min(1, pow(10, -max(0, $0) / 20))) } ?? 1
        applyVolume()
    }

    private func applyVolume() { player.volume = baseVolume * fade }

    private var pitchAlgorithm: AVAudioTimePitchAlgorithm { keepPitch ? .spectral : .varispeed }

    private func applyRate() {
        player.defaultRate = speed
        if player.rate > 0 { player.rate = speed }
        updateNowPlaying()
    }

    // MARK: Sleep timer

    /** Stops the music in [minutes], with the last seconds faded out; nil turns the timer off. */
    func sleep(inMinutes minutes: Int?) {
        sleepAtSongEnd = false
        sleepAt = minutes.map { Date().addingTimeInterval(Double($0) * 60) }
        fade = 1
        applyVolume()
    }

    /** Stops the music when the song playing now ends. */
    func sleepAtEndOfSong() {
        sleepAt = nil
        sleepAtSongEnd = true
        fade = 1
        applyVolume()
    }

    private func sleepNow() {
        sleepAt = nil
        sleepAtSongEnd = false
        pause()
        fade = 1
        applyVolume()
    }

    private func observe(_ item: AVPlayerItem) {
        itemObservers = [
            item.observe(\.status) { [weak self] item, _ in
                Task { @MainActor in
                    guard let self else { return }
                    if item.status == .failed { self.streamFailed(item, item.error) }
                    if item.status == .readyToPlay, item.duration.isNumeric {
                        let end = item.forwardPlaybackEndTime
                        self.duration = end.isNumeric ? min(item.duration.seconds, end.seconds) : item.duration.seconds
                    }
                }
            },
        ]
        if let failObserver { NotificationCenter.default.removeObserver(failObserver) }
        failObserver = NotificationCenter.default.addObserver(forName: .AVPlayerItemFailedToPlayToEndTime, object: item, queue: .main) { [weak self] note in
            let failure = note.userInfo?[AVPlayerItemFailedToPlayToEndTimeErrorKey] as? Error
            MainActor.assumeIsolated { self?.streamFailed(item, failure) }
        }
        if let endObserver { NotificationCenter.default.removeObserver(endObserver) }
        endObserver = NotificationCenter.default.addObserver(forName: .AVPlayerItemDidPlayToEndTime, object: item, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated {
                guard let self else { return }
                // Played to its end: that listen is over, whatever comes next.
                self.finishListen()
                if let song = self.current { self.beginListen(song) }
                if self.sleepAtSongEnd {
                    self.sleepAtSongEnd = false
                    // Ready on the next song for the morning, but quiet.
                    if self.index + 1 < self.queue.count { self.index += 1; self.load(autoplay: false) } else { self.seek(to: 0) }
                } else if self.repeatMode == .one { self.seek(to: 0); self.player.play() } else { self.next() }
            }
        }
    }

    private func tick(_ seconds: Double) {
        guard seconds.isFinite else { return }
        position = seconds
        // A listen counts after 30 seconds, or half of a short song.
        if !countedPlay, let song = current, seconds >= min(30, max(duration, 1) / 2) {
            countedPlay = true
            library.recordPlay(song)
        }
        // The sleep timer: the last ten seconds fade out, then the music stops.
        if let sleepAt {
            let left = sleepAt.timeIntervalSinceNow
            if left <= 0 { sleepNow() } else if left < 10 { fade = Float(left / 10); applyVolume() }
        }
        // Near the end of the queue, have the radio's next songs ready.
        if autoplay, repeatMode != .all, index == queue.count - 1, duration > 0, duration - seconds < 25, radioTask == nil {
            extendWithRadio()
        }
    }

    /**
     * More songs after the last one: the radios of the last song and a couple
     * of earlier ones by other artists, all asked at once (what the listener let
     * play this session leads over what they skipped; see QueueEngine.seeds),
     * blended and put in the order this listener most likely plays through,
     * spaced by artist and album (see QueueEngine.upNext).
     */
    private func extendWithRadio(thenAdvance: Bool = false) {
        if thenAdvance { advanceAfterRadio = true }
        guard let seed = queue.last, radioTask == nil else { return }
        let run = radioRun
        let seeds = reco.seeds(queue)
        radioTask = Task { [weak self] in
            defer { Task { @MainActor in if self?.radioRun == run { self?.radioTask = nil; self?.advanceAfterRadio = false } } }
            let radios = await withTaskGroup(of: (Int, [Song]).self, returning: [[Song]].self) { group in
                for (i, song) in seeds.enumerated() {
                    group.addTask { (i, (try? await MusicRepository.radio(after: song)) ?? []) }
                }
                var out = [[Song]](repeating: [], count: seeds.count)
                for await answer in group { out[answer.0] = answer.1 }
                return out
            }
            guard let self, !Task.isCancelled, self.radioRun == run, self.queue.last?.videoId == seed.videoId else { return }
            let known = Set(self.queue.map(\.videoId))
            let unheard = radios.map { $0.filter { !known.contains($0.videoId) } }
            guard unheard.contains(where: { !$0.isEmpty }) else { return }
            let fresh = self.reco.upNext(radios: unheard, queue: self.queue, records: self.library.listens, liked: self.library.liked)
            for song in fresh { self.origins[song.videoId] = (tier: .autoplay, source: nil) }
            self.queue.append(contentsOf: fresh)
            self.unshuffled?.append(contentsOf: fresh)
            if self.advanceAfterRadio { self.next() }
        }
    }

    // MARK: Listening

    private func beginListen(_ song: Song) {
        listenSong = song
        let origin = origins[song.videoId]
        listenTier = origin?.tier ?? .context
        listenSource = origin?.source
        listenStartedAt = Date()
        listenedMs = 0
        listenSince = player.timeControlStatus == .playing ? Date() : nil
    }

    private func pauseListen() {
        if let since = listenSince { listenedMs += Int64(Date().timeIntervalSince(since) * 1000) }
        listenSince = nil
    }

    /**
     * The listen under way is over (skipped under 30 seconds, played through,
     * or stopped part way): how it went goes to the recommendations (the
     * session, the playlists played from, the habits and the taste model; see
     * Recommender.listened) and to the library (how long it played, or kept as
     * a skip), and a skip turns AutoPlay's songs still to come towards what was
     * let play.
     */
    private func finishListen() {
        pauseListen()
        guard let song = listenSong else { return }
        listenSong = nil
        let heard = listenedMs
        listenedMs = 0
        guard heard > 0 else { return }
        let length: Int64? = duration > 0 ? Int64(duration * 1000) : nil
        let outcome = reco.listened(song, tier: listenTier, sourceKey: listenSource, heardMs: heard, lengthMs: length,
                                    startedAt: epochMs(listenStartedAt), records: library.listens, liked: library.liked)
        library.finishListen(song, startedAt: listenStartedAt, listenedMs: heard)
        if outcome == .skipped { steerAfterSkip() }
    }

    /**
     * After a skip, AutoPlay's songs still to come put back in order with it
     * taken in (see QueueEngine.steer). The next song stays where it is; songs
     * the listener queued keep their places. Not while one song repeats.
     */
    private func steerAfterSkip() {
        guard repeatMode != .one else { return }
        let from = index + 2
        guard from < queue.count - 1 else { return }
        let origins = self.origins
        let tail = Array(queue[from...])
        guard let order = reco.steer(tail, tier: { origins[$0.videoId]?.tier ?? .context }, before: Array(queue[..<from]),
                                     records: library.listens, liked: library.liked) else { return }
        queue.replaceSubrange(from..., with: order)
    }

    private func loadLyrics(for song: Song) {
        lyricsTask?.cancel()
        lyrics = nil
        lyricsLoading = true
        lyricsTask = Task { [weak self] in
            let found = try? await Lrclib.lookup(title: song.title, artist: song.artist, durationMs: song.durationMs)
            guard !Task.isCancelled, let self, self.current?.videoId == song.videoId else { return }
            self.lyrics = found ?? nil
            self.lyricsLoading = false
        }
    }

    // MARK: System

    private func configureSession() {
        let session = AVAudioSession.sharedInstance()
        try? session.setCategory(.playback, mode: .default, policy: .longFormAudio)
        try? session.setActive(true)
        NotificationCenter.default.addObserver(forName: AVAudioSession.interruptionNotification, object: nil, queue: .main) { [weak self] note in
            guard let raw = note.userInfo?[AVAudioSessionInterruptionTypeKey] as? UInt, let type = AVAudioSession.InterruptionType(rawValue: raw) else { return }
            let opts = AVAudioSession.InterruptionOptions(rawValue: note.userInfo?[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0)
            MainActor.assumeIsolated {
                guard let self else { return }
                if type == .began { self.playingBeforeInterruption = self.wantsToPlay; return }
                // Only music that was on comes back after a call, not a song paused before it.
                if self.playingBeforeInterruption, self.wantsToPlay, opts.contains(.shouldResume) { self.player.play() }
                self.playingBeforeInterruption = false
            }
        }
        // Headphones out: pause, as every music app does.
        NotificationCenter.default.addObserver(forName: AVAudioSession.routeChangeNotification, object: nil, queue: .main) { [weak self] note in
            guard let raw = note.userInfo?[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  AVAudioSession.RouteChangeReason(rawValue: raw) == .oldDeviceUnavailable else { return }
            MainActor.assumeIsolated { self?.pause() }
        }
    }

    private func configureRemoteCommands() {
        let c = MPRemoteCommandCenter.shared()
        c.playCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.toggle() }; return .success }
        c.pauseCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.pause() }; return .success }
        c.togglePlayPauseCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.toggle() }; return .success }
        c.nextTrackCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.next() }; return .success }
        c.previousTrackCommand.addTarget { [weak self] _ in MainActor.assumeIsolated { self?.previous() }; return .success }
        c.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let e = event as? MPChangePlaybackPositionCommandEvent else { return .commandFailed }
            MainActor.assumeIsolated { self?.seek(to: e.positionTime) }
            return .success
        }
    }

    private func updateNowPlaying() {
        guard let song = current else {
            MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
            return
        }
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: song.title,
            MPMediaItemPropertyArtist: song.artist,
            MPMediaItemPropertyPlaybackDuration: duration,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: position,
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? Double(speed) : 0.0,
            MPNowPlayingInfoPropertyDefaultPlaybackRate: Double(speed),
        ]
        if let album = song.albumName { info[MPMediaItemPropertyAlbumTitle] = album }
        let existing = MPNowPlayingInfoCenter.default().nowPlayingInfo
        if artworkFor == song.videoId, let art = existing?[MPMediaItemPropertyArtwork] { info[MPMediaItemPropertyArtwork] = art }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
        if artworkFor != song.videoId, let url = song.thumbnailUrl.artworkAt(Art.player) {
            artworkFor = song.videoId
            Task {
                guard let (data, _) = try? await URLSession.shared.data(from: url), let image = UIImage(data: data) else { return }
                await MainActor.run {
                    guard self.current?.videoId == song.videoId else { return }
                    var now = MPNowPlayingInfoCenter.default().nowPlayingInfo ?? info
                    now[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: image.size) { _ in image }
                    MPNowPlayingInfoCenter.default().nowPlayingInfo = now
                }
            }
        }
    }
}
