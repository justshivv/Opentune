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
        VStack(alignment: .leading, spacing: 2) {
            Text(greeting).font(.subheadline.weight(.semibold)).foregroundStyle(Theme.accent)
            Text("What's playing?").font(.system(size: 34, weight: .bold))
        }
        .padding(.horizontal)
        .padding(.top, 12)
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
                    ForEach(Array(songs.enumerated()), id: \.element.videoId) { i, song in
                        Button { player.play(songs, from: i) } label: { QuickPickRow(song: song) }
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
        } else if let songs, let i = songs.firstIndex(where: { $0.videoId == item.videoId }) {
            player.play(songs, from: i)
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
