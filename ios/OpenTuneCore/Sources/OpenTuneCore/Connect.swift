import CryptoKit
import Foundation
import libsecp256k1

/*
 * OpenTune Connect for iOS: the same group, messages and relays as
 * core/.../connect (Kotlin) and web/app/src/connect (TypeScript). See
 * docs/superpowers/specs/2026-11-17-opentune-connect-design.md.
 */

/** This person's devices: one 32-byte secret names the group and seals what it says. */
public struct ConnectGroup: Sendable {
    public let encoded: String
    public let tag: String
    private let key: SymmetricKey

    /** From a pairing link (app or web player) or the bare secret; nil for anything else. */
    public init?(_ text: String) {
        var raw = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if raw.hasPrefix("opentune://connect/#") {
            raw = String(raw.dropFirst("opentune://connect/#".count))
        } else if raw.contains("://") {
            guard raw.hasPrefix("https://justshivv.github.io/Opentune/player/"),
                  let found = raw.range(of: "[?&#](join|connect)=[A-Za-z0-9_-]{43}", options: .regularExpression) else { return nil }
            raw = String(raw[found].suffix(43))
        }
        guard raw.range(of: "^[A-Za-z0-9_-]{43}$", options: .regularExpression) != nil,
              let secret = Data(base64Encoded: raw.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/") + "="),
              secret.count == 32 else { return nil }
        func derive(_ info: String, _ length: Int) -> SymmetricKey {
            HKDF<CryptoKit.SHA256>.deriveKey(inputKeyMaterial: SymmetricKey(data: secret), info: Data(info.utf8), outputByteCount: length)
        }
        encoded = raw
        tag = derive("opentune/connect/tag", 16).withUnsafeBytes { hex($0) }
        key = derive("opentune/connect/key", 32)
    }

    public func seal(_ plain: String) -> String? {
        try? AES.GCM.seal(Data(plain.utf8), using: key, authenticating: Data(tag.utf8)).combined?.base64EncodedString()
    }

    public func open(_ sealed: String) -> String? {
        guard let data = Data(base64Encoded: sealed), let box = try? AES.GCM.SealedBox(combined: data),
              let plain = try? AES.GCM.open(box, using: key, authenticating: Data(tag.utf8)) else { return nil }
        return String(data: plain, encoding: .utf8)
    }
}

private func hex<S: Sequence>(_ bytes: S) -> String where S.Element == UInt8 {
    bytes.map { String(format: "%02x", $0) }.joined()
}

public struct ConnectTrack: Codable, Equatable, Sendable {
    public var id: String
    public var title: String
    public var artist: String?
    public var thumb: String?
    public var length: String?
    public var album: String?

    public init(id: String, title: String, artist: String? = nil, thumb: String? = nil, length: String? = nil, album: String? = nil) {
        self.id = id; self.title = title; self.artist = artist; self.thumb = thumb; self.length = length; self.album = album
    }
}

/** Every kind of message in one flat shape: `type` says which fields mean something. */
public struct ConnectMessage: Codable, Sendable {
    public var type: String
    public var from: String
    public var seq: Int64
    public var at: Int64
    public var name: String?
    public var form: String?
    public var active: Bool?
    public var track: ConnectTrack?
    public var `private`: Bool?
    public var playing: Bool?
    public var wants: Bool?
    public var since: Int64?
    public var pos: Int64?
    public var queue: [ConnectTrack]?
    public var volume: Double?
    public var shuffle: Bool?
    public var `repeat`: String?
    public var to: String?
    public var id: String?
    public var action: String?
    public var value: Double?
    public var tracks: [ConnectTrack]?
    public var mode: String?
    public var ok: Bool?
    public var reason: String?
    public var index: Int?
    public var c: Int64?
    public var h: Int64?
    public var reply: Bool?
    public var have: SyncIndex?
    public var part: SyncPart?
}

/** What this device is playing, in Connect's terms. */
public struct ConnectSnapshot: Equatable, Sendable {
    public var track: ConnectTrack?
    /** Playing something the others can't. */
    public var isPrivate: Bool
    public var playing: Bool
    /** Meant to play, stalled or not. */
    public var wants: Bool
    public var pos: Int64
    public var queue: [ConnectTrack]
    public var shuffle: Bool
    public var repeatMode: String

