import OpenTuneCore
import SwiftUI

@main
struct OpenTuneApp: App {
    @StateObject private var library: Library
    @StateObject private var player: Player
    @StateObject private var connect: ConnectController

    init() {
        let library = Library()
        _library = StateObject(wrappedValue: library)
        let player = Player(library: library)
        _player = StateObject(wrappedValue: player)
        _connect = StateObject(wrappedValue: ConnectController(player: player, library: library))
        if ProcessInfo.processInfo.arguments.contains("-uiTestDemo") { player.showDemo() }
        Task {
            let lang = Locale.current.language.languageCode?.identifier ?? "en"
            let region = Locale.current.region?.identifier ?? "US"
            await Innertube.shared.setLocale(language: lang, region: region)
            // Nothing is loaded until the first song: the player script and BotGuard are fetched then.
            await Innertube.shared.setSolver(BrowserSolver())
        }
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .modifier(AppReadability())
                .environmentObject(library)
                .environmentObject(player)
                .environmentObject(connect)
                .tint(Theme.accent)
        }
    }
}
