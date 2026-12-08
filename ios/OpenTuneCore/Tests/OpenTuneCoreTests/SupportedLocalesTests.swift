import XCTest
@testable import OpenTuneCore

/// Only a country and language YouTube Music takes are sent: any other is answered 400 on every request.
final class SupportedLocalesTests: XCTestCase {
    func testServedCountriesAndLanguagesAreKept() {
        XCTAssertEqual(SupportedLocales.region("mx"), "MX")
        XCTAssertEqual(SupportedLocales.language("es"), "es")
    }

    func testOthersBecomeTheNearestServedOne() {
        XCTAssertEqual(SupportedLocales.region("CU"), "US")
        XCTAssertEqual(SupportedLocales.region("RE"), "FR")
        XCTAssertEqual(SupportedLocales.language("ast"), "en")
    }

    func testEveryParentIsServed() {
        for code in SupportedLocales.parent.values { XCTAssertTrue(SupportedLocales.regions.contains(code), code) }
    }
}
