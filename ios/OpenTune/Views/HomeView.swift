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
    @AppStorage(RecentItem.key) private var recents = Data()
    /** More from the artists in Liked Songs; nil while it's being fetched. */
    @State private var picks: [LikedPicks.Row]?

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: 30) {
                recentGrid
                // With songs liked, Home recommends from their artists in place of YouTube Music's general rows.
                let general = library.liked.isEmpty || picks?.isEmpty == true
                let top = general ? featured : nil
                if let top {
                    featuredRow(top).transition(.opacity)
                }
                if !library.recent.isEmpty {
                    songCards("Recently Played", library.recent)
                }
                if !general {
                    if let picks {
                        ForEach(picks, id: \.artist) { songCards("More from \($0.artist)", $0.songs) }
                    } else {
                        ForEach(0..<3, id: \.self) { _ in ShelfPlaceholder() }
                    }
                } else {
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
        .refreshable {
            await load()
            picks = await LikedPicks.rows(library.liked)
        }
        .task(id: LikedPicks.artists(library.liked)) { picks = await LikedPicks.rows(library.liked) }
        .task { if shelves.isEmpty { await load() } }
    }

    /** The tiles at the top: recent things first, then Liked Songs and playlists to fill the eight. */
    private var recentGrid: some View {
        let filler = [RecentItem(kind: .liked, id: "liked")] + library.playlists.map { RecentItem(kind: .playlist, id: $0.id) }
        var seen = Set<String>()
        // A deleted playlist drops out.
        let shown = (RecentItem.decode(recents) + filler)
            .filter { ($0.kind != .playlist || library.playlist($0.id) != nil) && seen.insert($0.key).inserted }
            .prefix(8)
        return LazyVGrid(columns: [GridItem(.flexible(), spacing: 8), GridItem(.flexible(), spacing: 8)], spacing: 8) {
            ForEach(Array(shown), id: \.key) { recentTile($0) }
        }
        .padding(.horizontal)
    }

    private func recentTile(_ item: RecentItem) -> some View {
        let playlist = item.kind == .playlist ? library.playlist(item.id) : nil
        let title = item.kind == .liked ? "Liked Songs" : playlist?.name ?? item.title
        return Button {
            switch item.kind {
            case .liked: openRoute?(.library(.liked))
            case .playlist: openRoute?(.playlist(id: item.id))
            case .page: openRoute?(.collection(browseId: item.id, title: item.title))
            case .song: if let song = item.song { player.play([song]) }
            }
        } label: {
            HStack(spacing: 8) {
                Group {
                    if item.kind == .liked {
                        ZStack {
                            LinearGradient(colors: [.indigo, .purple.opacity(0.5)], startPoint: .topLeading, endPoint: .bottomTrailing)
                            Image(systemName: "heart.fill").foregroundStyle(.white)
                        }
                    } else if let playlist {
                        PlaylistCover(playlist: playlist, corner: 0)
                    } else {
                        Artwork(url: item.song?.thumbnailUrl ?? item.cover, size: Art.row, corner: 0)
                    }
                }
                .frame(width: 56, height: 56)
                .clipped()
                Text(title).font(.footnote.weight(.semibold)).foregroundStyle(Color.primary)
                    .lineLimit(2).multilineTextAlignment(.leading)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .padding(.trailing, 8)
            .background(Color.primary.opacity(0.08))
            .clipShape(RoundedRectangle(cornerRadius: 6, style: .continuous))
        }
        .buttonStyle(.pressable(0.97))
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

    private func songCards(_ title: String, _ songs: [Song]) -> some View {
        shelf(HomeShelf(title: title, items: songs.map {
            ShelfItem(title: $0.title, subtitle: $0.artist, thumbnailUrl: $0.thumbnailUrl, videoId: $0.videoId, browseId: nil, explicit: $0.isExplicit == true)
        }), songs: songs)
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

/** Something opened or picked lately, for the tiles at the top of Home. This iPhone's own. */
struct RecentItem: Codable {
    enum Kind: String, Codable { case liked, playlist, page, song }
    var kind: Kind
    var id: String
    var title = ""
    var cover: String?
    var song: Song?

    var key: String { kind.rawValue + ":" + id }
    static let key = "home.recents"

    static func decode(_ data: Data) -> [RecentItem] { (try? JSONDecoder().decode([RecentItem].self, from: data)) ?? [] }

    /** Newest first, once each, eight at most. */
    static func add(_ item: RecentItem) {
        let old = decode(UserDefaults.standard.data(forKey: key) ?? Data()).filter { $0.key != item.key }
        UserDefaults.standard.set(try? JSONEncoder().encode(Array(([item] + old).prefix(8))), forKey: key)
    }
}
