import Foundation

/** Home's recommendations from Liked Songs: more by the artists in them, features included. Twin of LikedPicks.kt. */
public enum LikedPicks {
    public struct Row: Sendable {
        public let artist: String
        public let songs: [Song]
    }

    /** The artists liked most, credited or featured; ties go to the one liked later. */
    public static func artists(_ liked: [Song], limit: Int = 8) -> [String] {
        var counts: [String: Int] = [:]
        var order: [String] = []
        for song in liked {
            var credits = [song.artist]
            if let r = song.title.range(of: #"[(\[](?:feat|ft)\.? [^)\]]+[)\]]"#, options: [.regularExpression, .caseInsensitive]),
               let space = song.title[r].firstIndex(of: " ") {
                credits.append(String(song.title[r][space...].dropLast()))
            }
            var seen = Set<String>()
            for name in credits.flatMap({ $0.replacingOccurrences(of: " & ", with: ", ").components(separatedBy: ", ") }) {
                let name = name.trimmingCharacters(in: .whitespaces)
                guard !name.isEmpty, seen.insert(name).inserted else { continue }
                if counts[name] == nil { order.append(name) }
                counts[name, default: 0] += 1
            }
        }
        let ranked = order.enumerated().sorted { (counts[$0.element]!, -$0.offset) > (counts[$1.element]!, -$1.offset) }
        return ranked.prefix(limit).map(\.element)
    }

    /** A row for each artist: their songs not liked yet. One that finds nothing is left out. */
    public static func rows(_ liked: [Song]) async -> [Row] {
        let have = Set(liked.map(\.videoId))
        let names = artists(liked)
        return await withTaskGroup(of: (Int, Row).self) { group in
            for (i, name) in names.enumerated() {
                group.addTask {
                    let found = (try? await MusicRepository.searchSongs(name)) ?? []
                    let songs = found.compactMap { r -> Song? in
                        switch r {
                        case let .track(s), let .topTrack(s): return s
                        case .browse: return nil
                        }
                    }.filter { !have.contains($0.videoId) && ($0.artist.localizedCaseInsensitiveContains(name) || $0.title.localizedCaseInsensitiveContains(name)) }
                    return (i, Row(artist: name, songs: songs))
                }
            }
            var out: [(Int, Row)] = []
            for await row in group where !row.1.songs.isEmpty { out.append(row) }
            return out.sorted { $0.0 < $1.0 }.map(\.1)
        }
    }
}
