import XCTest
@testable import OpenTuneCore

final class LibrarySyncTests: XCTestCase {
    private func store() -> LibraryStore {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        addTeardownBlock { try? FileManager.default.removeItem(at: dir) }
        return LibraryStore(directory: dir)
    }

    private func song(_ n: Int) -> Song { Song(videoId: String(format: "song%07d", n), title: "t\(n)", artist: "a") }

    private func exchange(_ a: LibraryStore, _ b: LibraryStore) {
        a.syncAnswer(b.syncIndex()).forEach(b.syncMerge)
        b.syncAnswer(a.syncIndex()).forEach(a.syncMerge)
    }

    /** The same hashes as the Kotlin side, or the devices would resend everything forever. */
    func testHashMatchesTheMac() {
        XCTAssertEqual(LibrarySync.hash(["mix <3", "Artists", "abcdefghijk", "song0000001"]), "6f082deee91de40e")
        XCTAssertEqual(LibrarySync.bucket("abcdefghijk"), "18")
    }

    func testRemovalsReachTheOtherDeviceAndAReAddComesBack() {
        let a = store(), b = store()
        let list = a.createPlaylist("mix"), doomed = a.createPlaylist("old")
        a.addAllToPlaylist(list, [song(1), song(2)])
        a.toggleLike(song(3))
        exchange(a, b)
        a.removeFromPlaylist(list, videoId: song(1).videoId)
        a.toggleLike(song(3))
        b.deletePlaylist(doomed)
        exchange(a, b)
        exchange(a, b)
        for s in [a, b] {
            XCTAssertEqual(s.playlists.map(\.name), ["mix"])
            XCTAssertEqual(s.playlists.first?.songs.map(\.videoId), [song(2).videoId])
            XCTAssertEqual(s.liked, [])
        }
        Thread.sleep(forTimeInterval: 0.01)
        b.toggleLike(song(3))
        b.addToPlaylist(list, song(1))
        exchange(a, b)
        exchange(a, b)
        XCTAssertEqual(a.liked.count, 1)
        XCTAssertEqual(a.playlists.first?.songs.count, 2)
        XCTAssertEqual(a.syncAnswer(b.syncIndex()), [])
    }

    func testTwoLibrariesEndUpTheSameAndNothingIsLost() {
        let a = store(), b = store()
        let onA = a.createPlaylist("mix <3"), onB = b.createPlaylist("Mix <3 ")
        a.addAllToPlaylist(onA, (0..<100).map(song))
        b.addToPlaylist(onB, song(200))
        a.movePlaylist(onA, toFolder: "Artists")
        b.createPlaylist("only on b")
        a.toggleLike(song(1))
        b.toggleLike(song(2))
        exchange(a, b)
        exchange(a, b)
        for s in [a, b] {
            XCTAssertEqual(s.playlists.count, 2)
            let p = s.playlists.first { $0.folder == "Artists" }
            XCTAssertEqual(p?.songs.count, 101)
            XCTAssertEqual(s.liked.count, 2)
        }
        XCTAssertEqual(a.syncAnswer(b.syncIndex()), [])
        XCTAssertEqual(b.syncAnswer(a.syncIndex()), [])
        XCTAssertEqual(Set(a.playlists.map(\.id)), Set(b.playlists.map(\.id)))
    }
}
