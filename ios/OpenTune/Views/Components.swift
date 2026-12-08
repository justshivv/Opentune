import OpenTuneCore
import SwiftUI

enum Theme {
    /** The app's one colour, used sparingly: button titles, credits, the selected tab, what's playing. */
    static let accent = Color(red: 1.0, green: 0.353, blue: 0.396)
    static let background = Color(uiColor: .systemBackground)
    /** Where a cover or a block of text will be, before it loads. */
    static let card = Color(uiColor: .tertiarySystemFill)
    static let subtle = Color(uiColor: .secondaryLabel)
    static let separator = Color(uiColor: .separator)
}

/** Sizes shared by the screens. */
enum Metrics {
    static let rowArt: CGFloat = 48
    static let rowCorner: CGFloat = 5
    static let shelfCard: CGFloat = 160
    static let shelfCorner: CGFloat = 8
    static let pageArt: CGFloat = 240
    static let pageCorner: CGFloat = 10
}

/** Where a tap on a card or row goes. */
enum Route: Hashable {
    case collection(browseId: String, title: String?)
    case artist(browseId: String)
    /** A playlist made on the phone. */
    case playlist(id: String)
    /** Every card of a shelf, as a grid. */
    case shelf(title: String, items: [ShelfItem])
    /** Every song of a shelf of songs, as a list. */
    case songs(title: String, songs: [Song])
    case library(LibrarySection)
    case settings

    static func of(browseId: String, title: String? = nil) -> Route {
        BrowseType.of(browseId) == .artist ? .artist(browseId: browseId) : .collection(browseId: browseId, title: title)
    }
}

/** A cover, fetched at the size it's drawn, with a hairline edge so light covers keep their shape. */
struct Artwork: View {
    let url: String?
    var size: Int = Art.row
    var corner: CGFloat = 8
    var circle = false

    var body: some View {
        Color.clear.overlay {
            AsyncImage(url: url.artworkAt(size), transaction: Transaction(animation: .easeOut(duration: 0.2))) { phase in
                switch phase {
                case let .success(image): image.resizable().scaledToFill()
                default:
                    ZStack {
                        Theme.card
                        Image(systemName: "music.note").foregroundStyle(Color(uiColor: .tertiaryLabel))
                    }
                }
            }
        }
        .clipShape(shape)
        .overlay {
            if circle || corner > 0 { shape.stroke(Color.primary.opacity(0.08), lineWidth: 0.5) }
        }
    }

    private var shape: AnyShape {
        circle ? AnyShape(Circle()) : AnyShape(RoundedRectangle(cornerRadius: corner, style: .continuous))
    }
}

/** YouTube Music's explicit mark, a small square E beside a title or subtitle. */
struct ExplicitBadge: View {
    var body: some View {
        Text("E")
            .font(.system(size: 9, weight: .bold))
            .foregroundStyle(Theme.subtle)
            .frame(width: 14, height: 14)
            .background(RoundedRectangle(cornerRadius: 3).fill(Theme.card))
            .accessibilityLabel("Explicit")
    }
}

struct SubtitleLine: View {
    let text: String
    var explicit = false
    var font: Font = .subheadline

    var body: some View {
        HStack(spacing: 5) {
            if explicit { ExplicitBadge() }
            Text(text).font(font).foregroundStyle(Theme.subtle).lineLimit(1)
        }
    }
}

/** A row that greys under the finger, edge to edge, as list rows do. */
struct RowButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(Color(uiColor: .systemFill).opacity(configuration.isPressed ? 1 : 0).padding(.horizontal, -16))
            .animation(.easeOut(duration: 0.15), value: configuration.isPressed)
    }
}

/**
 * One track in a list: its cover (or its number on an album), title and
 * artist, and the "…" menu. Tap plays it.
 */
struct SongRow: View {
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    let song: Song
    var number: Int?
    var inPlaylist: String?
    /** Its place in the player's up next, for a "Remove from queue" item. */
    var queueOffset: Int?
    /** A hairline under the text, for rows outside a List (which draws its own). */
    var separator = false
    var onTap: () -> Void

