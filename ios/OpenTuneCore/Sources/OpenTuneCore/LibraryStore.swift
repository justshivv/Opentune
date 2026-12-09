import Foundation

/** One listen: a song that played long enough to count, or one skipped (see [LibraryStore.skips]). */
public struct PlayRecord: Codable, Hashable, Sendable {
    public var song: Song
    public var playedAt: Date
    /** How long it was listened to; nil for a listen from before this was kept. */
    public var listenedMs: Int64?

    public init(song: Song, playedAt: Date, listenedMs: Int64? = nil) {
        self.song = song
        self.playedAt = playedAt
        self.listenedMs = listenedMs
    }
}

/** A playlist made on the phone. */
public struct LocalPlaylist: Codable, Hashable, Identifiable, Sendable {
    public var id: String
    public var name: String
    public var songs: [Song]
    public var createdAt: Date
    /** The folder it's kept in. A folder exists while a playlist is in it. */
    public var folder: String?
    /** When its name or songs last changed; nil if they haven't since it was made. */
    public var modifiedAt: Date?
    /** When the name or folder was last chosen, so the later choice wins between devices. */
    public var placedAt: Date?

    /** Up to four different covers, for the playlist's tile. */
    public var covers: [String] {
        var seen = Set<String>()
        return songs.compactMap(\.thumbnailUrl).filter { seen.insert($0).inserted }.prefix(4).map { $0 }
    }
}

/** An album or YouTube Music playlist kept in the library with the heart on its page. */
public struct SavedCollection: Codable, Hashable, Identifiable, Sendable {
    public var browseId: String
    public var title: String
    public var subtitle: String
    public var thumbnailUrl: String?
    public var savedAt: Date

    public var id: String { browseId }

    public init(browseId: String, title: String, subtitle: String, thumbnailUrl: String?, savedAt: Date = Date()) {
        self.browseId = browseId
        self.title = title
        self.subtitle = subtitle
        self.thumbnailUrl = thumbnailUrl
        self.savedAt = savedAt
    }
}

/** A song saved for listening offline: its file sits in the downloads folder under [fileName]. */
public struct DownloadedSong: Codable, Hashable, Identifiable, Sendable {
    public var song: Song
    public var fileName: String
    public var bytes: Int64
    public var loudnessDb: Double?
    public var savedAt: Date

    public var id: String { song.videoId }

    public init(song: Song, fileName: String, bytes: Int64, loudnessDb: Double?, savedAt: Date = Date()) {
        self.song = song
        self.fileName = fileName
        self.bytes = bytes
        self.loudnessDb = loudnessDb
        self.savedAt = savedAt
    }
}

/**
 * Liked songs, playlists, saved albums, downloads, recent searches and
 * listening history, kept on the phone in one JSON file, the way the Android
 * app keeps them. Nothing leaves the device.
 */
public final class LibraryStore: @unchecked Sendable {
    struct Document: Codable {
        var liked: [Song] = []
        var history: [PlayRecord] = []
        var playlists: [LocalPlaylist] = []
        var saved: [SavedCollection] = []
        var downloads: [DownloadedSong] = []
        var searches: [String] = []
        var skips: [PlayRecord] = []
        /** What was removed, so sync takes it off the other devices too (see LibrarySync). */
        var marks: [String: Int64]? = nil

        init() {}

        // A library from before playlists and downloads has only the first two; the rest start empty.
        init(from decoder: Decoder) throws {
            let c = try decoder.container(keyedBy: CodingKeys.self)
            liked = try c.decodeIfPresent([Song].self, forKey: .liked) ?? []
            history = try c.decodeIfPresent([PlayRecord].self, forKey: .history) ?? []
            playlists = try c.decodeIfPresent([LocalPlaylist].self, forKey: .playlists) ?? []
            saved = try c.decodeIfPresent([SavedCollection].self, forKey: .saved) ?? []
            downloads = try c.decodeIfPresent([DownloadedSong].self, forKey: .downloads) ?? []
            searches = try c.decodeIfPresent([String].self, forKey: .searches) ?? []
            skips = try c.decodeIfPresent([PlayRecord].self, forKey: .skips) ?? []
            marks = try c.decodeIfPresent([String: Int64].self, forKey: .marks)
        }
    }

