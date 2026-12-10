import XCTest
@testable import OpenTuneCore

final class SongVersionTests: XCTestCase {
    private func match(_ title: String, _ artist: String) -> String? {
        let song = Song(videoId: "official001", title: "through the late night (feat. Kid Cudi)", artist: "Travis Scott")
        return PlaylistMatch.songVersion(of: Song(videoId: "video000001", title: title, artist: artist, isVideo: true), in: [song])
    }

    func testOnlyTheSameRecording() {
        XCTAssertEqual(match("Travis Scott - Through The Late Night (Official Video) ft Kid Cudi", "PMA2"), "official001")
        XCTAssertEqual(match("through the late night", "Travis Scott"), "official001")
        XCTAssertNil(match("through the late night (slowed + reverb)", "Travis Scott"))
        XCTAssertNil(match("Travis Scott - Through The Late Night (Official Live Video)", "Travis Scott"))
        XCTAssertNil(match("through the late night", "Someone Else"))
    }
}
