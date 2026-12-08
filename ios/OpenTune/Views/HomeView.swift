import OpenTuneCore
import SwiftUI

/**
 * Home: a row of large featured cards, then shelves of covers that scroll
 * sideways and short lists of songs, each under its own title.
 */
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
                let top = featured
                if let top {
                    featuredRow(top).transition(.opacity)
                }
                if !library.recent.isEmpty {
                    shelf(HomeShelf(title: "Recently Played", items: library.recent.map {
                        ShelfItem(title: $0.title, subtitle: $0.artist, thumbnailUrl: $0.thumbnailUrl, videoId: $0.videoId, browseId: nil, explicit: $0.isExplicit == true)
                    }), songs: library.recent)
                }
                ForEach(shelves.filter { $0.id != top?.id }) { s in
                    if Self.isSongShelf(s) { songShelf(s) } else { shelf(s) }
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
            .padding(.top, 6)
            .padding(.bottom, 24)
        }
        .background(Theme.background)
        .navigationTitle("Home")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                NavigationLink(value: Route.settings) { Image(systemName: "gearshape") }
                    .accessibilityLabel("Settings")
            }
        }
        .refreshable { await load() }
        .task { if shelves.isEmpty { await load() } }
    }

    /** The first shelf of albums or playlists, shown large at the top. */
    private var featured: HomeShelf? {
        shelves.first { !Self.isSongShelf($0) && $0.items.contains { $0.browseId != nil } }
    }

    /** A shelf of mostly songs (YouTube Music's "Quick picks") reads better as rows than as cards. */
    static func isSongShelf(_ shelf: HomeShelf) -> Bool {
        let songs = shelf.items.filter { $0.browseId == nil && $0.videoId != nil }.count
        return shelf.items.count >= 6 && songs * 4 >= shelf.items.count * 3
    }

    private func featuredRow(_ s: HomeShelf) -> some View {
        let items = s.items.filter { $0.browseId != nil }
        return VStack(alignment: .leading, spacing: 12) {
            SectionHeader(title: s.title, strapline: s.strapline, route: items.count > 2 ? .shelf(title: s.title, items: items) : nil)
                .padding(.horizontal)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: 12) {
                    ForEach(items) { item in
                        Button { open(item, songs: nil) } label: { FeaturedCard(item: item) }
                            .buttonStyle(.pressable(0.97))
                            .accessibilityIdentifier("shelfCard")
                    }
                }
                .padding(.horizontal)
                .padding(.bottom, 10)
                .scrollTargetLayoutIfAvailable()
            }
            .pagingIfAvailable()
        }
    }

    private func shelf(_ s: HomeShelf, songs: [Song]? = nil) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            SectionHeader(title: s.title, strapline: s.strapline, route: s.items.count > 4 ? .shelf(title: s.title, items: s.items) : nil)
                .padding(.horizontal)
            ScrollView(.horizontal, showsIndicators: false) {
                LazyHStack(alignment: .top, spacing: 12) {
                    ForEach(s.items) { item in
                        Button { open(item, songs: songs) } label: { ShelfCard(item: item) }
                            .buttonStyle(.pressable)
                            .accessibilityIdentifier("shelfCard")
                    }
                }
                .padding(.horizontal)
                .padding(.bottom, 6)
                .scrollTargetLayoutIfAvailable()
            }
            .pagingIfAvailable()
        }
    }

    /** A few songs as rows, the chevron opening all of them. */
    private func songShelf(_ s: HomeShelf) -> some View {
        let songs = s.items.compactMap(\.song)
        let shown = Array(songs.prefix(4))
        return VStack(alignment: .leading, spacing: 6) {
            SectionHeader(title: s.title, strapline: s.strapline, route: songs.count > shown.count ? .songs(title: s.title, songs: songs) : nil)
                .padding(.horizontal)
            VStack(spacing: 0) {
                ForEach(Array(shown.enumerated()), id: \.element.videoId) { i, song in
                    // A pick starts its own radio, as on YouTube Music: the other picks aren't related to it.
                    SongRow(song: song, separator: i < shown.count - 1) { player.play([song]) }
                }
            }
            .padding(.horizontal)
        }
    }

    private func open(_ item: ShelfItem, songs: [Song]?) {
        if let browseId = item.browseId {
            openRoute?(.of(browseId: browseId, title: item.title))
        } else if let songs, let song = songs.first(where: { $0.videoId == item.videoId }) {
            // A song from a shelf of songs (Recently Played) starts its own radio; the rest of the shelf isn't related to it.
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
            withAnimation(.easeOut(duration: 0.25)) {
                shelves = page.shelves
                continuation = page.continuation
                error = nil
            }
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
 * A featured album or playlist: its cover large, with its name on a band of
 * the cover's own colour underneath.
 */
private struct FeaturedCard: View {
    let item: ShelfItem
    static let width: CGFloat = 264

    var body: some View {
        PaletteReader(url: item.thumbnailUrl) { colors in
            VStack(alignment: .leading, spacing: 0) {
                Artwork(url: item.thumbnailUrl, size: Art.card, corner: 0)
                    .frame(width: Self.width, height: Self.width)
                VStack(alignment: .leading, spacing: 2) {
                    Text(item.title).font(.headline).foregroundStyle(.white).lineLimit(1)
                    Text(item.subtitle.isEmpty ? " " : item.subtitle).font(.subheadline).foregroundStyle(.white.opacity(0.75)).lineLimit(1)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 12)
                .frame(width: Self.width, alignment: .leading)
                .background(band(colors))
            }
            .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
            .shadow(color: .black.opacity(0.18), radius: 8, y: 4)
        }
        .accessibilityElement(children: .combine)
    }

    /** The cover's bottom colours, a little darker so white reads on them. */
    private func band(_ colors: [Color]) -> Color {
        guard colors.count >= 4 else { return Color(white: 0.2) }
        return colors[2].mix(colors[3]).mix(.black, 0.2)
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
