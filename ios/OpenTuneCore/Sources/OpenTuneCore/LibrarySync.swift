import CryptoKit
import Foundation

/*
 * Playlists, folders and likes between this person's devices, over Connect. Songs are
 * only ever added: see docs/superpowers/specs/2026-12-09-library-sync-design.md.
 * The Kotlin twin is core/.../connect/LibrarySync.kt.
 */

public struct SyncEntry: Codable, Equatable, Sendable {
    public var id: String
    public var name: String
    public var hash: String
}

public struct SyncIndex: Codable, Equatable, Sendable {
    public var likes: [String: String]?
    public var lists: [SyncEntry]?
    /** A hash of the removals. */
    public var marks: String?
}

/** Some of one playlist's songs, or with no [id] some liked songs. Times are in ms. */
public struct SyncPart: Codable, Equatable, Sendable {
    public var id: String?
    public var name: String?
    public var folder: String?
    public var placedAt: Int64?
    public var createdAt: Int64?
    public var modifiedAt: Int64?
    public var songs: [ConnectTrack]?
    /** Removals instead of songs: key to the time in ms, negative for removed, positive for put back. */
    public var marks: [String: Int64]?
}

@MainActor public protocol ConnectLibrary: AnyObject {
    func syncIndex() -> SyncIndex
    /** What the device with [theirs] is missing. */
    func syncAnswer(_ theirs: SyncIndex) -> [SyncPart]
    func syncMerge(_ part: SyncPart)
}

enum LibrarySync {
    static let chunk = 80
    static func like(_ video: String) -> String { "l/\(video)" }
    static func entry(_ list: String, _ video: String) -> String { "s/\(list)/\(video)" }
    static func list(_ id: String) -> String { "p/\(id)" }
    static func hash(_ marks: [String: Int64]) -> String { hash(marks.map { "\($0.key)=\($0.value)" }.sorted()) }

    static func hash(_ lines: [String]) -> String {
        CryptoKit.SHA256.hash(data: Data(lines.joined(separator: "\n").utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
    }

    static func hash(_ p: LocalPlaylist) -> String { hash([p.name, p.folder ?? ""] + p.songs.map(\.videoId).filter(isShared).sorted()) }
    static func bucket(_ id: String) -> String { String(id.utf8.reduce(0) { $0 + Int($1) } % 24) }
    static func key(_ name: String) -> String { name.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() }
    /** Only YouTube's songs mean anything to another device. */
    static func isShared(_ id: String) -> Bool {
        // Not a regular expression: this runs for every song in the library every few seconds.
        id.utf8.count == 11 && id.utf8.allSatisfy { c in
            (48...57).contains(c) || (65...90).contains(c) || (97...122).contains(c) || c == 45 || c == 95
        }
    }

    static func track(_ s: Song) -> ConnectTrack {
        ConnectTrack(id: s.videoId, title: s.title, artist: s.artist, thumb: s.thumbnailUrl, length: s.durationText, album: s.albumName)
    }

    static func song(_ t: ConnectTrack) -> Song {
        Song(videoId: t.id, title: t.title, artist: t.artist ?? "", thumbnailUrl: t.thumb, durationText: t.length, albumName: t.album)
    }

    static func chunks(_ songs: [Song]) -> [[ConnectTrack]] {
        let tracks = songs.filter { isShared($0.videoId) }.map(track)
        return stride(from: 0, to: tracks.count, by: chunk).map { Array(tracks[$0 ..< min($0 + chunk, tracks.count)]) }
    }

    static func ms(_ d: Date) -> Int64 { Int64(d.timeIntervalSince1970 * 1000) }
    static func date(_ ms: Int64) -> Date { Date(timeIntervalSince1970: Double(ms) / 1000) }

    static func likeHashes(_ liked: [Song]) -> [String: String] {
        Dictionary(grouping: liked.map(\.videoId).filter(isShared), by: bucket).mapValues { hash($0.sorted()) }
    }
}
