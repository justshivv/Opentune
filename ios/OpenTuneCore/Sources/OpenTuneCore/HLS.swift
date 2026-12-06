import Foundation

/**
 * Just enough of HLS to play YouTube's manifests as audio.
 *
 * The iOS client's master playlist lists a dozen video variants, each pointing
 * at one of two audio groups. Handing AVPlayer the audio group's own playlist
 * plays the song with no video at all: less data, and no video variant (VP9
 * among them) for the player to choke on.
 */
public enum HLS {
    /** One audio group a master playlist offers. */
    public struct Audio: Equatable, Sendable {
        public let groupId: String
        public let url: URL
        /** The group's audio codec, read off the variants that use it ("mp4a.40.2" is AAC-LC, "mp4a.40.5" HE-AAC). */
        public let codec: String?
    }

    /** Every audio group in [master], in the order listed. */
    public static func audioGroups(master: String, base: URL) -> [Audio] {
        var codecOf: [String: String] = [:]
        for line in master.split(whereSeparator: \.isNewline) where line.hasPrefix("#EXT-X-STREAM-INF:") {
            let attrs = attributes(String(line.dropFirst("#EXT-X-STREAM-INF:".count)))
            guard let group = attrs["AUDIO"], codecOf[group] == nil else { continue }
            codecOf[group] = attrs["CODECS"]?.split(separator: ",").map { $0.trimmingCharacters(in: .whitespaces) }.first { $0.hasPrefix("mp4a") }
        }
        return master.split(whereSeparator: \.isNewline).compactMap { line -> Audio? in
            guard line.hasPrefix("#EXT-X-MEDIA:") else { return nil }
            let attrs = attributes(String(line.dropFirst("#EXT-X-MEDIA:".count)))
            guard attrs["TYPE"] == "AUDIO", let group = attrs["GROUP-ID"], let uri = attrs["URI"],
                  let url = URL(string: uri, relativeTo: base)?.absoluteURL else { return nil }
            return Audio(groupId: group, url: url, codec: codecOf[group])
        }
    }

    /** The audio group to play: AAC-LC, the better-sounding one, else whichever is listed first. */
    public static func bestAudio(master: String, base: URL) -> Audio? {
        let groups = audioGroups(master: master, base: base)
        return groups.first { $0.codec == "mp4a.40.2" } ?? groups.first
    }

    /** The media segments a media playlist lists, in order. */
    public static func segments(media: String, base: URL) -> [URL] {
        media.split(whereSeparator: \.isNewline)
            .map { $0.trimmingCharacters(in: .whitespaces) }
            .filter { !$0.isEmpty && !$0.hasPrefix("#") }
            .compactMap { URL(string: $0, relativeTo: base)?.absoluteURL }
    }

    /** An attribute list (`KEY=value,KEY="quoted, value"`) as a dictionary. */
    static func attributes(_ text: String) -> [String: String] {
        var result: [String: String] = [:]
        var key = "", value = "", inKey = true, quoted = false
        func commit() {
            let k = key.trimmingCharacters(in: .whitespaces)
            if !k.isEmpty { result[k] = value }
            key = ""; value = ""; inKey = true
        }
        for ch in text {
            if inKey {
                if ch == "=" { inKey = false } else if ch != "," { key.append(ch) }
            } else if ch == "\"" {
                quoted.toggle()
            } else if ch == ",", !quoted {
                commit()
            } else {
                value.append(ch)
            }
        }
        commit()
        return result
    }
}