    var body: some View {
        let playing = player.current?.videoId == song.videoId
        Button(action: onTap) {
            HStack(spacing: 12) {
                leading(playing)
                VStack(alignment: .leading, spacing: 2) {
                    HStack(spacing: 5) {
                        Text(song.title).font(.body).lineLimit(1)
                            .foregroundStyle(playing ? Theme.accent : Color.primary)
                        if number != nil, song.isExplicit == true { ExplicitBadge() }
                    }
                    if number == nil {
                        HStack(spacing: 5) {
                            if library.isDownloaded(song) { downloadedMark }
                            SubtitleLine(text: song.artist, explicit: song.isExplicit == true)
                        }
                    }
                }
                Spacer(minLength: 0)
                if number != nil, library.isDownloaded(song) { downloadedMark }
                if let fraction = library.downloading[song.videoId] {
                    ZStack {
                        Circle().stroke(Theme.card, lineWidth: 2.5)
                        Circle().trim(from: 0, to: max(0.03, fraction))
                            .stroke(Theme.accent, style: StrokeStyle(lineWidth: 2.5, lineCap: .round))
                            .rotationEffect(.degrees(-90))
                            .animation(.easeOut(duration: 0.3), value: fraction)
                    }
                    .frame(width: 18, height: 18)
                    .accessibilityLabel("Downloading")
                }
                SongMenu(song: song, inPlaylist: inPlaylist, queueOffset: queueOffset).foregroundStyle(Color.primary)
            }
            .padding(.vertical, number == nil ? 6 : 10)
            .overlay(alignment: .bottom) {
                if separator {
                    Theme.separator.frame(height: 0.5).padding(.leading, number == nil ? Metrics.rowArt + 12 : 40)
                }
            }
            .contentShape(Rectangle())
        }
        .buttonStyle(RowButtonStyle())
    }

    @ViewBuilder private func leading(_ playing: Bool) -> some View {
        if let number {
            ZStack {
                if playing {
                    NowPlayingBars(playing: player.isPlaying, color: Theme.accent)
                } else {
                    Text("\(number)").font(.body.monospacedDigit()).foregroundStyle(Theme.subtle)
                }
            }
            .frame(width: 28)
        } else {
            ZStack {
                Artwork(url: song.thumbnailUrl, corner: Metrics.rowCorner)
                if playing {
                    RoundedRectangle(cornerRadius: Metrics.rowCorner, style: .continuous).fill(.black.opacity(0.45))
                    NowPlayingBars(playing: player.isPlaying)
                }
            }
            .frame(width: Metrics.rowArt, height: Metrics.rowArt)
        }
    }

    private var downloadedMark: some View {
        Image(systemName: "arrow.down.circle.fill").font(.caption2).foregroundStyle(Theme.subtle).accessibilityLabel("Downloaded")
    }
}

/** The "…" menu for a song. */
struct SongMenu: View {
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    @Environment(\.openRoute) private var openRoute
    let song: Song
    /** The playlist this row is in, for a "Remove from playlist" item. */
    var inPlaylist: String?
    /** Its place in the player's up next, for a "Remove from queue" item. */
    var queueOffset: Int?
    /** The player's own: a round button, with the sleep timer and speed in it too. */
    var inPlayer = false
    @State private var choosingPlaylist = false

