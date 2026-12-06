import XCTest

/**
 * Screenshots of the main screens, for checking a design change without a
 * phone. CI runs this in the simulator and keeps the pictures as an artifact.
 * The app starts with `-uiTestDemo`: a real song in the player, paused, so
 * nothing is streamed.
 */
final class ScreenshotTests: XCTestCase {
    private var app: XCUIApplication!

    override func setUp() {
        continueAfterFailure = true
        app = XCUIApplication()
        app.launchArguments = ["-uiTestDemo"]
        app.launch()
    }

    func testMainScreens() {
        // Home's shelves and the demo song come from the network.
        _ = app.otherElements["miniPlayer"].waitForExistence(timeout: 20)
        _ = app.buttons["shelfCard"].firstMatch.waitForExistence(timeout: 20)
        sleep(3)
        shot("1-home")

        app.swipeUp()
        sleep(1)
        shot("2-home-scrolled")
        app.swipeDown()

        let mini = app.otherElements["miniPlayer"]
        if mini.exists {
            mini.tap()
            sleep(3)
            shot("3-player")
            if app.buttons["Lyrics"].exists { app.buttons["Lyrics"].tap(); sleep(2); shot("4-lyrics"); app.buttons["Lyrics"].tap() }
            if app.buttons["Queue"].exists { app.buttons["Queue"].tap(); sleep(2); shot("5-queue"); app.buttons["Queue"].tap() }
            if app.buttons["Close player"].exists { app.buttons["Close player"].tap() }
            sleep(2)
        }

        let card = app.buttons["shelfCard"].firstMatch
        if card.exists {
            card.tap()
            sleep(4)
            shot("6-page")
            app.navigationBars.buttons.firstMatch.tap()
            sleep(1)
        }

        app.tabBars.buttons["Search"].tap()
        sleep(2)
        shot("7-search-browse")
        let field = app.searchFields.firstMatch
        if field.waitForExistence(timeout: 5) {
            field.tap()
            field.typeText("Daft Punk\n")
            sleep(4)
            shot("8-search")
        }

        app.tabBars.buttons["Library"].tap()
        sleep(1)
        shot("9-library")
        let liked = app.buttons["Liked"]
        if liked.exists { liked.tap(); sleep(1); shot("10-library-liked") }
    }

    private func shot(_ name: String) {
        let image = XCUIScreen.main.screenshot()
        let attachment = XCTAttachment(screenshot: image)
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
        if let dir = ProcessInfo.processInfo.environment["SCREENS_DIR"] {
            try? image.pngRepresentation.write(to: URL(fileURLWithPath: dir).appendingPathComponent(name + ".png"))
        }
    }
}