    public init(track: ConnectTrack?, isPrivate: Bool, playing: Bool, wants: Bool, pos: Int64, queue: [ConnectTrack], shuffle: Bool, repeatMode: String) {
        self.track = track; self.isPrivate = isPrivate; self.playing = playing; self.wants = wants
        self.pos = pos; self.queue = queue; self.shuffle = shuffle; self.repeatMode = repeatMode
    }
}

@MainActor public protocol ConnectPlayer: AnyObject {
    func connectSnapshot() -> ConnectSnapshot
    /** A button pressed on another device; false when this one can't do it. */
    func connectCommand(_ message: ConnectMessage) -> Bool
    /** Takes over [queue] from [index] at [pos] ms; false when none of it can play here. */
    func connectLoad(_ queue: [ConnectTrack], index: Int, pos: Int64, playing: Bool) -> Bool
}

public struct ConnectDevice: Identifiable, Equatable, Sendable {
    public let id: String
    public var name: String
    public var form: String
    public var track: ConnectTrack?
    /** Meant to be playing. */
    public var playing: Bool
    var lastSeen: Int64
    var pos: Int64 = 0
    var moving = false
    var said: Int64 = 0
    var since: Int64 = 0
    var queue: [ConnectTrack] = []

    func position(at now: Int64) -> Int64 { moving ? pos + max(0, now - said) : pos }
}

/** A throwaway BIP-340 key that signs this session's events, on libsecp256k1. */
final class SchnorrKey {
    private let context = secp256k1_context_create(1 /* SECP256K1_CONTEXT_NONE */)!
    private var pair = secp256k1_keypair()
    private(set) var publicHex = ""

    init?() {
        let secret = SymmetricKey(size: .bits256).withUnsafeBytes { Array($0) }
        var point = secp256k1_xonly_pubkey()
        var bytes = [UInt8](repeating: 0, count: 32)
        guard secp256k1_keypair_create(context, &pair, secret) == 1,
              secp256k1_keypair_xonly_pub(context, &point, nil, &pair) == 1,
              secp256k1_xonly_pubkey_serialize(context, &bytes, &point) == 1 else { return nil }
        publicHex = hex(bytes)
    }

    deinit { secp256k1_context_destroy(context) }

    /** [message] is the 32-byte event id itself, not hashed again. */
    func sign(_ message: [UInt8]) -> [UInt8]? {
        var signature = [UInt8](repeating: 0, count: 64)
        let random = SymmetricKey(size: .bits256).withUnsafeBytes { Array($0) }
        guard message.count == 32, secp256k1_schnorrsig_sign32(context, &signature, message, &pair, random) == 1 else { return nil }
        return signature
    }
}

/** One Nostr event (NIP-01). */
struct NostrEvent: Codable {
    var id: String
    var pubkey: String
    var created_at: Int64
    var kind: Int
    var tags: [[String]]
    var content: String
    var sig: String

    static func signed(key: SchnorrKey, kind: Int, tags: [[String]], content: String, createdAt: Int64) throws -> NostrEvent {
        let pubkey = key.publicHex
        // The id hashes this exact text; slashes (base64 has them) must stay unescaped.
        let encoder = JSONEncoder()
        encoder.outputFormatting = .withoutEscapingSlashes
        let tagText = String(decoding: try encoder.encode(tags), as: UTF8.self)
        let contentText = String(decoding: try encoder.encode(content), as: UTF8.self)
        let id = Array(CryptoKit.SHA256.hash(data: Data("[0,\"\(pubkey)\",\(createdAt),\(kind),\(tagText),\(contentText)]".utf8)))
        guard let signature = key.sign(id) else { throw CocoaError(.coderInvalidValue) }
        return NostrEvent(id: hex(id), pubkey: pubkey, created_at: createdAt, kind: kind, tags: tags, content: content, sig: hex(signature))
    }
}

/**
 * One device's part in its group: says it's here and what it plays, follows
 * the others, and passes commands and handovers between them. A smaller port
 * of ConnectSession.kt.
 * shortcut: no remote-control buttons, group moves or measured clock offsets
 * (devices are assumed to keep network time); add them if they're missed.
 */
@MainActor public final class ConnectSession {
    public nonisolated static let relays = [
        "wss://relay.primal.net", "wss://relay.snort.social", "wss://relay.damus.io", "wss://nos.lol",
        "wss://nostr.mom", "wss://relay.nostr.net", "wss://nostr-pub.wellorder.net", "wss://offchain.pub",
    ]
    static let kind = 21421

