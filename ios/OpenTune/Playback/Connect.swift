import Combine
import OpenTuneCore
import UIKit

/** Connect on this iPhone: keeps the pairing and runs the session while the app is alive. */
@MainActor
final class ConnectController: ObservableObject {
    @Published private(set) var devices: [ConnectDevice] = []
    @Published private(set) var paired = false
    @Published var notice: String?

    private let player: Player
    private let library: Library
    private var session: ConnectSession?
    private var watch: AnyCancellable?

    init(player: Player, library: Library) {
        self.player = player
        self.library = library
        if let saved = UserDefaults.standard.string(forKey: "connect.secret"), let group = ConnectGroup(saved) { start(group) }
        watch = player.objectWillChange
            // The player publishes four times a second; what matters to the others changes far less.
            .receive(on: RunLoop.main)
            .compactMap { [weak player] _ in player.map { "\($0.current?.videoId ?? "")|\($0.isPlaying)|\($0.isBuffering)|\($0.queue.count)|\($0.index)" } }
            .removeDuplicates()
            .debounce(for: .milliseconds(150), scheduler: RunLoop.main)
            .sink { [weak self] _ in self?.session?.localChanged() }
    }

    /** False when [text] isn't a pairing link or code. */
    func pair(_ text: String) -> Bool {
        guard let group = ConnectGroup(text) else { return false }
        session?.stop()
        UserDefaults.standard.set(group.encoded, forKey: "connect.secret")
        start(group)
        return true
    }

    func unpair() {
        session?.stop()
        session = nil
        devices = []
        paired = false
        UserDefaults.standard.removeObject(forKey: "connect.secret")
    }

    func move(to device: ConnectDevice) { session?.move(to: device.id) }
    func playHere(from device: ConnectDevice) { session?.playHere(from: device.id) }

    private func start(_ group: ConnectGroup) {
        let id = UserDefaults.standard.string(forKey: "connect.id")
            ?? String(UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased().prefix(12))
        UserDefaults.standard.set(id, forKey: "connect.id")
        session = ConnectSession(group: group, deviceId: id, name: UIDevice.current.name, player: player, library: library,
                                 changed: { [weak self] in self?.devices = $0 }, notice: { [weak self] in self?.notice = $0 })
        session?.start()
        paired = session != nil
    }
}

extension Library: ConnectLibrary {
    func syncIndex() -> SyncIndex { store.syncIndex() }

    // refresh() redraws every screen that shows the library, so only when the sync changed something.
    func syncAnswer(_ theirs: SyncIndex) -> [SyncPart] {
        let ids = store.playlists.map(\.id)
        let parts = store.syncAnswer(theirs)
        if store.playlists.map(\.id) != ids { refresh() }
        return parts
    }

    func syncMerge(_ part: SyncPart) {
        let before = (store.playlists, store.liked)
        store.syncMerge(part)
        if store.playlists != before.0 || store.liked != before.1 { refresh() }
    }
}

extension Player: ConnectPlayer {
    /** Only YouTube songs mean anything to another device. */
    private static func track(_ song: Song) -> ConnectTrack? {
        guard song.videoId.range(of: "^[A-Za-z0-9_-]{11}$", options: .regularExpression) != nil else { return nil }
        return ConnectTrack(id: song.videoId, title: song.title, artist: song.artist, thumb: song.thumbnailUrl,
                            length: song.durationText, album: song.albumName)
    }

    func connectSnapshot() -> ConnectSnapshot {
        let track = current.flatMap(Self.track)
        return ConnectSnapshot(track: track, isPrivate: current != nil && track == nil, playing: isPlaying && !isBuffering,
                               wants: isPlaying || isBuffering, pos: Int64(position * 1000),
                               queue: upNext.prefix(100).compactMap(Self.track), shuffle: shuffled, repeatMode: repeatMode.rawValue)
    }

    func connectLoad(_ queue: [ConnectTrack], index: Int, pos: Int64, playing: Bool) -> Bool {
        guard queue.indices.contains(index), Self.track(Self.song(queue[index])) != nil else { return false }
        take(queue.map(Self.song), from: index, at: Double(pos) / 1000, playing: playing)
        return true
    }

    private static func song(_ t: ConnectTrack) -> Song {
        Song(videoId: t.id, title: t.title, artist: t.artist ?? "", thumbnailUrl: t.thumb, durationText: t.length, albumName: t.album)
    }

    func connectCommand(_ m: ConnectMessage) -> Bool {
        switch m.action {
        case "play": if !isPlaying { toggle() }
        case "pause": pause()
        case "next": next()
        case "previous": previous()
        case "seek": seek(to: Double(m.pos ?? 0) / 1000)
        case "repeat": guard let mode = m.mode.flatMap(RepeatMode.init) else { return false }; repeatMode = mode
        case "shuffle": if shuffled != ((m.value ?? 0) > 0.5) { toggleShuffle() }
        case "playTrack": guard let t = m.track else { return false }; play([Self.song(t)])
        case "addToQueue": (m.tracks ?? []).map(Self.song).forEach(addToQueue)
        case "playNext": (m.tracks ?? []).map(Self.song).reversed().forEach(playNext)
        // iOS doesn't let an app set the phone's volume.
        default: return false
        }
        return true
    }
}