    var body: some View {
        Menu {
            Section {
                Button { player.playNext(song) } label: { Label("Play next", systemImage: "text.insert") }
                Button { player.addToQueue(song) } label: { Label("Add to queue", systemImage: "text.append") }
                Button { player.play([song]) } label: { Label("Start radio", systemImage: "dot.radiowaves.left.and.right") }
                if let queueOffset {
                    Button(role: .destructive) { player.remove(at: IndexSet(integer: queueOffset)) } label: { Label("Remove from queue", systemImage: "minus.circle") }
                }
            }
            Section {
                Button { library.toggleLike(song) } label: {
                    library.isLiked(song) ? Label("Remove from liked", systemImage: "heart.slash") : Label("Like", systemImage: "heart")
                }
                Button { choosingPlaylist = true } label: { Label("Add to playlist", systemImage: "text.badge.plus") }
                if let inPlaylist {
                    Button(role: .destructive) { library.remove(song.videoId, from: inPlaylist) } label: { Label("Remove from playlist", systemImage: "minus.circle") }
                }
                if library.isDownloaded(song) {
                    Button(role: .destructive) { library.removeDownload(song.videoId) } label: { Label("Remove download", systemImage: "trash") }
                } else if library.downloading[song.videoId] != nil {
                    Button { library.cancelDownload(song.videoId) } label: { Label("Stop downloading", systemImage: "xmark.circle") }
                } else {
                    Button { library.download(song) } label: { Label("Download", systemImage: "arrow.down.circle") }
                }
            }
            Section {
                if let openRoute, let artistId = song.artistId { Button { openRoute(.artist(browseId: artistId)) } label: { Label("Go to artist", systemImage: "person") } }
                if let openRoute, let albumId = song.albumId { Button { openRoute(.collection(browseId: albumId, title: song.albumName)) } label: { Label("Go to album", systemImage: "square.stack") } }
                ShareLink(item: URL(string: "https://music.youtube.com/watch?v=\(song.videoId)")!) { Label("Share", systemImage: "square.and.arrow.up") }
            }
            if inPlayer {
                Section {
                    SleepTimerMenu()
                    SpeedMenu()
                }
            }
        } label: {
            if inPlayer {
                Image(systemName: "ellipsis")
                    .font(.system(size: 15, weight: .bold))
                    .foregroundStyle(.white)
                    .frame(width: 32, height: 32)
                    .background(Circle().fill(.white.opacity(0.15)))
                    .contentShape(Circle())
            } else {
                Image(systemName: "ellipsis").frame(width: 36, height: 36).contentShape(Rectangle())
            }
        }
        .accessibilityLabel("More")
        .sheet(isPresented: $choosingPlaylist) { PlaylistPicker(song: song) }
    }
}

/** Picks a playlist for a song, or makes a new one with it in. */
struct PlaylistPicker: View {
    @EnvironmentObject private var library: Library
    @Environment(\.dismiss) private var dismiss
    let song: Song
    @State private var newName = ""
    @State private var naming = false

    var body: some View {
        NavigationStack {
            List {
                Button { naming = true } label: { Label("New Playlist…", systemImage: "plus") }
                ForEach(library.playlists) { p in
                    let there = p.songs.contains { $0.videoId == song.videoId }
                    Button {
                        library.add(song, to: p.id)
                        dismiss()
                    } label: {
                        HStack(spacing: 12) {
                            PlaylistCover(playlist: p, corner: Metrics.rowCorner).frame(width: 44, height: 44)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(p.name).foregroundStyle(Color.primary)
                                Text(songCount(p.songs.count)).font(.caption).foregroundStyle(Theme.subtle)
                            }
                            Spacer()
                            if there { Image(systemName: "checkmark").foregroundStyle(Theme.accent) }
                        }
                    }
                    .disabled(there)
                }
            }
            .listStyle(.plain)
            .navigationTitle("Add to Playlist")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Cancel") { dismiss() } } }
            .alert("New playlist", isPresented: $naming) {
                TextField("Name", text: $newName)
                Button("Create") {
                    library.createPlaylist(newName, with: song)
                    dismiss()
                }
                Button("Cancel", role: .cancel) {}
            }
        }
        .presentationDetents([.medium, .large])
    }
}

/** A playlist's tile: four covers in a square, one when there's one, a note when there are none. */
struct PlaylistCover: View {
    let playlist: LocalPlaylist
    var corner: CGFloat = Metrics.shelfCorner

