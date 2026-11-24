import OpenTuneCore
import SwiftUI

@main
struct OpenTuneApp: App {
    @StateObject private var library: Library
    @StateObject private var player: Player

    init() {
        let library = Library()
        _library = StateObject(wrappedValue: library)
        let player = Player(library: library)
        _player = StateObject(wrappedValue: player)
        if ProcessInfo.processInfo.arguments.contains("-uiTestDemo") { player.showDemo() }
        Task {
            let lang = Locale.current.language.languageCode?.identifier ?? "en"
            let region = Locale.current.region?.identifier ?? "US"
            await Innertube.shared.setLocale(language: lang, region: region)
            let solver = BrowserSolver()
            await Innertube.shared.setSolver(solver)
            if let visitor = try? await Innertube.shared.ensureVisitorData() {
                await solver.warmUp(visitorData: visitor)
            }
        }
    }

    var body: some Scene {
        WindowGroup {
            RootView()
                .modifier(AppReadability())
                .environmentObject(library)
                .environmentObject(player)
                .preferredColorScheme(.dark)
                .tint(Theme.accent)
        }
    }
}
