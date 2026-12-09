import SwiftUI

/** Local appearance preferences; shared by the app and its player. */
struct AppearanceView: View {
    @AppStorage("appearance.scheme") private var scheme = "system"
    @AppStorage("appearance.font") private var font = "system"
    @AppStorage("appearance.weight") private var weight = "regular"
    @AppStorage("player.background") private var background = "artwork"
    @AppStorage("player.lyricsPreview") private var lyricsPreview = true

    var body: some View {
        Form {
            Section {
                NavigationLink { DevicesView() } label: { Label("Devices", systemImage: "laptopcomputer.and.iphone") }
            }
            Section {
                Picker("Appearance", selection: $scheme) {
                    Text("Automatic").tag("system")
                    Text("Light").tag("light")
                    Text("Dark").tag("dark")
                }
            } footer: {
                Text("The player always shows on the colours of what's playing.")
            }
            Section("Fonts & readability") {
                Picker("Font", selection: $font) {
                    Text("System sans").tag("system")
                    Text("Rounded").tag("rounded")
                    Text("Serif").tag("serif")
                    Text("Monospace").tag("monospaced")
                }
                Picker("Text weight", selection: $weight) {
                    Text("Regular").tag("regular")
                    Text("Medium").tag("medium")
                    Text("Bold").tag("bold")
                }
                Text("OpenTune").font(.system(size: 28, weight: chosenWeight, design: chosenDesign))
            }
            Section("Player") {
                Picker("Background", selection: $background) {
                    Text("Artwork colours").tag("artwork")
                    Text("Gradient").tag("gradient")
                    Text("AMOLED black").tag("amoled")
                }
                Toggle("Lyrics preview", isOn: $lyricsPreview)
            }
        }
        .navigationTitle("Settings")
    }

    private var chosenDesign: Font.Design { appFontDesign(font) }
    private var chosenWeight: Font.Weight { textWeight(weight) }
}

func appFontDesign(_ name: String) -> Font.Design {
    switch name { case "rounded": return .rounded; case "serif": return .serif; case "monospaced": return .monospaced; default: return .default }
}
func textWeight(_ name: String) -> Font.Weight {
    switch name { case "bold": return .bold; case "medium": return .medium; default: return .regular }
}
/** Light or dark as chosen; nil follows the phone. */
func appColorScheme(_ name: String) -> ColorScheme? {
    switch name { case "light": return .light; case "dark": return .dark; default: return nil }
}

/** The chosen look applied to the whole app: light or dark, the font's design and weight. */
struct AppReadability: ViewModifier {
    @AppStorage("appearance.scheme") private var scheme = "system"
    @AppStorage("appearance.font") private var font = "system"
    @AppStorage("appearance.weight") private var weight = "regular"
    func body(content: Content) -> some View {
        // Regular leaves each text's own weight alone.
        let chosen: Font.Weight? = weight == "regular" ? nil : textWeight(weight)
        if #available(iOS 16.1, *) {
            content.fontDesign(appFontDesign(font)).fontWeight(chosen).preferredColorScheme(appColorScheme(scheme))
        } else {
            content.font(.system(.body, design: appFontDesign(font))).fontWeight(chosen).preferredColorScheme(appColorScheme(scheme))
        }
    }
}