    var body: some View {
        let covers = playlist.covers
        GeometryReader { geo in
            let half = geo.size.width / 2
            Group {
                if covers.count >= 4 {
                    VStack(spacing: 0) {
                        HStack(spacing: 0) { tile(covers[0], half); tile(covers[1], half) }
                        HStack(spacing: 0) { tile(covers[2], half); tile(covers[3], half) }
                    }
                } else if let first = covers.first {
                    Artwork(url: first, size: Art.card, corner: 0)
                } else {
                    ZStack {
                        LinearGradient(colors: [Color(uiColor: .systemGray3), Color(uiColor: .systemGray5)], startPoint: .top, endPoint: .bottom)
                        Image(systemName: "music.note.list").font(.system(size: geo.size.width * 0.3)).foregroundStyle(Theme.subtle)
                    }
                }
            }
            .frame(width: geo.size.width, height: geo.size.height)
        }
        .aspectRatio(1, contentMode: .fit)
        .clipShape(RoundedRectangle(cornerRadius: corner, style: .continuous))
        .overlay(RoundedRectangle(cornerRadius: corner, style: .continuous).stroke(Color.primary.opacity(0.08), lineWidth: 0.5))
    }

    private func tile(_ url: String, _ side: CGFloat) -> some View {
        Artwork(url: url, size: Art.row, corner: 0).frame(width: side, height: side).clipped()
    }
}

func songCount(_ n: Int) -> String { n == 1 ? "1 song" : "\(n) songs" }

/** "12 songs, 48 minutes", for under a list of songs. */
func songsFooter(_ songs: [Song]) -> String {
    let total = songs.reduce(Int64(0)) { $0 + $1.durationMs } / 1000
    var parts = [songCount(songs.count)]
    if total >= 3600 {
        parts.append("\(total / 3600) hr \(total % 3600 / 60) min")
    } else if total >= 60 {
        parts.append(total / 60 == 1 ? "1 minute" : "\(total / 60) minutes")
    }
    return parts.joined(separator: ", ")
}

/**
 * A card in a shelf: the square cover with a soft shadow, then its title and
 * subtitle under it. With no width it fills its grid column.
 */
struct ShelfCard: View {
    let item: ShelfItem
    var width: CGFloat? = Metrics.shelfCard

    var body: some View {
        let artist = item.type == .artist
        VStack(alignment: artist ? .center : .leading, spacing: 6) {
            Artwork(url: item.thumbnailUrl, size: Art.card, corner: Metrics.shelfCorner, circle: artist)
                .frame(width: width, height: width)
                .aspectRatio(1, contentMode: .fit)
                .shadow(color: .black.opacity(0.12), radius: 6, y: 3)
            VStack(alignment: artist ? .center : .leading, spacing: 1) {
                Text(item.title).font(.footnote).foregroundStyle(Color.primary).lineLimit(2)
                    .multilineTextAlignment(artist ? .center : .leading)
                if !item.subtitle.isEmpty || item.explicit {
                    SubtitleLine(text: item.subtitle, explicit: item.explicit, font: .footnote)
                }
            }
            .frame(maxWidth: width ?? .infinity, alignment: artist ? .center : .leading)
        }
        .frame(width: width)
        .contentShape(Rectangle())
    }
}

/** Three bars that move while the song plays. */
struct NowPlayingBars: View {
    let playing: Bool
    var color: Color = .white
    @State private var phase = false

    var body: some View {
        HStack(alignment: .bottom, spacing: 2) {
            ForEach(0..<3) { i in
                Capsule().fill(color)
                    .frame(width: 3, height: playing ? (phase ? [14, 8, 11][i] : [6, 14, 8][i]) : 4)
            }
        }
        .frame(height: 16)
        .animation(playing ? .easeInOut(duration: 0.45).repeatForever(autoreverses: true) : .default, value: phase)
        .onAppear { phase.toggle() }
        .accessibilityHidden(true)
    }
}

/** A shelf's title in bold; with somewhere to go, a chevron after it and the whole of it a link. */
struct SectionHeader: View {
    let title: String
    var strapline: String = ""
    var route: Route?

    var body: some View {
        if let route {
            NavigationLink(value: route) { label(chevron: true) }
                .buttonStyle(.plain)
                .accessibilityHint("Shows all")
        } else {
            label(chevron: false)
        }
    }

