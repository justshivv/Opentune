import OpenTuneCore
import SwiftUI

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
                Section {
                    ForEach(suggestions, id: \.self) { s in
                        Button { query = s; submit() } label: {
                            Label(s, systemImage: "magnifyingglass").foregroundStyle(.white)
                        }
                    }
                }
            }
            if searching {
                ProgressView().frame(maxWidth: .infinity).listRowBackground(Color.clear)
            } else if let error {
                ErrorState(message: error) { submit() }.listRowBackground(Color.clear)
            } else if !searched.isEmpty && results.isEmpty {
                Text("Nothing found for “\(searched)”").foregroundStyle(Theme.subtle).listRowBackground(Color.clear)
            }
            ForEach(results) { r in row(r).listRowBackground(Color.clear) }
        }
        .listStyle(.plain)
        .scrollContentBackground(.hidden)
        .background(Theme.background)
        .navigationTitle("Search")
        .searchable(text: $query, prompt: "Songs, albums, artists")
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
            Button { player.play([song]) } label: {
                HStack(spacing: 14) {
                    Artwork(url: song.thumbnailUrl, size: Art.card, corner: 10).frame(width: 84, height: 84)
                    VStack(alignment: .leading, spacing: 4) {
                        Text("Top result").font(.caption.weight(.semibold)).foregroundStyle(Theme.subtle)
                        Text(song.title).font(.title3.weight(.bold)).lineLimit(2)
                        SubtitleLine(text: song.artist, explicit: song.isExplicit == true)
                    }
                    Spacer()
                    Image(systemName: "play.circle.fill").font(.system(size: 40)).foregroundStyle(Theme.accent)
                }
                .padding(12)
                .glassSurface(RoundedRectangle(cornerRadius: 20, style: .continuous), interactive: true)
            }
            .buttonStyle(.pressable(0.98))
        case let .track(song):
            SongRow(song: song) { player.play([song]) }
        case let .browse(item):
            Button { openRoute?(item.type == .artist || item.browseId.hasPrefix("UC") ? .artist(browseId: item.browseId) : .collection(browseId: item.browseId, title: item.title)) } label: {
                HStack(spacing: 12) {
                    Artwork(url: item.thumbnailUrl, circle: item.type == .artist).frame(width: 50, height: 50)
                    VStack(alignment: .leading, spacing: 2) {
                        Text(item.title).font(.body.weight(.medium)).lineLimit(1)
                        SubtitleLine(text: item.subtitle, explicit: item.explicit)
                    }
                    Spacer()
                    Image(systemName: "chevron.right").foregroundStyle(Theme.subtle)
                }
            }
            .buttonStyle(.plain)
        }
    }

    /** The last searches as glass chips, newest first; a long press removes one. */
    private var recent: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Text("Recent").font(.title3.weight(.bold))
                Spacer()
                Button("Clear") { withAnimation { library.clearSearches() } }
                    .font(.subheadline.weight(.semibold)).foregroundStyle(Theme.accent)
            }
            ScrollView(.horizontal, showsIndicators: false) {
                GlassGroup(spacing: 8) {
                    HStack(spacing: 8) {
                        ForEach(library.searches, id: \.self) { s in
                            GlassChip(title: s, icon: "clock.arrow.circlepath", selected: false) { query = s; submit() }
                                .contextMenu { Button(role: .destructive) { library.removeSearch(s) } label: { Label("Remove", systemImage: "xmark") } }
                        }
                    }
                    .padding(.vertical, 2)
                }
            }
        }
        .listRowBackground(Color.clear)
        .listRowSeparator(.hidden)
        .listRowInsets(EdgeInsets(top: 8, leading: 16, bottom: 8, trailing: 0))
    }

    /** Somewhere to start: a grid of moods and genres, each a search. */
    private var browse: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Browse").font(.title3.weight(.bold))
            LazyVGrid(columns: [GridItem(.flexible(), spacing: 12), GridItem(.flexible(), spacing: 12)], spacing: 12) {
                ForEach(BrowseTile.all) { tile in
                    Button { query = tile.query; submit() } label: { BrowseTileView(tile: tile) }
                        .buttonStyle(.pressable(0.96))
                }
            }
        }
        .listRowBackground(Color.clear)
        .listRowSeparator(.hidden)
        .listRowInsets(EdgeInsets(top: 12, leading: 16, bottom: 12, trailing: 16))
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

    private static func rgb(_ r: Double, _ g: Double, _ b: Double) -> Color { Color(red: r, green: g, blue: b) }

    static let all: [BrowseTile] = [
        BrowseTile(title: "Pop", query: "pop hits", icon: "sparkles", colors: [rgb(0.93, 0.29, 0.55), rgb(0.55, 0.16, 0.62)]),
        BrowseTile(title: "Hip-hop", query: "hip hop hits", icon: "music.mic", colors: [rgb(0.98, 0.55, 0.18), rgb(0.71, 0.20, 0.13)]),
        BrowseTile(title: "Bollywood", query: "bollywood hits", icon: "film", colors: [rgb(0.90, 0.22, 0.27), rgb(0.48, 0.07, 0.20)]),
        BrowseTile(title: "Chill", query: "chill music", icon: "leaf", colors: [rgb(0.16, 0.71, 0.66), rgb(0.07, 0.35, 0.45)]),
        BrowseTile(title: "Workout", query: "workout music", icon: "figure.run", colors: [rgb(0.45, 0.80, 0.24), rgb(0.12, 0.45, 0.22)]),
        BrowseTile(title: "Focus", query: "focus music", icon: "brain.head.profile", colors: [rgb(0.27, 0.52, 0.96), rgb(0.13, 0.22, 0.58)]),
        BrowseTile(title: "Party", query: "party songs", icon: "party.popper", colors: [rgb(0.97, 0.76, 0.18), rgb(0.82, 0.36, 0.10)]),
        BrowseTile(title: "Romance", query: "love songs", icon: "heart", colors: [rgb(0.96, 0.42, 0.52), rgb(0.62, 0.13, 0.32)]),
        BrowseTile(title: "Sleep", query: "sleep music", icon: "moon.stars", colors: [rgb(0.38, 0.36, 0.86), rgb(0.14, 0.12, 0.40)]),
        BrowseTile(title: "K-pop", query: "k-pop hits", icon: "star", colors: [rgb(0.70, 0.40, 0.98), rgb(0.33, 0.15, 0.62)]),
        BrowseTile(title: "Rock", query: "rock classics", icon: "guitars", colors: [rgb(0.55, 0.55, 0.60), rgb(0.20, 0.20, 0.25)]),
        BrowseTile(title: "Indie", query: "indie music", icon: "headphones", colors: [rgb(0.85, 0.62, 0.38), rgb(0.43, 0.27, 0.16)]),
    ]
}

/** A browse tile: its colours, its name, and its symbol tipped into the corner. */
struct BrowseTileView: View {
    let tile: BrowseTile

    var body: some View {
        ZStack(alignment: .topLeading) {
            LinearGradient(colors: tile.colors, startPoint: .topLeading, endPoint: .bottomTrailing)
            Image(systemName: tile.icon)
                .font(.system(size: 44, weight: .semibold))
                .foregroundStyle(.white.opacity(0.28))
                .rotationEffect(.degrees(18))
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                .offset(x: 8, y: 6)
            Text(tile.title).font(.headline.weight(.bold)).foregroundStyle(.white).padding(14)
        }
        .frame(height: 92)
        .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: 18, style: .continuous).stroke(.white.opacity(0.14), lineWidth: 0.5))
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(tile.title)
        .accessibilityAddTraits(.isButton)
    }
}