    private let file: URL
    private let queue = DispatchQueue(label: "opentune.library")
    private var doc: Document

    /** How many plays history keeps. */
    public static let historyLimit = 500
    /** How many recent searches are kept. */
    public static let searchLimit = 20
    /** How many skips are kept. */
    public static let skipLimit = 300

    /** Where downloaded songs' files are kept. */
    public let downloadsFolder: URL

    public init(directory: URL) {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        file = directory.appendingPathComponent("library.json")
        downloadsFolder = directory.appendingPathComponent("Downloads", isDirectory: true)
        try? FileManager.default.createDirectory(at: downloadsFolder, withIntermediateDirectories: true)
        if let data = try? Data(contentsOf: file), let d = try? JSONDecoder().decode(Document.self, from: data) {
            doc = d
        } else {
            doc = Document()
        }
    }

    public var liked: [Song] { queue.sync { doc.liked } }
    public var history: [PlayRecord] { queue.sync { doc.history } }
    public var playlists: [LocalPlaylist] { queue.sync { doc.playlists } }
    public var saved: [SavedCollection] { queue.sync { doc.saved } }
    public var downloads: [DownloadedSong] { queue.sync { doc.downloads } }
    public var searches: [String] { queue.sync { doc.searches } }

    public func isLiked(_ videoId: String) -> Bool { queue.sync { doc.liked.contains { $0.videoId == videoId } } }

    /** Likes or unlikes [song]; returns whether it is now liked. */
    @discardableResult
    public func toggleLike(_ song: Song) -> Bool {
        queue.sync {
            if let i = doc.liked.firstIndex(where: { $0.videoId == song.videoId }) {
                doc.liked.remove(at: i)
                mark(LibrarySync.like(song.videoId), gone: true)
                save()
                return false
            }
            doc.liked.insert(song, at: 0)
            mark(LibrarySync.like(song.videoId), gone: false)
            save()
            return true
        }
    }

    public func recordPlay(_ song: Song, at date: Date = Date()) {
        queue.sync {
            // Played again soon after: one listen, moved to the top.
            doc.history.removeAll { $0.song.videoId == song.videoId && date.timeIntervalSince($0.playedAt) < 600 }
            doc.history.insert(PlayRecord(song: song, playedAt: date), at: 0)
            if doc.history.count > Self.historyLimit { doc.history.removeLast(doc.history.count - Self.historyLimit) }
            save()
        }
    }

    /**
     * Songs skipped in their first seconds, newest first: kept apart from
     * history so they don't show there, for the queue's choices (a song skipped
     * each time is one to play less).
     */
    public var skips: [PlayRecord] { queue.sync { doc.skips } }

    /** History and skips together, newest first: every listen the recommendations learn from. */
    public var listens: [PlayRecord] {
        queue.sync { (doc.history + doc.skips).sorted { $0.playedAt > $1.playedAt } }
    }

    /**
     * A listen of [song] that began at [startedAt] ended after [listenedMs]: the
     * history's record of it, when it played long enough to have one, keeps how
     * long; a skip under [skipUnderMs] is kept in [skips] instead.
     */
    public func finishListen(_ song: Song, startedAt: Date, listenedMs: Int64, skipUnderMs: Int64 = 30_000, at date: Date = Date()) {
        queue.sync {
            if let i = doc.history.firstIndex(where: { $0.song.videoId == song.videoId && $0.playedAt >= startedAt }) {
                doc.history[i].listenedMs = listenedMs
            } else if listenedMs >= 1_000, listenedMs < skipUnderMs {
                doc.skips.insert(PlayRecord(song: song, playedAt: date, listenedMs: listenedMs), at: 0)
                if doc.skips.count > Self.skipLimit { doc.skips.removeLast(doc.skips.count - Self.skipLimit) }
            } else {
                return
            }
            save()
        }
    }

    /** Recent distinct songs, newest first. */
    public func recentSongs(limit: Int = 20) -> [Song] {
        var seen = Set<String>()
        return history.map(\.song).filter { seen.insert($0.videoId).inserted }.prefix(limit).map { $0 }
    }