    private func label(chevron: Bool) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            if !strapline.isEmpty {
                Text(strapline).font(.footnote).foregroundStyle(Theme.subtle).lineLimit(1)
            }
            HStack(alignment: .firstTextBaseline, spacing: 5) {
                Text(title).font(.title2.bold()).foregroundStyle(Color.primary).lineLimit(1)
                if chevron {
                    Image(systemName: "chevron.right").font(.headline.weight(.bold)).foregroundStyle(Theme.subtle)
                }
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }
}

struct ErrorState: View {
    let message: String
    var retry: (() -> Void)?

    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: "wifi.exclamationmark").font(.largeTitle).foregroundStyle(Theme.subtle)
            Text(message).multilineTextAlignment(.center).foregroundStyle(Theme.subtle)
            if let retry {
                Button(action: retry) {
                    Text("Try Again").font(.headline).foregroundStyle(Theme.accent)
                        .padding(.horizontal, 22).padding(.vertical, 11)
                        .background(Theme.card, in: Capsule())
                }
                .buttonStyle(.pressable)
            }
        }
        .padding(32)
        .frame(maxWidth: .infinity)
    }
}

/** A note where a list is empty: a symbol in the app's colour, a title and a line of help. */
struct EmptyNote: View {
    let icon: String
    let title: String
    let message: String

    var body: some View {
        VStack(spacing: 8) {
            Image(systemName: icon).font(.system(size: 40, weight: .regular)).foregroundStyle(Theme.accent).padding(.bottom, 6)
            Text(title).font(.title3.bold()).foregroundStyle(Color.primary)
            Text(message).font(.subheadline).foregroundStyle(Theme.subtle).multilineTextAlignment(.center)
        }
        .frame(maxWidth: .infinity)
        .padding(.horizontal, 24)
        .padding(.vertical, 48)
    }
}

// MARK: Navigation from anywhere

private struct OpenRouteKey: EnvironmentKey {
    static let defaultValue: ((Route) -> Void)? = nil
}

extension EnvironmentValues {
    /** Pushes a page onto the current tab's stack; set by each tab's NavigationStack, nil elsewhere (the player sheet). */
    var openRoute: ((Route) -> Void)? {
        get { self[OpenRouteKey.self] }
        set { self[OpenRouteKey.self] = newValue }
    }
}

/** A tab's navigation stack, with every page wired in. */
struct RoutedStack<Content: View>: View {
    @State private var path = NavigationPath()
    @ViewBuilder var content: () -> Content

    var body: some View {
        NavigationStack(path: $path) {
            content()
                .navigationDestination(for: Route.self) { route in
                    switch route {
                    case let .collection(id, title): CollectionView(browseId: id, initialTitle: title)
                    case let .artist(id): ArtistView(browseId: id)
                    case let .playlist(id): LocalPlaylistView(id: id)
                    case let .shelf(title, items): ShelfGridView(title: title, items: items)
                    case let .songs(title, songs): SongListView(title: title, songs: songs)
                    case let .library(section): LibrarySectionView(section: section)
                    case .settings: AppearanceView()
                    }
                }
        }
        .environment(\.openRoute) { path.append($0) }
    }
}

extension View {
    /** Calls [change] with where the view is on screen, again whenever it moves (as it scrolls). */
    func onGlobalFrame(_ change: @escaping (CGRect) -> Void) -> some View {
        background(
            GeometryReader { geo in
                Color.clear
                    .onAppear { change(geo.frame(in: .global)) }
                    .onChange(of: geo.frame(in: .global)) { change($0) }
            }
        )
    }
}

func formatTime(_ seconds: Double) -> String {
    guard seconds.isFinite, seconds >= 0 else { return "0:00" }
    let s = Int(seconds)
    return s >= 3600 ? String(format: "%d:%02d:%02d", s / 3600, s % 3600 / 60, s % 60) : String(format: "%d:%02d", s / 60, s % 60)
}
