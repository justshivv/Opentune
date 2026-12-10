import OpenTuneCore
import SwiftUI

/**
 * The top of an album or playlist page: the cover large and centred, its name,
 * who made it in the app's colour (a link when there's a page for them), and
 * a small line about it.
 */
struct PageHeader<Cover: View>: View {
    let title: String
    var credit: String?
    var meta: String = ""
    var onCredit: (() -> Void)?
    /** Told where the title's bottom edge is on screen, so the bar can show the name once it scrolls under. */
    var titleMoved: ((CGFloat) -> Void)?
    @ViewBuilder var cover: () -> Cover

    var body: some View {
        VStack(spacing: 0) {
            cover()
                .frame(width: Metrics.pageArt, height: Metrics.pageArt)
                .shadow(color: .black.opacity(0.22), radius: 18, y: 10)
                .padding(.top, 8)
                .padding(.bottom, 18)
            Text(title).font(.title2.bold()).foregroundStyle(Color.primary).multilineTextAlignment(.center)
                .onGlobalFrame { titleMoved?($0.maxY) }
                .accessibilityAddTraits(.isHeader)
            if let credit, !credit.isEmpty {
                if let onCredit {
                    Button(action: onCredit) { creditText(credit) }.buttonStyle(.plain)
                } else {
                    creditText(credit)
                }
            }
            if !meta.isEmpty {
                Text(meta).font(.caption.weight(.semibold)).foregroundStyle(Theme.subtle).textCase(.uppercase)
                    .multilineTextAlignment(.center).padding(.top, 5)
            }
        }
        .padding(.horizontal, 24)
        .frame(maxWidth: .infinity)
    }

    private func creditText(_ text: String) -> some View {
        Text(text).font(.title3).foregroundStyle(Theme.accent).lineLimit(1).padding(.top, 2)
    }
}

/** An album or playlist: the cover large, Play and Shuffle, then its tracks, numbered on an album. */
struct CollectionView: View {
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    @Environment(\.openRoute) private var openRoute
    let browseId: String
    var initialTitle: String?
    @State private var page: CollectionPage?
    @State private var error: String?
    @State private var aboutOpen = false
    @State private var titleShown = false
    @State private var barBottom: CGFloat = 100

    private var isAlbum: Bool { BrowseType.of(browseId) == .album }

