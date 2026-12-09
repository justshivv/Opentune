import XCTest
@testable import OpenTuneCore

@MainActor private final class FakePlayer: ConnectPlayer {
    var snapshot = ConnectSnapshot(track: ConnectTrack(id: "dQw4w9WgXcQ", title: "From iPhone / test"), isPrivate: false,
                                   playing: true, wants: true, pos: 42_000, queue: [], shuffle: false, repeatMode: "off")
    var loaded: (queue: [ConnectTrack], pos: Int64)?
    var paused = false
    func connectSnapshot() -> ConnectSnapshot { snapshot }
    func connectCommand(_ m: ConnectMessage) -> Bool {
        if m.action == "pause" { paused = true; snapshot.playing = false; snapshot.wants = false }
        return true
    }
    func connectLoad(_ queue: [ConnectTrack], index: Int, pos: Int64, playing: Bool) -> Bool {
        loaded = (queue, pos)
        snapshot.track = queue[index]
        snapshot.playing = playing
        snapshot.wants = playing
        return true
    }
}

final class ConnectTests: XCTestCase {
    func testPlaylistFolders() {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let store = LibraryStore(directory: dir)
        let id = store.createPlaylist("mix <3")
        store.movePlaylist(id, toFolder: " Artists ")
        XCTAssertNil(store.playlists.first?.modifiedAt, "a folder move is not a change")
        store.renamePlaylist(id, to: "mixtape")
        XCTAssertNotNil(store.playlists.first?.modifiedAt)
        XCTAssertEqual(LibraryStore(directory: dir).playlists.first?.folder, "Artists")
        store.movePlaylist(id, toFolder: nil)
        XCTAssertNil(LibraryStore(directory: dir).playlists.first?.folder)
    }

    /** web/app/src/connect/vectors.json, which the Android and web apps are checked against. */
    func testGroupMatchesTheOtherApps() throws {
        let secret = "AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE"
        let group = try XCTUnwrap(ConnectGroup(secret))
        XCTAssertEqual(group.tag, "8a70946b4b85c417d9d8de598995cf71")
        XCTAssertEqual(group.open("BwcHBwcHBwcHBwcHB2BINKpvS/fjROeStiRMXgyxY9suTPf5EiqmZr0="), "hello connect")
        XCTAssertEqual(group.open(try XCTUnwrap(group.seal("round trip"))), "round trip")
        XCTAssertEqual(ConnectGroup("opentune://connect/#\(secret)")?.tag, group.tag)
        XCTAssertEqual(ConnectGroup("https://justshivv.github.io/Opentune/player/#/settings/devices?join=\(secret)")?.tag, group.tag)
        XCTAssertNil(ConnectGroup("https://example.com/?join=\(secret)"))
    }

    /** Against the web app's own session through a local relay; run by scripts/connect-interop.mjs. */
    @MainActor func testInteropWithWebSession() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let relay = env["CONNECT_RELAY"], let group = env["CONNECT_SECRET"].flatMap({ ConnectGroup($0) }) else {
            throw XCTSkip("Run scripts/connect-interop.mjs")
        }
        let player = FakePlayer()
        var devices: [ConnectDevice] = []
        var notices: [String] = []
        let session = try XCTUnwrap(ConnectSession(group: group, deviceId: "swiftphone01", name: "Test iPhone", player: player,
                                                   relays: [relay], changed: { devices = $0 }, notice: { notices.append($0) }))
        session.start()
        func wait(_ what: String, _ condition: () -> Bool) async throws {
            for _ in 0..<100 where !condition() { try await Task.sleep(nanoseconds: 100_000_000) }
            XCTAssertTrue(condition(), what)
        }
        try await wait("sees the web device") { devices.contains { $0.name == "Test Mac" } }
        let mac = try XCTUnwrap(devices.first { $0.name == "Test Mac" }).id
        session.move(to: mac)
        try await wait("pauses once the Mac takes the song") { player.paused }
        // The script now hands a song back.
        try await wait("takes a song from the Mac") { player.loaded != nil }
        XCTAssertEqual(player.loaded?.queue.first?.title, "From iPhone / test")
        XCTAssertEqual(notices, [])
        try await Task.sleep(nanoseconds: 1_000_000_000)
        session.stop()
    }
}