    private let group: ConnectGroup
    private let myId: String
    private let myName: String
    private weak var player: ConnectPlayer?
    private weak var library: ConnectLibrary?
    /** Library parts still to send, and to whom; a couple go each second, as relays turn bursts away. */
    private var outgoing: [(to: String, part: SyncPart)] = []
    private var offered: SyncIndex?
    private var offeredAt: Int64 = 0
    private var lastIndexCheck: Int64 = 0
    private let urls: [URL]
    private let changed: ([ConnectDevice]) -> Void
    private let notice: (String) -> Void
    private let key: SchnorrKey

    private var sockets: [URL: URLSessionWebSocketTask] = [:]
    private var open: Set<URL> = []
    private var devices: [String: ConnectDevice] = [:]
    private var seen: Set<String> = []
    private var lastControl: [String: Int64] = [:]
    private var lastState: [String: Int64] = [:]
    private var pending: [String: (to: String, done: (Bool) -> Void)] = [:]
    private var mine: ConnectSnapshot?
    private var mineAt: Int64 = 0
    private var seq: Int64 = 0
    private var lastPresence: Int64 = 0
    private var lastStateSent: Int64 = 0
    private var ticker: Task<Void, Never>?
    private var stopped = false

    public init?(group: ConnectGroup, deviceId: String, name: String, player: ConnectPlayer, relays: [String] = ConnectSession.relays, library: ConnectLibrary? = nil,
                 changed: @escaping ([ConnectDevice]) -> Void, notice: @escaping (String) -> Void = { _ in }) {
        guard let key = SchnorrKey() else { return nil }
        self.key = key
        self.group = group
        self.myId = deviceId
        self.myName = name
        self.player = player
        self.library = library
        self.urls = relays.compactMap(URL.init(string:))
        self.changed = changed
        self.notice = notice
    }

    private var now: Int64 { Int64(Date().timeIntervalSince1970 * 1000) }

