@testable import OpenTuneCore
import XCTest

final class BotCheckTests: XCTestCase {
    func testBotChecksAndRefusalsAskForAFreshVisitor() {
        XCTAssertTrue(Innertube.looksLikeBotCheck(Innertube.Failure.unplayable("Sign in to confirm you’re not a bot")))
        XCTAssertTrue(Innertube.looksLikeBotCheck(Innertube.Failure.unplayable("LOGIN_REQUIRED")))
        XCTAssertTrue(Innertube.looksLikeBotCheck(Innertube.Failure.refused(403)))
    }

    func testOtherFailuresDoNot() {
        XCTAssertFalse(Innertube.looksLikeBotCheck(Innertube.Failure.unplayable("Sign in to confirm your age")))
        XCTAssertFalse(Innertube.looksLikeBotCheck(Innertube.Failure.unplayable("This video is unavailable")))
        XCTAssertFalse(Innertube.looksLikeBotCheck(Innertube.Failure.noStream))
        XCTAssertFalse(Innertube.looksLikeBotCheck(Innertube.Failure.badResponse(500)))
    }
}