    private var title: String {
        if let page, !page.title.isEmpty { return page.title }
        return initialTitle ?? ""
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 0) {
                PageHeader(title: title, credit: credit, meta: meta, onCredit: creditAction, titleMoved: { y in
                    let shown = y < barBottom
                    if shown != titleShown { titleShown = shown }
                }) {
                    Artwork(url: page?.thumbnailUrl, size: Art.header, corner: Metrics.pageCorner)
                }
                if let page {
                    PlayShuffleButtons(play: { player.play(page.songs, source: browseId) }, shuffle: { player.playShuffled(page.songs, source: browseId) })
                        .padding(.horizontal)
                        .padding(.top, 20)
                        .padding(.bottom, 14)
                        .disabled(page.songs.isEmpty)
                        .opacity(page.songs.isEmpty ? 0.5 : 1)
                    if let d = page.description, !d.isEmpty {
                        Text(d).font(.footnote).foregroundStyle(Theme.subtle)
                            .lineLimit(aboutOpen ? nil : 3)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.horizontal)
                            .padding(.bottom, 12)
                            .contentShape(Rectangle())
                            .onTapGesture { withAnimation(.easeInOut(duration: 0.25)) { aboutOpen.toggle() } }
                            .accessibilityHint(aboutOpen ? "" : "Shows all of it")
                    }
                    LazyVStack(spacing: 0) {
                        Theme.separator.frame(height: 0.5).padding(.leading, isAlbum ? 40 : Metrics.rowArt + 12)
                        ForEach(Array(page.songs.enumerated()), id: \.element.videoId) { i, song in
                            SongRow(song: song, number: isAlbum ? i + 1 : nil, separator: true) { player.play(page.songs, from: i, source: browseId) }
                        }
                    }
                    .padding(.horizontal)
                    if !page.songs.isEmpty {
                        Text(songsFooter(page.songs)).font(.footnote).foregroundStyle(Theme.subtle)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.horizontal)
                            .padding(.top, 14)
                    }
                } else if let error {
                    ErrorState(message: error) { Task { await load() } }
                } else {
                    ProgressView().padding(40)
                }
            }
            .padding(.bottom, 24)
        }
        .onGlobalFrame { f in if f.minY > 0, f.minY != barBottom { barBottom = f.minY } }
        .background(Theme.background)
        .task(id: page?.title) {
            if let page { RecentItem.add(RecentItem(kind: .page, id: browseId, title: title, cover: page.thumbnailUrl)) }
        }
        .navigationTitle(titleShown ? title : "")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItemGroup(placement: .navigationBarTrailing) {
                if let page {
                    let saved = library.isSaved(browseId)
                    Button {
                        library.toggleSaved(SavedCollection(browseId: browseId, title: title, subtitle: page.subtitle, thumbnailUrl: page.thumbnailUrl))
                    } label: {
                        Image(systemName: saved ? "checkmark" : "plus")
                    }
                    .accessibilityLabel(saved ? "Remove from library" : "Save to library")
                    Menu {
                        Button { library.downloadAll(page.songs) } label: { Label("Download all", systemImage: "arrow.down.circle") }
                        Button { page.songs.forEach { player.addToQueue($0) } } label: { Label("Add to queue", systemImage: "text.append") }
                        ShareLink(item: URL(string: "https://music.youtube.com/browse/\(browseId)")!) { Label("Share", systemImage: "square.and.arrow.up") }
                    } label: { Image(systemName: "ellipsis.circle") }
                    .accessibilityLabel("More")
                }
            }
        }
        .task { if page == nil { await load() } }
    }

    /** The page's subtitle ("Daft Punk • Album • 2013") split into who made it and the rest. */
    private var subtitleParts: [String] {
        (page?.subtitle ?? "").components(separatedBy: " • ").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
    }

    private var credit: String? {
        let kinds: Set<String> = ["album", "single", "ep", "playlist", "song", "video", "artist", "podcast", "episode"]
        let named = subtitleParts.first { part in
            !kinds.contains(part.lowercased()) && !(part.first?.isNumber ?? true)
        }
        return named ?? (isAlbum ? page?.songs.first?.artist : nil)
    }

    private var meta: String {
        let rest = subtitleParts.filter { $0 != credit }
        return rest.joined(separator: " · ")
    }

    /** On an album, the artist's name opens their page. */
    private var creditAction: (() -> Void)? {
        guard isAlbum, let openRoute, let id = page?.songs.first?.artistId else { return nil }
        return { openRoute(.artist(browseId: id)) }
    }

    private func load() async {
        do { page = try await MusicRepository.collection(browseId); error = nil } catch { self.error = "Couldn't open this page. \(error)" }
    }
}

