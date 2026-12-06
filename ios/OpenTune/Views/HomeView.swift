import OpenTuneCore
import SwiftUI

struct HomeView: View {
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    @Environment(\.openRoute) private var openRoute
    @State private var shelves: [HomeShelf] = []
    @State private var continuation: String?
    @State private var loading = false
    @State private var error: String?

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 30) {
                header
                if let pick = featured {
                    Button { open(pick.item, in: pick.shelf.items, songs: nil) } label: { FeaturedCard(item: pick.item, from: pick.shelf.title) }
                        .buttonStyle(.pressable(0.97))
                        .padding(.horizontal)
                        .accessibilityIdentifier("featuredCard")
                        .transition(.opacity.combined(with: .scale(scale: 0.98)))
                }
                if !library.recent.isEmpty {
                    shelf(title: "Listen again", items: library.recent.map {
                        ShelfItem(title: $0.title, subtitle: $0.artist, thumbnailUrl: $0.thumbnailUrl, videoId: $0.videoId, browseId: nil, explicit: $0.isExplicit == true)
                    }, songs: library.recent)
                }
                ForEach(shelves) { s in
                    if Self.isSongShelf(s) { quickPicks(s) } else { shelf(title: s.title, strapline: s.strapline, items: s.items) }
                }
                if loading && shelves.isEmpty {
                    ForEach(0..<3, id: \.self) { _ in ShelfPlaceholder() }
                } else if loading {
                    ProgressView().frame(maxWidth: .infinity).padding()
                } else if let error, shelves.isEmpty {
                    ErrorState(message: error) { Task { await load() } }
                } else if continuation != nil {
                    Color.clear.frame(height: 1).onAppear { Task { await loadMore() } }
                }
            }
            .padding(.bottom, 24)
        }
        .background(alignment: .top) {
            // A wash of the app's colour behind the greeting, fading into the page.
            LinearGradient(colors: [Theme.accent.opacity(0.28), Theme.accent.opacity(0.06), .clear], startPoint: .top, endPoint: .bottom)
                .frame(height: 320)
                .ignoresSafeArea()
        }
        .background(Theme.background)
        .refreshable { await load() }
        .task { if shelves.isEmpty { await load() } }
        .toolbar(.hidden, for: .navigationBar)
    }

    private var header: some View {
        HStack(alignment: .center) {
            VStack(alignment: .leading, spacing: 2) {
                Text(greeting).font(.subheadline.weight(.semibold)).foregroundStyle(Theme.accent)
                Text("What's playing?").font(.system(size: 34, weight: .bold))
            }
            Spacer()
            NavigationLink { AppearanceView() } label: {
                Image(systemName: "gearshape.fill").font(.system(size: 17, weight: .semibold)).foregroundStyle(.white)
                    .frame(width: 42, height: 42)
                    .glassSurface(Circle(), interactive: true)
            }
            .buttonStyle(.pressable(0.9))
            .accessibilityLabel("Settings")
        }
        .padding(.horizontal)
        .padding(.top, 12)
    }

    /** The first card of the first shelf of albums or playlists, shown large at the top. */
    private var featured: (shelf: HomeShelf, item: ShelfItem)? {
        guard let shelf = shelves.first(where: { !Self.isSongShelf($0) && $0.items.contains { $0.browseId != nil } }),
              let item = shelf.items.first(where: { $0.browseId != nil }) else { return nil }
        return (shelf, item)
    }

    private var greeting: String {
        switch Calendar.current.component(.hour, from: Date()) {
        case 5..<12: return "Good morning"
        case 12..<17: return "Good afternoon"
        case 17..<22: return "Good evening"
        default: return "Late night"
        }
    }

    /** A shelf of mostly songs (YouTube Music's "Quick picks") reads better as rows than as cards. */
    static func isSongShelf(_ shelf: HomeShelf) -> Bool {
        let songs = shelf.items.filter { $0.browseId == nil && $0.videoId != nil }.count
        return shelf.items.count >= 6 && songs * 4 >= shelf.items.count * 3
    }

    /** Songs four to a column, the columns paged sideways, the next one peeking in. */
    private func quickPicks(_ s: HomeShelf) -> some View {
        let songs = s.items.compactMap(\.song)
        return VStack(alignment: .leading, spacing: 12) {
            SectionTitle(title: s.title, strapline: s.strapline).padding(.horizontal)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHGrid(rows: Array(repeating: GridItem(.fixed(58), spacing: 6), count: min(4, max(1, songs.count))), spacing: 14) {
                    ForEach(songs, id: \.videoId) { song in
                        // A pick starts its own radio, as on YouTube Music: the other picks aren't related to it.
                        Button { player.play([song]) } label: { QuickPickRow(song: song) }
                            .buttonStyle(.pressable(0.97))
                            .frame(width: UIScreen.main.bounds.width * 0.8)
                    }
                }
                .padding(.horizontal)
                .scrollTargetLayoutIfAvailable()
            }
            .pagingIfAvailable()
        }
    }

    private func shelf(title: String, strapline: String = "", items: [ShelfItem], songs: [Song]? = nil) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionTitle(title: title, strapline: strapline).padding(.horizontal)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: 14) {
                    ForEach(items) { item in
                        Button { open(item, in: items, songs: songs) } label: { ShelfCard(item: item) }
                            .buttonStyle(.pressable)
                            .accessibilityIdentifier("shelfCard")
                    }
                }
                .padding(.horizontal)
                .scrollTargetLayoutIfAvailable()
            }
            .pagingIfAvailable()
        }
    }

    private func open(_ item: ShelfItem, in items: [ShelfItem], songs: [Song]?) {
        if let browseId = item.browseId {
            openRoute?(.of(browseId: browseId, title: item.title))
        } else if let songs, let song = songs.first(where: { $0.videoId == item.videoId }) {
            // A song from a shelf of songs (Listen again) starts its own radio; the rest of the shelf isn't related to it.
            player.play([song])
        } else if let song = item.song {
            // A lone song from a shelf starts a radio after it.
            player.play([song])
        }
    }

    private func load() async {
        loading = true
        defer { loading = false }
        do {
            let page = try await MusicRepository.home()
            shelves = page.shelves
            continuation = page.continuation
            error = nil
        } catch {
            self.error = "Couldn't load Home. \(error)"
        }
    }

    private func loadMore() async {
        guard let token = continuation, !loading else { return }
        continuation = nil
        if let page = try? await MusicRepository.moreHome(token) {
            shelves += page.shelves.filter { s in !shelves.contains { $0.title == s.title } }
            continuation = page.continuation
        }
    }
}

