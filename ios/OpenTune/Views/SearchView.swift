import OpenTuneCore
import SwiftUI

/** Search: the field at the top, then recent searches and a grid of categories; results as rows. */
struct SearchView: View {
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    @Environment(\.openRoute) private var openRoute
    @State private var query = ""
    @State private var results: [SearchResult] = []
    @State private var suggestions: [String] = []
    @State private var searching = false
    @State private var error: String?
    @State private var searched = ""

    var body: some View {
        List {
            if query.isEmpty, searched.isEmpty {
                if !library.searches.isEmpty { recent }
                browse
            }
            if query != searched, !suggestions.isEmpty {
                ForEach(suggestions, id: \.self) { s in
                    Button { query = s; submit() } label: {
                        HStack(spacing: 12) {
                            Image(systemName: "magnifyingglass").foregroundStyle(Theme.subtle)
                            Text(s).foregroundStyle(Color.primary).lineLimit(1)
                            Spacer()
                        }
                        .contentShape(Rectangle())
                    }
                    .buttonStyle(RowButtonStyle())
                }
            }
            if searching {
                ProgressView().frame(maxWidth: .infinity).padding(.vertical, 24).listRowSeparator(.hidden)
            } else if let error {
                ErrorState(message: error) { submit() }.listRowSeparator(.hidden)
            } else if !searched.isEmpty && results.isEmpty {
                Text("No results for “\(searched)”").foregroundStyle(Theme.subtle)
                    .frame(maxWidth: .infinity).padding(.vertical, 40).listRowSeparator(.hidden)
            }
            ForEach(results) { r in row(r) }
        }
        .listStyle(.plain)
        .navigationTitle("Search")
        .searchable(text: $query, placement: .navigationBarDrawer(displayMode: .always), prompt: "Songs, albums, artists")
        .onSubmit(of: .search, submit)
        .onChange(of: query) { q in if q.isEmpty { searched = ""; results = [] } }
        .task(id: query) {
            guard !query.isEmpty, query != searched else { suggestions = []; return }
            try? await Task.sleep(nanoseconds: 250_000_000)
            suggestions = (try? await MusicRepository.suggestions(query)) ?? []
        }
    }

    @ViewBuilder private func row(_ r: SearchResult) -> some View {
        switch r {
        case let .topTrack(song):
            VStack(alignment: .leading, spacing: 10) {
                Text("Top Result").font(.title3.bold()).foregroundStyle(Color.primary).accessibilityAddTraits(.isHeader)
                Button { player.play([song]) } label: {
                    HStack(spacing: 14) {
                        Artwork(url: song.thumbnailUrl, size: Art.card, corner: Metrics.shelfCorner).frame(width: 84, height: 84)
                            .shadow(color: .black.opacity(0.12), radius: 6, y: 3)
                        VStack(alignment: .leading, spacing: 3) {
                            Text(song.title).font(.headline).foregroundStyle(Color.primary).lineLimit(2)
                            SubtitleLine(text: "Song · " + song.artist, explicit: song.isExplicit == true)
                        }
                        Spacer(minLength: 0)
                        Image(systemName: "play.fill").font(.body).foregroundStyle(Theme.accent)
                            .frame(width: 40, height: 40)
                            .background(Theme.card, in: Circle())
                    }
                    .padding(12)
                    .background(Color(uiColor: .secondarySystemBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.pressable(0.98))
            }
            .padding(.vertical, 6)
            .listRowSeparator(.hidden)
        case let .track(song):
            SongRow(song: song) { player.play([song]) }
        case let .browse(item):
            Button { openRoute?(item.type == .artist || item.browseId.hasPrefix("UC") ? .artist(browseId: item.browseId) : .collection(browseId: item.browseId, title: item.title)) } label: {
                HStack(spacing: 12) {
                    Artwork(url: item.thumbnailUrl, corner: Metrics.rowCorner, circle: item.type == .artist).frame(width: Metrics.rowArt, height: Metrics.rowArt)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(item.title).font(.body).foregroundStyle(Color.primary).lineLimit(1)
                        SubtitleLine(text: item.subtitle.replacingOccurrences(of: " • ", with: " · "), explicit: item.explicit)
                    }
                    Spacer()
                    Image(systemName: "chevron.right").font(.footnote.weight(.semibold)).foregroundStyle(Color(uiColor: .tertiaryLabel))
                }
                .padding(.vertical, 6)
                .contentShape(Rectangle())
            }
            .buttonStyle(RowButtonStyle())
        }
    }

    /** The last few searches, newest first; swipe one away to forget it. */
    @ViewBuilder private var recent: some View {
        HStack(alignment: .firstTextBaseline) {
            Text("Recently Searched").font(.title3.bold()).foregroundStyle(Color.primary).accessibilityAddTraits(.isHeader)
            Spacer()
            Button("Clear") { withAnimation { library.clearSearches() } }
                .font(.subheadline).foregroundStyle(Theme.accent).buttonStyle(.plain)
        }
        .listRowSeparator(.hidden)
        .listRowInsets(EdgeInsets(top: 14, leading: 16, bottom: 4, trailing: 16))
        ForEach(library.searches.prefix(6), id: \.self) { s in
            Button { query = s; submit() } label: {
                HStack(spacing: 12) {
                    Image(systemName: "clock.arrow.circlepath").foregroundStyle(Theme.subtle)
                    Text(s).foregroundStyle(Color.primary).lineLimit(1)
                    Spacer()
                }
                .contentShape(Rectangle())
            }
            .buttonStyle(RowButtonStyle())
            .swipeActions { Button(role: .destructive) { library.removeSearch(s) } label: { Label("Remove", systemImage: "trash") } }
            .contextMenu { Button(role: .destructive) { library.removeSearch(s) } label: { Label("Remove", systemImage: "xmark") } }
        }
    }

    /** Somewhere to start: moods and genres as coloured tiles, two to a row, each a search. */
    private var browse: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Browse Categories").font(.title2.bold()).foregroundStyle(Color.primary).accessibilityAddTraits(.isHeader)
            LazyVGrid(columns: [GridItem(.flexible(), spacing: 12), GridItem(.flexible(), spacing: 12)], spacing: 12) {
                ForEach(BrowseTile.all) { tile in
                    Button { query = tile.query; submit() } label: { BrowseTileView(tile: tile) }
                        .buttonStyle(.pressable(0.96))
                }
            }
        }
        .listRowSeparator(.hidden)
        .listRowInsets(EdgeInsets(top: 18, leading: 16, bottom: 12, trailing: 16))
    }

    private func submit() {
        let q = query.trimmingCharacters(in: .whitespaces)
        guard !q.isEmpty else { return }
        searched = q
        library.recordSearch(q)
        suggestions = []
        searching = true
        error = nil
        Task {
            defer { searching = false }
            do { results = try await MusicRepository.search(q) } catch { self.error = "Search didn't go through. \(error)" }
        }
    }
}