/** An artist: their picture large with the name on it, top songs, then shelves of their albums and more. */
struct ArtistView: View {
    @EnvironmentObject private var player: Player
    @Environment(\.openRoute) private var openRoute
    let browseId: String
    @State private var page: ArtistPage?
    @State private var error: String?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 30) {
                if let page {
                    header(page)
                    if !page.songs.isEmpty {
                        VStack(alignment: .leading, spacing: 6) {
                            SectionHeader(title: "Top Songs", route: page.moreSongsBrowseId.map { Route.collection(browseId: $0, title: page.name) })
                            VStack(spacing: 0) {
                                ForEach(Array(page.songs.enumerated()), id: \.element.videoId) { i, song in
                                    SongRow(song: song, separator: i < page.songs.count - 1) { player.play(page.songs, from: i) }
                                }
                            }
                        }
                        .padding(.horizontal)
                    }
                    ForEach(page.shelves) { shelf in
                        VStack(alignment: .leading, spacing: 12) {
                            SectionHeader(title: shelf.title, route: shelf.items.count > 3 ? .shelf(title: shelf.title, items: shelf.items) : nil)
                                .padding(.horizontal)
                            ScrollView(.horizontal, showsIndicators: false) {
                                LazyHStack(alignment: .top, spacing: 12) {
                                    ForEach(shelf.items) { item in
                                        Button { open(item) } label: { ShelfCard(item: item, width: 150) }
                                            .buttonStyle(.pressable)
                                    }
                                }
                                .padding(.horizontal)
                                .padding(.bottom, 6)
                                .scrollTargetLayoutIfAvailable()
                            }
                            .pagingIfAvailable()
                        }
                    }
                    if let d = page.description, !d.isEmpty {
                        VStack(alignment: .leading, spacing: 8) {
                            SectionHeader(title: "About")
                            Text(d).font(.subheadline).foregroundStyle(Theme.subtle).lineLimit(8)
                        }
                        .padding(.horizontal)
                    }
                } else if let error {
                    ErrorState(message: error) { Task { await load() } }
                        .padding(.top, 120)
                } else {
                    ProgressView().frame(maxWidth: .infinity).padding(.top, 160)
                }
            }
            .padding(.bottom, 24)
        }
        .ignoresSafeArea(edges: .top)
        .background(Theme.background)
        .navigationTitle("")
        .navigationBarTitleDisplayMode(.inline)
        .task { if page == nil { await load() } }
    }

    private func header(_ page: ArtistPage) -> some View {
        ZStack(alignment: .bottomLeading) {
            Artwork(url: page.thumbnailUrl, size: Art.header, corner: 0)
                .frame(height: 380).frame(maxWidth: .infinity).clipped()
                .overlay(LinearGradient(colors: [.black.opacity(0.25), .clear, .black.opacity(0.55)], startPoint: .top, endPoint: .bottom))
            HStack(alignment: .bottom, spacing: 12) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(page.name ?? "").font(.largeTitle.bold()).foregroundStyle(.white).lineLimit(2)
                        .accessibilityAddTraits(.isHeader)
                    if let listeners = page.monthlyListenerCount ?? page.subscriberCountText {
                        Text(listeners).font(.subheadline).foregroundStyle(.white.opacity(0.8))
                    }
                }
                Spacer(minLength: 0)
                if !page.songs.isEmpty {
                    Button { player.play(page.songs) } label: {
                        Image(systemName: "play.fill").font(.title3).foregroundStyle(.white)
                            .frame(width: 50, height: 50)
                            .background(Theme.accent, in: Circle())
                            .shadow(color: .black.opacity(0.25), radius: 8, y: 4)
                    }
                    .buttonStyle(.pressable(0.9))
                    .accessibilityLabel("Play top songs")
                }
            }
            .padding()
        }
    }

    private func open(_ item: ShelfItem) {
        if let id = item.browseId { openRoute?(.of(browseId: id, title: item.title)) } else if let s = item.song { player.play([s]) }
    }

    private func load() async {
        do { page = try await MusicRepository.artist(browseId); error = nil } catch { self.error = "Couldn't open this artist. \(error)" }
    }
}

/** Every card of a shelf, two to a row. */
struct ShelfGridView: View {
    @EnvironmentObject private var player: Player
    @Environment(\.openRoute) private var openRoute
    let title: String
    let items: [ShelfItem]

    var body: some View {
        ScrollView {
            LazyVGrid(columns: [GridItem(.flexible(), spacing: 14, alignment: .top), GridItem(.flexible(), spacing: 14, alignment: .top)],
                      alignment: .leading, spacing: 22) {
                ForEach(items) { item in
                    Button {
                        if let id = item.browseId { openRoute?(.of(browseId: id, title: item.title)) } else if let s = item.song { player.play([s]) }
                    } label: { ShelfCard(item: item, width: nil) }
                    .buttonStyle(.pressable)
                }
            }
            .padding(.horizontal)
            .padding(.vertical, 8)
        }
        .background(Theme.background)
        .navigationTitle(title)
    }
}

/** Every song of a shelf of songs, as rows. */
struct SongListView: View {
    @EnvironmentObject private var player: Player
    let title: String
    let songs: [Song]

    var body: some View {
        ScrollView {
            LazyVStack(spacing: 0) {
                PlayShuffleButtons(play: { player.play(songs) }, shuffle: { player.playShuffled(songs) })
                    .padding(.vertical, 12)
                ForEach(Array(songs.enumerated()), id: \.element.videoId) { i, song in
                    // Each song starts its own radio, as on Home.
                    SongRow(song: song, separator: i < songs.count - 1) { player.play([song]) }
                }
                Text(songsFooter(songs)).font(.footnote).foregroundStyle(Theme.subtle)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.top, 14)
            }
            .padding(.horizontal)
            .padding(.bottom, 24)
        }
        .background(Theme.background)
        .navigationTitle(title)
    }
}