    public func clearHistory() {
        queue.sync {
            doc.history = []
            doc.skips = []
            save()
        }
    }

    // MARK: Playlists

    /** A new, empty playlist at the top of the list; its id is returned. */
    @discardableResult
    public func createPlaylist(_ name: String, at date: Date = Date()) -> String {
        let id = "pl-" + UUID().uuidString.prefix(8).lowercased()
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        queue.sync {
            doc.playlists.insert(LocalPlaylist(id: id, name: clean.isEmpty ? "New playlist" : clean, songs: [], createdAt: date), at: 0)
            save()
        }
        return id
    }

    public func renamePlaylist(_ id: String, to name: String) {
        let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty else { return }
        editPlaylist(id) { $0.name = clean; $0.placedAt = Date() }
    }

    /** Puts the playlist in the folder [name]; nil or a blank name takes it out. */
    public func movePlaylist(_ id: String, toFolder name: String?) {
        let clean = name?.trimmingCharacters(in: .whitespacesAndNewlines)
        editPlaylist(id) { $0.folder = clean?.isEmpty == false ? clean : nil; $0.placedAt = Date() }
    }

    public func deletePlaylist(_ id: String) {
        queue.sync {
            doc.playlists.removeAll { $0.id == id }
            mark(LibrarySync.list(id), gone: true)
            save()
        }
    }

    /** Adds [song] at the end; false when it was already there. */
    @discardableResult
    public func addToPlaylist(_ id: String, _ song: Song) -> Bool {
        var added = false
        editPlaylist(id) { p in
            guard !p.songs.contains(where: { $0.videoId == song.videoId }) else { return }
            p.songs.append(song)
            mark(LibrarySync.entry(id, song.videoId), gone: false)
            added = true
        }
        return added
    }

    /** Adds each of [songs] not there yet, in order, with one write. */
    public func addAllToPlaylist(_ id: String, _ songs: [Song]) {
        editPlaylist(id) { p in
            var seen = Set(p.songs.map(\.videoId))
            let new = songs.filter { seen.insert($0.videoId).inserted }
            new.forEach { mark(LibrarySync.entry(id, $0.videoId), gone: false) }
            p.songs += new
        }
    }

    public func removeFromPlaylist(_ id: String, videoId: String) {
        editPlaylist(id) {
            $0.songs.removeAll { $0.videoId == videoId }
            mark(LibrarySync.entry(id, videoId), gone: true)
        }
    }

    /** The playlist's songs in a new order, as the list's drag left them. */
    public func reorderPlaylist(_ id: String, _ songs: [Song]) {
        editPlaylist(id) { p in
            // Only a reorder: nothing added or lost on the way.
            guard Set(songs.map(\.videoId)) == Set(p.songs.map(\.videoId)), songs.count == p.songs.count else { return }
            p.songs = songs
        }
    }

    // MARK: Sync between devices (see LibrarySync)

    /** A removal is always noted; an addition only over an earlier removal. Called inside [queue]. */
    private func mark(_ key: String, gone: Bool) {
        guard gone || doc.marks?[key] != nil else { return }
        let now = LibrarySync.ms(Date())
        doc.marks = (doc.marks ?? [:]).merging([key: gone ? -now : now]) { $1 }
    }

    private func isGone(_ key: String) -> Bool { (doc.marks?[key] ?? 0) < 0 }

    /** The other device's removals (and later re-additions): the later word on each wins. */
    private func take(_ theirs: [String: Int64]) {
        var marks = doc.marks ?? [:]
        let newer = theirs.filter { abs($0.value) > abs(marks[$0.key] ?? 0) }
        guard !newer.isEmpty else { return }
        marks.merge(newer) { $1 }
        doc.marks = marks
        // A copy to ask: the lists below can't read doc while they're being changed.
        let gone = Set(marks.filter { $0.value < 0 }.keys)
        doc.liked.removeAll { gone.contains(LibrarySync.like($0.videoId)) }
        doc.playlists.removeAll { gone.contains(LibrarySync.list($0.id)) }
        for i in doc.playlists.indices {
            let id = doc.playlists[i].id
            doc.playlists[i].songs.removeAll { gone.contains(LibrarySync.entry(id, $0.videoId)) }
        }
        save()
    }