/** A mood or genre to search for, with its own colours. */
struct BrowseTile: Identifiable {
    let title: String
    let query: String
    let icon: String
    let colors: [Color]
    var id: String { title }

    private static let kinds: [(title: String, query: String, icon: String)] = [
        ("Pop", "pop hits", "sparkles"),
        ("Hip-Hop", "hip hop hits", "music.mic"),
        ("Bollywood", "bollywood hits", "film"),
        ("Chill", "chill music", "leaf"),
        ("Workout", "workout music", "figure.run"),
        ("Focus", "focus music", "brain.head.profile"),
        ("Party", "party songs", "party.popper"),
        ("Romance", "love songs", "heart"),
        ("Sleep", "sleep music", "moon.stars"),
        ("K-Pop", "k-pop hits", "star"),
        ("Rock", "rock classics", "guitars"),
        ("Indie", "indie music", "headphones"),
    ]

    static let all: [BrowseTile] = BrowseTile.kinds.enumerated().map { i, k in
        BrowseTile(title: k.title, query: k.query, icon: k.icon, colors: BrowseTile.hues(at: i))
    }

    /**
     * The tile's colours, the same every time: hues stepped round the wheel by
     * the golden angle, so neighbouring tiles never look alike.
     */
    static func hues(at index: Int) -> [Color] {
        let hue = (0.95 + Double(index) * 0.618_034).truncatingRemainder(dividingBy: 1)
        let next = (hue + 0.05).truncatingRemainder(dividingBy: 1)
        return [Color(hue: hue, saturation: 0.62, brightness: 0.86), Color(hue: next, saturation: 0.78, brightness: 0.6)]
    }
}

/** A browse tile: its colours, its symbol tipped into the top corner, its name in the bottom one. */
struct BrowseTileView: View {
    let tile: BrowseTile

    var body: some View {
        ZStack(alignment: .bottomLeading) {
            LinearGradient(colors: tile.colors, startPoint: .topLeading, endPoint: .bottomTrailing)
            Image(systemName: tile.icon)
                .font(.system(size: 46, weight: .semibold))
                .foregroundStyle(.white.opacity(0.3))
                .rotationEffect(.degrees(15))
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topTrailing)
                .offset(x: 6, y: -2)
                .padding(.top, 10)
            Text(tile.title).font(.headline.bold()).foregroundStyle(.white).lineLimit(1).padding(12)
        }
        .frame(height: 108)
        .clipShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(tile.title)
        .accessibilityAddTraits(.isButton)
    }
}