/**
 * One album or playlist, large: its cover beside its name, on its own colours,
 * with a glass button to open it.
 */
private struct FeaturedCard: View {
    let item: ShelfItem
    let from: String

    var body: some View {
        PaletteReader(url: item.thumbnailUrl) { colors in
            HStack(spacing: 16) {
                Artwork(url: item.thumbnailUrl, size: Art.card, corner: 14)
                    .frame(width: 128, height: 128)
                    .shadow(color: .black.opacity(0.4), radius: 14, y: 8)
                VStack(alignment: .leading, spacing: 5) {
                    Text(from).font(.caption.weight(.semibold)).foregroundStyle(.white.opacity(0.7)).lineLimit(1)
                    Text(item.title).font(.title3.weight(.bold)).foregroundStyle(.white).lineLimit(2)
                    if !item.subtitle.isEmpty {
                        Text(item.subtitle).font(.subheadline).foregroundStyle(.white.opacity(0.75)).lineLimit(2)
                    }
                    Spacer(minLength: 6)
                    Label("Open", systemImage: "arrow.up.right")
                        .font(.subheadline.weight(.bold)).foregroundStyle(.white)
                        .padding(.horizontal, 14).padding(.vertical, 8)
                        .glassSurface(Capsule(), tint: colors[1].opacity(0.5))
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(16)
            .frame(height: 164)
            .background {
                ZStack {
                    LinearGradient(colors: [colors[0], colors[3]], startPoint: .topLeading, endPoint: .bottomTrailing)
                    LinearGradient(colors: [.clear, .black.opacity(0.35)], startPoint: .top, endPoint: .bottom)
                }
            }
            .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
            .overlay(RoundedRectangle(cornerRadius: 24, style: .continuous).stroke(.white.opacity(0.12), lineWidth: 0.5))
            .shadow(color: colors[0].opacity(0.35), radius: 20, y: 10)
        }
    }
}

/** A song in Quick picks: its cover, title and artist, and its menu. */
private struct QuickPickRow: View {
    @EnvironmentObject private var player: Player
    let song: Song

    var body: some View {
        HStack(spacing: 12) {
            ZStack {
                Artwork(url: song.thumbnailUrl, size: Art.row, corner: 8).frame(width: 52, height: 52)
                if player.current?.videoId == song.videoId {
                    RoundedRectangle(cornerRadius: 8, style: .continuous).fill(.black.opacity(0.45)).frame(width: 52, height: 52)
                    NowPlayingBars(playing: player.isPlaying)
                }
            }
            VStack(alignment: .leading, spacing: 2) {
                Text(song.title).font(.body.weight(.semibold)).lineLimit(1)
                    .foregroundStyle(player.current?.videoId == song.videoId ? Theme.accent : .white)
                SubtitleLine(text: song.artist, explicit: song.isExplicit == true)
            }
            Spacer(minLength: 0)
            SongMenu(song: song).foregroundStyle(Theme.subtle)
        }
        .contentShape(Rectangle())
    }
}

extension View {
    /** Sideways shelves settle on a card's edge rather than anywhere (iOS 17 and later). */
    @ViewBuilder func pagingIfAvailable() -> some View {
        if #available(iOS 17.0, *) { self.scrollTargetBehavior(.viewAligned) } else { self }
    }

    @ViewBuilder func scrollTargetLayoutIfAvailable() -> some View {
        if #available(iOS 17.0, *) { self.scrollTargetLayout() } else { self }
    }
}