    public func syncIndex() -> SyncIndex {
        queue.sync {
            SyncIndex(likes: LibrarySync.likeHashes(doc.liked),
                      lists: doc.playlists.map { SyncEntry(id: $0.id, name: $0.name, hash: LibrarySync.hash($0)) },
                      marks: LibrarySync.hash(doc.marks ?? [:]))
        }
    }

    public func syncAnswer(_ theirs: SyncIndex) -> [SyncPart] {
        queue.sync {
            var parts: [SyncPart] = []
            // Removals go first, so what follows isn't added back over one.
            if let marks = doc.marks, LibrarySync.hash(marks) != theirs.marks {
                let sorted = marks.sorted { $0.key < $1.key }
                parts = stride(from: 0, to: sorted.count, by: 300).map {
                    SyncPart(marks: Dictionary(uniqueKeysWithValues: sorted[$0 ..< min($0 + 300, sorted.count)].map { ($0.key, $0.value) }))
                }
            }
            let lists = theirs.lists ?? []
            let mine = Set(doc.playlists.map(\.id))
            var adopted = false
            for i in doc.playlists.indices {
                var p = doc.playlists[i]
                var match = lists.first { $0.id == p.id }
                if match == nil {
                    match = lists.first { !mine.contains($0.id) && LibrarySync.key($0.name) == LibrarySync.key(p.name) }
                    // The same playlist made on each: both settle on one id, so a rename follows.
                    if let m = match, m.id < p.id, !doc.playlists.contains(where: { $0.id == m.id }) {
                        p.id = m.id
                        doc.playlists[i].id = m.id
                        adopted = true
                    }
                }
                if match?.hash == LibrarySync.hash(p) { continue }
                let chunks = LibrarySync.chunks(p.songs)
                for songs in chunks.isEmpty ? [[]] : chunks {
                    parts.append(SyncPart(id: p.id, name: p.name, folder: p.folder, placedAt: p.placedAt.map(LibrarySync.ms),
                                          createdAt: LibrarySync.ms(p.createdAt), modifiedAt: p.modifiedAt.map(LibrarySync.ms), songs: songs))
                }
            }
            let hashes = LibrarySync.likeHashes(doc.liked)
            let missing = doc.liked.filter { let b = LibrarySync.bucket($0.videoId); return hashes[b] != theirs.likes?[b] }
            parts += LibrarySync.chunks(missing).map { SyncPart(songs: $0) }
            if adopted { save() }
            return parts
        }
    }

    public func syncMerge(_ part: SyncPart) {
        queue.sync {
            if let marks = part.marks { return take(marks) }
            if let id = part.id, isGone(LibrarySync.list(id)) { return }
            let songs = (part.songs ?? []).filter {
                LibrarySync.isShared($0.id) && !isGone((part.id == nil ? LibrarySync.like($0.id) : LibrarySync.entry(part.id!, $0.id)))
            }.map(LibrarySync.song)
            guard let id = part.id else {
                var seen = Set(doc.liked.map(\.videoId))
                let new = songs.filter { seen.insert($0.videoId).inserted }
                guard !new.isEmpty else { return }
                doc.liked.insert(contentsOf: new, at: 0)
                return save()
            }
            guard let name = part.name, !name.isEmpty else { return }
            let placed = part.placedAt ?? 0
            let created = part.createdAt.flatMap { $0 > 0 ? LibrarySync.date($0) : nil }
            let modified = part.modifiedAt.flatMap { $0 > 0 ? LibrarySync.date($0) : nil }
            if let i = doc.playlists.firstIndex(where: { $0.id == id }) ?? doc.playlists.firstIndex(where: { LibrarySync.key($0.name) == LibrarySync.key(name) }) {
                var p = doc.playlists[i]
                var seen = Set(p.songs.map(\.videoId))
                p.songs += songs.filter { seen.insert($0.videoId).inserted && !isGone(LibrarySync.entry(p.id, $0.videoId)) }
                // The later choice of name and folder; a tie goes the same way on both devices.
                if (placed, part.folder ?? "", name) > (p.placedAt.map(LibrarySync.ms) ?? 0, p.folder ?? "", p.name) {
                    p.name = name
                    p.folder = part.folder
                    p.placedAt = placed > 0 ? LibrarySync.date(placed) : nil
                }
                if let modified, modified > (p.modifiedAt ?? p.createdAt) { p.modifiedAt = modified }
                guard p != doc.playlists[i] else { return }
                doc.playlists[i] = p
            } else {
                var seen = Set<String>()
                doc.playlists.append(LocalPlaylist(id: id, name: name, songs: songs.filter { seen.insert($0.videoId).inserted },
                                                   createdAt: created ?? Date(), folder: part.folder, modifiedAt: modified,
                                                   placedAt: placed > 0 ? LibrarySync.date(placed) : nil))
            }
            save()
        }
    }