    public func start() {
        // Numbered from the clock, so a restarted device still counts as newer.
        seq = now
        mine = player?.connectSnapshot()
        if mine?.track != nil { mineAt = now }
        urls.forEach { connect($0, backoff: 2) }
        ticker = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                self?.tick()
            }
        }
    }

    public func stop() {
        send(message("leave"))
        stopped = true
        ticker?.cancel()
        let closing = Array(sockets.values)
        sockets = [:]
        open = []
        Task {
            try? await Task.sleep(nanoseconds: 300_000_000)
            closing.forEach { $0.cancel(with: .normalClosure, reason: nil) }
        }
    }

    // MARK: What the person does

    /** This device's player changed: tell the others, and quiet whichever one was playing. */
    public func localChanged() {
        guard let snapshot = player?.connectSnapshot() else { return }
        let before = mine
        mine = snapshot
        let started = snapshot.wants && !(before?.wants ?? false)
        if started || (snapshot.wants && snapshot.track?.id != before?.track?.id) { mineAt = now }
        if started {
            for device in devices.values where device.playing {
                var pause = message("command", to: device.id)
                pause.action = "pause"
                send(pause)
            }
        }
        sayState()
    }

    /** Moves what plays here to [deviceId]; this device pauses once the other takes it. */
    public func move(to deviceId: String) {
        guard let s = player?.connectSnapshot(), let track = s.track else { return notice("Play a song first") }
        var transfer = message("transfer", to: deviceId)
        transfer.queue = Array(([track] + s.queue).prefix(100))
        transfer.index = 0
        transfer.pos = s.pos
        transfer.playing = s.wants
        let id = transfer.id!
        pending[id] = (deviceId, { [weak self] ok in
            guard let self else { return }
            if ok { var pause = ConnectMessage(type: "command", from: "", seq: 0, at: 0); pause.action = "pause"; _ = self.player?.connectCommand(pause) }
            else { self.notice("\(self.devices[deviceId]?.name ?? "That device") couldn't play it") }
        })
        send(transfer)
        Task { [weak self] in
            try? await Task.sleep(nanoseconds: 8_000_000_000)
            guard let self, self.pending.removeValue(forKey: id) != nil else { return }
            self.notice("\(self.devices[deviceId]?.name ?? "That device") isn't answering")
        }
    }

    /** Brings what [deviceId] plays to this device, and pauses it there. */
    public func playHere(from deviceId: String) {
        guard let d = devices[deviceId], let track = d.track else { return }
        guard player?.connectLoad([track] + d.queue, index: 0, pos: d.position(at: now), playing: d.playing) == true else { return notice("Can't play this here") }
        var pause = message("command", to: deviceId)
        pause.action = "pause"
        send(pause)
        mine = nil
        mineAt = now
        localChanged()
    }

    // MARK: In

    func handle(_ m: ConnectMessage) {
        guard !stopped, m.from != myId, seen.insert("\(m.from)/\(m.seq)").inserted else { return }
        if seen.count > 2000 { seen = [] }
        let now = self.now
        devices[m.from]?.lastSeen = now
        let mineToDo = m.to == myId
        switch m.type {
        case "presence":
            let known = devices[m.from] != nil
            var d = devices[m.from] ?? ConnectDevice(id: m.from, name: "", form: "", playing: false, lastSeen: now)
            d.name = m.name ?? d.name
            d.form = m.form ?? d.form
            devices[m.from] = d
            if !known { sayPresence(); sayState() }
        case "state":
            guard m.seq > lastState[m.from] ?? 0 else { return }
            lastState[m.from] = m.seq
            let known = devices[m.from] != nil
            var d = devices[m.from] ?? ConnectDevice(id: m.from, name: "Another device", form: "", playing: false, lastSeen: now)
            d.track = m.track
            d.playing = m.wants ?? m.playing ?? false
            d.moving = m.playing ?? false
            d.pos = m.pos ?? 0
            d.queue = m.queue ?? []
            d.said = now - transit(m, now)
            d.since = m.since ?? d.since
            devices[m.from] = d
            if !known { sayPresence() }
            // Two playing at once (a pause got lost): the one that took the music last keeps it.
            if d.playing, d.track != nil || m.private == true, d.since - mineAt >= 1_500, player?.connectSnapshot().wants == true {
                var pause = ConnectMessage(type: "command", from: m.from, seq: 0, at: now)
                pause.action = "pause"
                _ = player?.connectCommand(pause)
            }
        case "leave":
            devices[m.from] = nil
        case "command", "transfer":
            guard mineToDo, let id = m.id, m.seq > lastControl[m.from] ?? 0 else { return }
            lastControl[m.from] = m.seq
            var ok = false
            if m.type == "command" {
                ok = player?.connectCommand(m) ?? false
            } else {
                let playing = m.playing ?? true
                ok = player?.connectLoad(m.queue ?? [], index: m.index ?? 0, pos: (m.pos ?? 0) + (playing ? transit(m, now) : 0), playing: playing) ?? false
                if ok { mine = nil; mineAt = now }
            }
            var ack = message("ack", to: m.from)
            ack.id = id
            ack.ok = ok
            if !ok { ack.reason = "unplayable" }
            send(ack)
            Task { [weak self] in
                try? await Task.sleep(nanoseconds: 300_000_000)
                // A handover isn't this device starting by itself: nothing else to pause.
                self?.mine = self?.player?.connectSnapshot()
                self?.sayState()
            }
        case "ack":
            if mineToDo, let id = m.id, let waiting = pending.removeValue(forKey: id) { waiting.done(m.ok ?? true) }
        case "ping":
            if mineToDo, let c = m.c {
                var pong = message("pong", to: m.from)
                pong.c = c
                pong.h = now
                send(pong)
            }
        case "library":
            guard mineToDo, let library else { break }
            if let have = m.have {
                let parts = library.syncAnswer(have)
                if m.reply == true {
                    var back = message("library", to: m.from)
                    back.have = library.syncIndex()
                    send(back)
                }
                if !outgoing.contains(where: { $0.to == m.from }) { outgoing += parts.map { (m.from, $0) } }
            }
            if let part = m.part { library.syncMerge(part) }
        default:
            break
        }
        changed(devices.values.sorted { $0.name < $1.name })
    }

    private func transit(_ m: ConnectMessage, _ now: Int64) -> Int64 { min(max(now - m.at, 0), 5_000) }

    // MARK: Out

    private func message(_ type: String, to: String? = nil) -> ConnectMessage {
        seq += 1
        var m = ConnectMessage(type: type, from: myId, seq: seq, at: now)
        m.to = to
        if to != nil { m.id = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased().prefix(12)) }
        return m
    }

    private func sayPresence() {
        lastPresence = now
        var m = message("presence")
        m.name = myName
        m.form = "phone"
        send(m)
    }

    private func sayState() {
        guard let s = player?.connectSnapshot(), s.track != nil || s.isPrivate else { return }
        lastStateSent = now
        var m = message("state")
        m.track = s.track
        m.private = s.isPrivate
        m.playing = s.playing
        m.wants = s.wants
        m.pos = s.pos
        m.queue = Array(s.queue.prefix(100))
        m.volume = 1
        m.shuffle = s.shuffle
        m.repeat = s.repeatMode
        if mineAt > 0 { m.since = mineAt }
        send(m)
    }

    private func send(_ m: ConnectMessage) {
        guard !stopped else { return }
        var m = m
        var sealed: String?
        // A relay takes only so much: the queue is cut from the end until it fits.
        while true {
            guard let data = try? JSONEncoder().encode(m) else { return }
            sealed = group.seal(String(decoding: data, as: UTF8.self))
            guard (sealed?.count ?? 0) > 48_000, let queue = m.queue, !queue.isEmpty else { break }
            m.queue = Array(queue.prefix(queue.count * 3 / 4))
        }
        guard let sealed, let event = try? NostrEvent.signed(key: key, kind: Self.kind, tags: [["t", group.tag]], content: sealed, createdAt: now / 1000),
              let data = try? JSONEncoder().encode(event) else { return }
        let frame = "[\"EVENT\",\(String(decoding: data, as: UTF8.self))]"
        sockets.values.forEach { $0.send(.string(frame)) { _ in } }
    }

    private func tick() {
        let now = self.now
        let before = devices.count
        devices = devices.filter { now - $0.value.lastSeen <= 75_000 }
        if devices.count != before { changed(devices.values.sorted { $0.name < $1.name }) }
        if now - lastPresence >= 30_000 { sayPresence() }
        if mine?.playing == true, now - lastStateSent >= 5_000 { sayState() }
        syncTick(now)
    }

    /** The index goes out when the library changes, and each minute in case something was lost. */
    private func syncTick(_ now: Int64) {
        for next in outgoing.prefix(2) where devices[next.to] != nil {
            var m = message("library", to: next.to)
            m.part = next.part
            send(m)
        }
        outgoing.removeFirst(min(2, outgoing.count))
        guard let library, !devices.isEmpty, outgoing.isEmpty, now - lastIndexCheck >= 5_000 else { return }
        lastIndexCheck = now
        let index = library.syncIndex()
        guard index != offered || now - offeredAt >= 60_000 else { return }
        offered = index
        offeredAt = now
        for id in devices.keys {
            var m = message("library", to: id)
            m.reply = true
            m.have = index
            send(m)
        }
    }

    // MARK: Relays

    private func connect(_ url: URL, backoff: UInt64) {
        guard !stopped else { return }
        let socket = URLSession.shared.webSocketTask(with: url)
        sockets[url] = socket
        socket.resume()
        let since = now / 1000 - 10
        socket.send(.string("[\"REQ\",\"room\",{\"kinds\":[\(Self.kind)],\"#t\":[\"\(group.tag)\"],\"since\":\(since)}]")) { _ in }
        listen(url, socket, backoff: backoff)
    }

    private func listen(_ url: URL, _ socket: URLSessionWebSocketTask, backoff: UInt64) {
        Task { [weak self] in
            do {
                while true {
                    let received = try await socket.receive()
                    guard let self, self.sockets[url] === socket else { return }
                    // The first thing a relay says back means it's listening: say what was said to nobody.
                    if self.open.insert(url).inserted, self.open.count == 1 { self.sayPresence(); self.sayState() }
                    if case let .string(text) = received { self.read(text) }
                }
            } catch {
                guard let self, !self.stopped, self.sockets[url] === socket else { return }
                self.open.remove(url)
                try? await Task.sleep(nanoseconds: backoff * 1_000_000_000)
                self.connect(url, backoff: min(backoff * 2, 60))
            }
        }
    }

    private func read(_ text: String) {
        guard let parts = try? JSONSerialization.jsonObject(with: Data(text.utf8)) as? [Any], parts.count >= 3,
              parts[0] as? String == "EVENT", let event = parts[2] as? [String: Any], let content = event["content"] as? String,
              let plain = group.open(content), let m = try? JSONDecoder().decode(ConnectMessage.self, from: Data(plain.utf8)) else { return }
        handle(m)
    }
}
