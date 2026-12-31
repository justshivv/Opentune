import Foundation
#if canImport(FoundationNetworking)
import FoundationNetworking
#endif

/**
 * A small InnerTube (youtubei) client, the same calls the Android app makes:
 * pages and search as the music.youtube.com web client, streams from the
 * device clients that answer with plain URLs (no player JavaScript, no
 * signature to solve).
 */
public actor Innertube {
    public static let shared = Innertube()

    public struct PlayerClient: Sendable {
        let name: String
        let version: String
        let id: String
        let userAgent: String
        var osName: String?
        var osVersion: String?
        var deviceMake: String?
        var deviceModel: String?
        var androidSdkVersion: Int?

        /** iPhone YouTube: answered without a login, a token or a signature, and it serves AAC. */
        static let ios = PlayerClient(
            name: "IOS", version: "21.26.4", id: "5",
            userAgent: "com.google.ios.youtube/21.26.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            osName: "iPhone", osVersion: "18.3.2.22D82", deviceMake: "Apple", deviceModel: "iPhone16,2"
        )
        static let iosRecent = PlayerClient(
            name: "IOS", version: "21.29.1", id: "5",
            userAgent: "com.google.ios.youtube/21.29.1 (iPhone16,2; U; CPU iOS 18_5 like Mac OS X;)",
            osName: "iPhone", osVersion: "18.5.22F70", deviceMake: "Apple", deviceModel: "iPhone16,2"
        )
        /** The Quest's YouTube app: unciphered too. Must stay at 1.65.x or older (newer ones are SABR-only). */
        static let androidVR = PlayerClient(
            name: "ANDROID_VR", version: "1.65.10", id: "28",
            userAgent: "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            osName: "Android", osVersion: "12L", deviceMake: "Oculus", deviceModel: "Quest 3", androidSdkVersion: 32
        )
        /** An older build of the same app, refused on a different schedule. */
        static let androidVRLegacy = PlayerClient(
            name: "ANDROID_VR", version: "1.43.32", id: "28",
            userAgent: "com.google.android.apps.youtube.vr.oculus/1.43.32 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1; Cronet/107.0.5284.2)",
            osName: "Android", osVersion: "12", deviceMake: "Oculus", deviceModel: "Quest 3", androidSdkVersion: 32
        )
    }

    /** A stream ready for AVPlayer: where it is and the headers its fetch must repeat. */
    public struct Stream: Sendable {
        public let url: URL
        public let headers: [String: String]
        public let isHLS: Bool
        public let mimeType: String?
        public let bitrate: Int?
        /** YouTube's loudness measure, for normalisation. */
        public let loudnessDb: Double?
        public let durationMs: Int64?
        /** The file's size in bytes, where YouTube says; downloads fetch it in pieces. */
        public var contentLength: Int64? = nil
        /** Which client and kind of stream this is ("IOS hls", "ANDROID_VR 1.65.10 file"), so a retry can skip it. */
        public var source: String = ""
        /** The User-Agent the stream's fetches must send. */
        public var userAgent: String? { headers["User-Agent"] }
    }

    public enum Failure: Error, CustomStringConvertible, Sendable {
        case unplayable(String)
        case badResponse(Int)
        case noStream
        /** Every stream offered was refused when fetched (YouTube answered 403 and the like). */
        case refused(Int)

        public var description: String {
            switch self {
            case let .unplayable(r): return r
            case let .badResponse(code): return "YouTube answered \(code)"
            case .noStream: return "No stream this phone can play"
            case let .refused(code): return "YouTube refused the song's audio (\(code)). Try again in a while, or on another network."
            }
        }
    }

    static let webRemixVersion = "1.20260707.12.00"
    static let webUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
    static let musicBase = "https://music.youtube.com/youtubei/v1"
    static let youtubeBase = "https://www.youtube.com/youtubei/v1"

    private let session: URLSession
    private var visitorData: String?
    private var solver: WebClientSolver?
    private var solverRestsUntil = Date.distantPast
    /** When the visitor id was last thrown away for being called a bot (see [stream]). */
    private var visitorMintedAt = Date.distantPast
    public var language = "en"
    public var region = "US"

    public init(session: URLSession = .shared) {
        self.session = session
    }

    public var sessionVisitorData: String? { visitorData }

    public func setSolver(_ solver: WebClientSolver?) {
        self.solver = solver
    }

    public func ensureVisitorData() async throws -> String {
        if let visitorData { return visitorData }
        _ = try await postMusic("browse", ["browseId": "FEmusic_home"])
        guard let visitorData else { throw Failure.badResponse(0) }
        return visitorData
    }

    /// Only a language and country YouTube Music takes; any other is answered 400 on every request.
    public func setLocale(language: String, region: String) {
        self.language = SupportedLocales.language(language)
        self.region = SupportedLocales.region(region)
    }

    // MARK: Pages

    public func home() async throws -> JSON { try await postMusic("browse", ["browseId": "FEmusic_home"]) }

    public func browse(_ browseId: String, params: String? = nil) async throws -> JSON {
        var body: [String: Any] = ["browseId": browseId]
        if let params { body["params"] = params }
        return try await postMusic("browse", body)
    }

    public func continuation(_ token: String) async throws -> JSON {
        try await postMusic("browse", ["continuation": token], query: ["ctoken": token, "continuation": token, "type": "next"])
    }

    public func search(_ query: String, params: String? = nil) async throws -> JSON {
        var body: [String: Any] = ["query": query]
        if let params { body["params"] = params }
        return try await postMusic("search", body)
    }

    public func searchSuggestions(_ input: String) async throws -> JSON {
        try await postMusic("music/get_search_suggestions", ["input": input])
    }

    /** The radio mix YouTube Music would play after [videoId]. */
    public func next(_ videoId: String) async throws -> JSON {
        try await postMusic("next", ["videoId": videoId, "playlistId": "RDAMVM\(videoId)", "isAudioOnly": true])
    }

    // MARK: Streams

    /**
     * A stream for [videoId], walking the device clients until one gives a
     * stream that actually serves, skipping any [source] in [skipping] (a
     * stream the player already failed on).
     *
     * Each stream is fetched before AVPlayer gets it. A URL YouTube mints can
     * still be refused: without a proof-of-origin token some serve their first
     * megabyte and then answer 403, and AVPlayer reports that only as "unknown
     * error" with the song stuck at 0:00. So a file is asked for a piece from
     * its middle, and HLS for its audio playlist and a segment from its middle,
     * and only a stream that answers is played.
     *
     * AVPlayer can't play WebM/Opus, so files are AAC (`audio/mp4`). HLS plays
     * its audio group alone (see [HLS]). [filesOnly] is for downloads, which
     * save a single file.
     *
     * With a solver (see [WebClientSolver]), the WEB_REMIX client goes first:
     * its URLs carry a proof-of-origin token, so on networks YouTube is wary of
     * they play past the first megabyte where the device clients' don't.
     */
    public func stream(_ videoId: String, skipping: Set<String> = [], filesOnly: Bool = false) async throws -> Stream {
        do {
            return try await walk(videoId, skipping: skipping, filesOnly: filesOnly)
        } catch let error where Self.looksLikeBotCheck(error) && Date().timeIntervalSince(visitorMintedAt) > 60 {
            // A visitor id can be burned while everything else is fine. From then on every
            // client is called a bot, or its audio refused, until the app is restarted and
            // asks for a new one. So: a fresh id, a fresh web player, and one more walk.
            visitorMintedAt = Date()
            visitorData = nil
            if let solver { await solver.reset() }
            solverRestsUntil = .distantPast
            return try await walk(videoId, skipping: skipping, filesOnly: filesOnly)
        }
    }

    /** Whether [error] is YouTube distrusting the request rather than the song being unplayable. */
    static func looksLikeBotCheck(_ error: Error) -> Bool {
        switch error {
        case Failure.refused:
            return true
        case let Failure.unplayable(reason):
            let r = reason.lowercased()
            if r.contains("your age") || r.contains("inappropriate") { return false }
            return r.contains("bot") || r.contains("unusual traffic") || r.contains("sign in") || r.contains("login_required")
        default:
            return false
        }
    }

    private func walk(_ videoId: String, skipping: Set<String>, filesOnly: Bool) async throws -> Stream {
        // The reason shown if nothing plays: a refusal of the audio itself says most, then the first
        // client's own reason (later clients' "not a bot" checks say less), then "no stream".
        var lastError: Error = Failure.noStream
        func keep(_ error: Error) {
            switch (lastError, error) {
            case (Failure.refused, _): return
            case (_, Failure.refused): lastError = error
            case (Failure.noStream, _): lastError = error
            default: return
            }
        }
        if let solver, Date() >= solverRestsUntil, !skipping.contains(Self.webRemixSource) {
            do {
                return try await verified(webRemixStream(videoId, solver: solver))
            } catch Failure.unplayable(let reason) {
                // About this video, not the solver.
                keep(Failure.unplayable(reason))
            } catch {
                keep(error)
                // A refused URL may mean a stale player or token: start afresh next time.
                if case Failure.refused = error { await solver.reset() }
                solverRestsUntil = Date().addingTimeInterval(120)
            }
        }
        for client in [PlayerClient.ios, .androidVR, .androidVRLegacy, .iosRecent] {
            do {
                let response = try await postPlayer(videoId, client)
                let status = response.o("playabilityStatus").s("status")
                if let status, status != "OK" {
                    throw Failure.unplayable(response.o("playabilityStatus").s("reason") ?? status)
                }
                for candidate in Self.candidates(response, client: client) where !skipping.contains(candidate.source) && !(filesOnly && candidate.isHLS) {
                    do {
                        return try await verified(candidate)
                    } catch {
                        keep(error)
                    }
                }
            } catch {
                keep(error)
            }
        }
        throw lastError
    }

    static let webRemixSource = "WEB_REMIX pot"
    static let webRemixPlayerUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:140.0) Gecko/20100101 Firefox/140.0"

    /**
     * WEB_REMIX's stream, as the Android app's InnerTubeX makes it: the player request carries
     * the player's signature timestamp; the chosen format's signature and `n` are unscrambled
     * by the player itself, and the URL gets the video-bound token as `pot` and a playback nonce.
     */
    func webRemixStream(_ videoId: String, solver: WebClientSolver) async throws -> Stream {
        let visitor = try await ensureVisitorData()
        let sts = try await solver.signatureTimestamp()
        let origin = "https://music.youtube.com"
        let ua = Self.webRemixPlayerUserAgent
        let client: [String: Any] = ["clientName": "WEB_REMIX", "clientVersion": Self.webRemixVersion, "hl": language, "gl": region, "visitorData": visitor]
        let body: [String: Any] = [
            "context": ["client": client],
            "videoId": videoId,
            "playbackContext": ["contentPlaybackContext": ["signatureTimestamp": sts]],
            "contentCheckOk": true,
            "racyCheckOk": true,
        ]
        let headers = [
            "User-Agent": ua, "Origin": origin, "X-Origin": origin, "Referer": origin + "/",
            "X-YouTube-Client-Name": "67", "X-YouTube-Client-Version": Self.webRemixVersion,
            "X-Goog-Visitor-Id": visitor, "X-Goog-Api-Format-Version": "1",
        ]
        let response = try await post("\(Self.musicBase)/player", body: body, headers: headers, query: [:], timeout: 10)
        let status = response.o("playabilityStatus").s("status")
        if let status, status != "OK" {
            throw Failure.unplayable(response.o("playabilityStatus").s("reason") ?? status)
        }
        let audio = (response.o("streamingData").a("adaptiveFormats") ?? []).filter { (Optional($0).s("mimeType") ?? "").hasPrefix("audio/mp4") }
        guard let best = audio.max(by: { ($0["bitrate"]?.doubleValue ?? 0) < ($1["bitrate"]?.doubleValue ?? 0) }) else { throw Failure.noStream }

        var base: String
        if let plain = Optional(best).s("url") {
            base = plain
        } else if let cipher = Optional(best).s("signatureCipher").flatMap(StreamCipherData.signatureCipher) {
            let sig = try await solver.signature(cipher.s)
            guard let signed = StreamCipherData.url(cipher.url, setting: [(cipher.sp, sig)]) else { throw Failure.noStream }
            base = signed.absoluteString
        } else {
            throw Failure.noStream
        }
        var params: [(String, String)] = []
        if let n = StreamCipherData.nValue(in: base) { params.append(("n", try await solver.n(n))) }
        params.append(("pot", try await solver.videoToken(videoId: videoId, visitorData: visitor)))
        params.append(("cpn", StreamCipherData.playbackNonce()))
        guard let url = StreamCipherData.url(base, setting: params) else { throw Failure.noStream }
        let mediaHeaders = ["User-Agent": ua, "Accept": "*/*", "Origin": origin, "Referer": origin + "/"]
        let length = Optional(best).s("contentLength").flatMap { Int64($0) }

        return Stream(
            url: url,
            headers: mediaHeaders,
            isHLS: false, mimeType: Optional(best).s("mimeType"),
            bitrate: best["bitrate"]?.doubleValue.map { Int($0) },
            loudnessDb: response.o("playerConfig").o("audioConfig")?["loudnessDb"]?.doubleValue,
            durationMs: response.o("videoDetails").s("lengthSeconds").flatMap { Int64($0) }.map { $0 * 1000 },
            contentLength: length,
            source: Self.webRemixSource
        )
    }

    /** The streams a player response offers, best first: the best AAC file with a plain URL, then the HLS manifest. */
    static func candidates(_ response: JSON, client: PlayerClient) -> [Stream] {
        let data = response.o("streamingData")
        let loudness = response.o("playerConfig").o("audioConfig")?["loudnessDb"]?.doubleValue
        let durationMs = response.o("videoDetails").s("lengthSeconds").flatMap { Int64($0) }.map { $0 * 1000 }
        let headers = ["User-Agent": client.userAgent]
        let label = client.name == "IOS" ? client.name : "\(client.name) \(client.version)"
        var found: [Stream] = []
        let audio = (data.a("adaptiveFormats") ?? []).filter { f in
            let mime = Optional(f).s("mimeType") ?? ""
            return mime.hasPrefix("audio/mp4") && Optional(f).s("url") != nil
        }
        if let best = audio.max(by: { ($0["bitrate"]?.doubleValue ?? 0) < ($1["bitrate"]?.doubleValue ?? 0) }),
           let s = Optional(best).s("url"), let url = URL(string: s) {
            found.append(Stream(url: url, headers: headers, isHLS: false, mimeType: Optional(best).s("mimeType"),
                                bitrate: best["bitrate"]?.doubleValue.map { Int($0) }, loudnessDb: loudness, durationMs: durationMs,
                                contentLength: Optional(best).s("contentLength").flatMap { Int64($0) }, source: "\(label) file"))
        }
        if let hls = data.s("hlsManifestUrl"), let url = URL(string: hls) {
            found.append(Stream(url: url, headers: headers, isHLS: true, mimeType: "application/x-mpegURL", bitrate: nil,
                                loudnessDb: loudness, durationMs: durationMs, source: "\(label) hls"))
        }
        return found
    }

    /** Kept for the downloader and older callers: the first stream a response offers, unchecked. */
    static func pickStream(_ response: JSON, client: PlayerClient) -> Stream? { candidates(response, client: client).first }

    /** [stream] once a fetch of it is answered; for HLS, its audio group's playlist in place of the master. */
    private func verified(_ stream: Stream) async throws -> Stream {
        let ua = stream.userAgent ?? Self.webUserAgent
        if !stream.isHLS {
            // A kilobyte from the middle: a stream cut off after its opening megabyte fails here, not in AVPlayer.
            let middle = (stream.contentLength ?? 0) / 2
            let (code, _) = try await fetch(stream.url, userAgent: ua, range: middle...(middle + 1023))
            guard code == 206 || code == 200 else { throw Failure.refused(code) }
            return stream
        }
        let (masterCode, masterData) = try await fetch(stream.url, userAgent: ua)
        guard masterCode == 200, let master = masterData.flatMap({ String(data: $0, encoding: .utf8) }) else { throw Failure.refused(masterCode) }
        // A media playlist already (no audio groups): play it as it is.
        let audio = HLS.bestAudio(master: master, base: stream.url)
        let playlistURL = audio?.url ?? stream.url
        let media: String
        if let audio {
            let (code, data) = try await fetch(audio.url, userAgent: ua)
            guard code == 200, let text = data.flatMap({ String(data: $0, encoding: .utf8) }) else { throw Failure.refused(code) }
            media = text
        } else {
            media = master
        }
        let segments = HLS.segments(media: media, base: playlistURL)
        guard !segments.isEmpty else { throw Failure.noStream }
        // A segment from the middle, whole (they're tens of kilobytes): one cut off after the opening fails here.
        let (segmentCode, _) = try await fetch(segments[segments.count / 2], userAgent: ua)
        guard segmentCode == 200 || segmentCode == 206 else { throw Failure.refused(segmentCode) }
        return Stream(url: playlistURL, headers: stream.headers, isHLS: true, mimeType: stream.mimeType, bitrate: stream.bitrate,
                      loudnessDb: stream.loudnessDb, durationMs: stream.durationMs, contentLength: nil, source: stream.source)
    }

    /** A GET with this session (so it leaves from the same address the stream was minted for), and its status. */
    private func fetch(_ url: URL, userAgent: String, range: ClosedRange<Int64>? = nil) async throws -> (Int, Data?) {
        var target = url
        var request: URLRequest
        if let range, var components = URLComponents(url: url, resolvingAgainstBaseURL: false),
           components.queryItems?.contains(where: { $0.name == "itag" }) == true {
            // A file URL takes its range in the query, so a server that ignored a Range header couldn't send the whole song.
            components.queryItems = (components.queryItems ?? []).filter { $0.name != "range" } + [URLQueryItem(name: "range", value: "\(range.lowerBound)-\(range.upperBound)")]
            target = components.url ?? url
            request = URLRequest(url: target, timeoutInterval: 8)
        } else {
            request = URLRequest(url: target, timeoutInterval: 8)
            if let range { request.setValue("bytes=\(range.lowerBound)-\(range.upperBound)", forHTTPHeaderField: "Range") }
        }
        request.setValue(userAgent, forHTTPHeaderField: "User-Agent")
        let (data, response) = try await session.data(for: request)
        return ((response as? HTTPURLResponse)?.statusCode ?? 0, data)
    }

    // MARK: Requests

    private func postMusic(_ endpoint: String, _ extras: [String: Any], query: [String: String] = [:]) async throws -> JSON {
        var client: [String: Any] = ["clientName": "WEB_REMIX", "clientVersion": Self.webRemixVersion, "hl": language, "gl": region]
        if let visitorData { client["visitorData"] = visitorData }
        var body = extras
        body["context"] = ["client": client, "user": ["lockedSafetyMode": false]]
        var headers = [
            "Origin": "https://music.youtube.com",
            "Referer": "https://music.youtube.com/",
            "X-Origin": "https://music.youtube.com",
            "User-Agent": Self.webUserAgent,
            "X-YouTube-Client-Name": "67",
            "X-YouTube-Client-Version": Self.webRemixVersion,
        ]
        if let visitorData { headers["X-Goog-Visitor-Id"] = visitorData }
        let json = try await post("\(Self.musicBase)/\(endpoint)", body: body, headers: headers, query: query)
        if visitorData == nil { visitorData = json.o("responseContext").s("visitorData") }
        return json
    }

    private func postPlayer(_ videoId: String, _ c: PlayerClient) async throws -> JSON {
        var client: [String: Any] = ["clientName": c.name, "clientVersion": c.version, "hl": language, "gl": region]
        if let v = c.osName { client["osName"] = v }
        if let v = c.osVersion { client["osVersion"] = v }
        if let v = c.deviceMake { client["deviceMake"] = v }
        if let v = c.deviceModel { client["deviceModel"] = v }
        if let v = c.androidSdkVersion { client["androidSdkVersion"] = v }
        if let visitorData { client["visitorData"] = visitorData }
        let body: [String: Any] = ["context": ["client": client], "videoId": videoId, "contentCheckOk": true, "racyCheckOk": true]
        var headers = ["User-Agent": c.userAgent, "X-YouTube-Client-Name": c.id, "X-YouTube-Client-Version": c.version]
        if let visitorData { headers["X-Goog-Visitor-Id"] = visitorData }
        return try await post("\(Self.youtubeBase)/player", body: body, headers: headers, query: [:], timeout: 8)
    }

    private func post(_ url: String, body: [String: Any], headers: [String: String], query: [String: String], timeout: TimeInterval = 15) async throws -> JSON {
        var components = URLComponents(string: url)!
        components.queryItems = [URLQueryItem(name: "prettyPrint", value: "false")] + query.map { URLQueryItem(name: $0.key, value: $0.value) }
        var request = URLRequest(url: components.url!, timeoutInterval: timeout)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("\(language)-\(region),\(language);q=0.9", forHTTPHeaderField: "Accept-Language")
        headers.forEach { request.setValue($0.value, forHTTPHeaderField: $0.key) }
        request.httpBody = try JSONSerialization.data(withJSONObject: body)
        // A busy moment (429/5xx) usually passes; a short wait and two more tries.
        var attempt = 0
        while true {
            let (data, response) = try await session.data(for: request)
            let code = (response as? HTTPURLResponse)?.statusCode ?? 0
            if (code == 429 || code >= 500), attempt < 2 {
                attempt += 1
                try await Task.sleep(nanoseconds: UInt64(attempt) * 700_000_000)
                continue
            }
            guard (200..<300).contains(code) else { throw Failure.badResponse(code) }
            guard let json = JSON.parse(data) else { throw Failure.badResponse(code) }
            return json
        }
    }
}