    private func editPlaylist(_ id: String, _ change: (inout LocalPlaylist) -> Void) {
        queue.sync {
            guard let i = doc.playlists.firstIndex(where: { $0.id == id }) else { return }
            let before = doc.playlists[i]
            // Changed as a copy: [change] may note a removal, which writes to doc too.
            var edited = before
            change(&edited)
            doc.playlists[i] = edited
            // Moving it between folders isn't changing the playlist.
            if doc.playlists[i].name != before.name || doc.playlists[i].songs != before.songs { doc.playlists[i].modifiedAt = Date() }
            save()
        }
    }

    // MARK: Saved albums and playlists

    public func isSaved(_ browseId: String) -> Bool { queue.sync { doc.saved.contains { $0.browseId == browseId } } }

    /** Saves or forgets [item]; returns whether it is now saved. */
    @discardableResult
    public func toggleSaved(_ item: SavedCollection) -> Bool {
        queue.sync {
            if let i = doc.saved.firstIndex(where: { $0.browseId == item.browseId }) {
                doc.saved.remove(at: i)
                save()
                return false
            }
            doc.saved.insert(item, at: 0)
            save()
            return true
        }
    }

    // MARK: Downloads

    public func download(_ videoId: String) -> DownloadedSong? { queue.sync { doc.downloads.first { $0.song.videoId == videoId } } }

    /** The downloaded file for [videoId], when it's there and on disk. */
    public func downloadedFile(_ videoId: String) -> URL? {
        guard let d = download(videoId) else { return nil }
        let url = downloadsFolder.appendingPathComponent(d.fileName)
        return FileManager.default.fileExists(atPath: url.path) ? url : nil
    }

    public func addDownload(_ d: DownloadedSong) {
        queue.sync {
            doc.downloads.removeAll { $0.song.videoId == d.song.videoId }
            doc.downloads.insert(d, at: 0)
            save()
        }
    }

    /** Forgets the download and deletes its file. */
    public func removeDownload(_ videoId: String) {
        queue.sync {
            for d in doc.downloads where d.song.videoId == videoId {
                try? FileManager.default.removeItem(at: downloadsFolder.appendingPathComponent(d.fileName))
            }
            doc.downloads.removeAll { $0.song.videoId == videoId }
            save()
        }
    }

    // MARK: Recent searches

    /** Keeps [query] at the top of recent searches, once. */
    public func recordSearch(_ query: String) {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return }
        queue.sync {
            doc.searches.removeAll { $0.caseInsensitiveCompare(q) == .orderedSame }
            doc.searches.insert(q, at: 0)
            if doc.searches.count > Self.searchLimit { doc.searches.removeLast(doc.searches.count - Self.searchLimit) }
            save()
        }
    }

    public func removeSearch(_ query: String) {
        queue.sync {
            doc.searches.removeAll { $0 == query }
            save()
        }
    }

    public func clearSearches() {
        queue.sync {
            doc.searches = []
            save()
        }
    }

    private func save() {
        guard let data = try? JSONEncoder().encode(doc) else { return }
        try? data.write(to: file, options: .atomic)
    }
}
