import XCTest
@testable import OpenTuneCore

final class LikedPicksTests: XCTestCase {
    func testCountsCreditsAndFeatures() {
        let liked = [Song(videoId: "a", title: "a (feat. Kid Cudi)", artist: "Travis Scott"),
                     Song(videoId: "b", title: "b", artist: "Travis Scott & Kid Cudi"),
                     Song(videoId: "c", title: "c", artist: "Joji, Travis Scott")]
        XCTAssertEqual(LikedPicks.artists(liked), ["Travis Scott", "Kid Cudi", "Joji"])
    }
}