/** The calls the screens make, already parsed. */
public enum MusicRepository {
    public static func home() async throws -> (shelves: [HomeShelf], continuation: String?) {
        let json = try await Innertube.shared.home()
        return (InnertubeParser.parseHome(json), InnertubeParser.sectionListContinuation(json))
    }

    public static func moreHome(_ token: String) async throws -> (shelves: [HomeShelf], continuation: String?) {
        let json = try await Innertube.shared.continuation(token)
        return (InnertubeParser.parseHomeContinuation(json), InnertubeParser.sectionListContinuation(json))
    }

    public static func search(_ query: String) async throws -> [SearchResult] {
        // The mixed page alone often misses the song. The other two only add: one that fails loses nothing.
        async let page = Innertube.shared.search(query)
        async let songs = try? Innertube.shared.search(query, params: "EgWKAQIIAWoKEAkQChAFEAMQBA==")
        async let suggested = try? Innertube.shared.searchSuggestions(query)
        let mixed = try await page
        let more = await songs.map { InnertubeParser.parseSearch($0).compactMap(InnertubeParser.songOf) } ?? []
        let guesses = await suggested.map { InnertubeParser.parseSuggestedSongs($0) } ?? []
        return InnertubeParser.mixedSearch(query, page: mixed, suggested: guesses, songs: more)
    }

    /**
     * Search limited to catalogue songs (YouTube Music's Songs filter). Where YouTube Music
     * offers no song catalogue (signed out in some places, issue #141) a Songs search says
     * "No results" while the videos are there; then the same search's videos, which play
     * just the same.
     */
    public static func searchSongs(_ query: String) async throws -> [SearchResult] {
        let songs = InnertubeParser.parseSearch(try await Innertube.shared.search(query, params: "EgWKAQIIAWoKEAkQChAFEAMQBA=="))
        guard songs.isEmpty, !query.trimmingCharacters(in: .whitespaces).isEmpty else { return songs }
        return InnertubeParser.parseSearch(try await Innertube.shared.search(query, params: "EgWKAQIQAWoKEAkQChAFEAMQBA=="), keepVideos: true)
    }

    public static func suggestions(_ input: String) async throws -> [String] {
        InnertubeParser.parseSearchSuggestions(try await Innertube.shared.searchSuggestions(input))
    }

    public static func collection(_ browseId: String) async throws -> CollectionPage {
        InnertubeParser.parseCollection(try await Innertube.shared.browse(browseId))
    }

    public static func artist(_ browseId: String) async throws -> ArtistPage {
        InnertubeParser.parseArtist(try await Innertube.shared.browse(browseId))
    }

    /** More songs like [song], for the queue once it runs out. */
    public static func radio(after song: Song) async throws -> [Song] {
        let queue = InnertubeParser.parseWatchQueue(try await Innertube.shared.next(song.videoId))
        // Catalogue tracks after a catalogue track; a mix of only uploads is still better than silence.
        let music = queue.filter { !$0.isVideo || song.isVideo }
        return music.isEmpty ? queue : music
    }
}
