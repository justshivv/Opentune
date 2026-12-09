import OpenTuneCore
import SwiftUI

/** The parts of the library, each a page of its own. */
enum LibrarySection: String, CaseIterable, Hashable {
    case playlists = "Playlists", liked = "Liked", albums = "Albums", downloads = "Downloaded", history = "History"

    var title: String { self == .liked ? "Liked Songs" : rawValue }

    var icon: String {
        switch self {
        case .playlists: return "music.note.list"
        case .liked: return "heart"
        case .albums: return "square.stack"
        case .downloads: return "arrow.down.circle"
        case .history: return "clock"
        }
    }
}

/** Library: its parts as a list, then what was added lately as a grid. */
struct LibraryView: View {
    @EnvironmentObject private var library: Library

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 0) {
                VStack(spacing: 0) {
                    ForEach(LibrarySection.allCases, id: \.self) { section in
                        NavigationLink(value: Route.library(section)) { row(section) }
                            .buttonStyle(RowButtonStyle())
                            .accessibilityIdentifier(section.rawValue)
                    }
                }
                .padding(.horizontal)
                recentlyAdded
            }
            .padding(.bottom, 24)
        }
        .background(Theme.background)
        .navigationTitle("Library")
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) {
                NavigationLink(value: Route.settings) { Image(systemName: "gearshape") }
                    .accessibilityLabel("Settings")
            }
        }
    }

    private func row(_ section: LibrarySection) -> some View {
        HStack(spacing: 14) {
            Image(systemName: section.icon).font(.title3).foregroundStyle(Theme.accent).frame(width: 28)
            Text(section.title).font(.title3).foregroundStyle(Color.primary)
            Spacer()
            Image(systemName: "chevron.right").font(.subheadline.weight(.semibold)).foregroundStyle(Color(uiColor: .tertiaryLabel))
        }
        .padding(.vertical, 11)
        .overlay(alignment: .bottom) { Theme.separator.frame(height: 0.5).padding(.leading, 42) }
        .contentShape(Rectangle())
    }

    /** Albums and playlists saved or made here, newest first. */
    private var added: [Added] {
        let saved = library.saved.map {
            Added(id: "s:" + $0.browseId, title: $0.title, subtitle: $0.subtitle, date: $0.savedAt,
                  route: .collection(browseId: $0.browseId, title: $0.title), cover: .art($0.thumbnailUrl))
        }
        let made = library.playlists.map {
            Added(id: "p:" + $0.id, title: $0.name, subtitle: "Playlist", date: $0.createdAt, route: .playlist(id: $0.id), cover: .playlist($0))
        }
        return Array((saved + made).sorted { $0.date > $1.date }.prefix(12))
    }

    @ViewBuilder private var recentlyAdded: some View {
        let items = added
        if !items.isEmpty {
            Text("Recently Added").font(.title2.bold()).foregroundStyle(Color.primary)
                .accessibilityAddTraits(.isHeader)
                .padding(.horizontal)
                .padding(.top, 30)
                .padding(.bottom, 12)
            LazyVGrid(columns: [GridItem(.flexible(), spacing: 14, alignment: .top), GridItem(.flexible(), spacing: 14, alignment: .top)],
                      alignment: .leading, spacing: 22) {
                ForEach(items) { item in
                    NavigationLink(value: item.route) { AddedTile(item: item) }
                        .buttonStyle(.pressable)
                }
            }
            .padding(.horizontal)
        }
    }
}

/** Something in Recently Added. */
private struct Added: Identifiable {
    enum Cover { case art(String?), playlist(LocalPlaylist) }
    let id: String
    let title: String
    let subtitle: String
    let date: Date
    let route: Route
    let cover: Cover
}

private struct AddedTile: View {
    let item: Added

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            Group {
                switch item.cover {
                case let .art(url): Artwork(url: url, size: Art.card, corner: Metrics.shelfCorner).aspectRatio(1, contentMode: .fit)
                case let .playlist(p): PlaylistCover(playlist: p)
                }
            }
            .shadow(color: .black.opacity(0.12), radius: 6, y: 3)
            VStack(alignment: .leading, spacing: 1) {
                Text(item.title).font(.footnote).foregroundStyle(Color.primary).lineLimit(1)
                Text(item.subtitle).font(.footnote).foregroundStyle(Theme.subtle).lineLimit(1)
            }
        }
        .contentShape(Rectangle())
        .accessibilityElement(children: .combine)
    }
}

/** One part of the library: playlists, liked songs, saved albums, downloads or history. */
struct LibrarySectionView: View {
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    @Environment(\.openRoute) private var openRoute
    let section: LibrarySection
    @State private var confirmClear = false
    @State private var naming = false
    @State private var newName = ""
    @State private var importing = false
    /** The playlist waiting for a new folder's name. */
    @State private var foldering: String?
    @State private var folderName = ""
    @AppStorage("library.playlistSort") private var sort = "added"

    var body: some View {
        List {
            switch section {
            case .playlists: playlists
            case .liked: liked
            case .albums: albums
            case .downloads: downloads
            case .history: history
            }
        }
        .listStyle(.plain)
        .navigationTitle(section.title)
        .confirmationDialog("Clear listening history?", isPresented: $confirmClear, titleVisibility: .visible) {
            Button("Clear", role: .destructive) { library.clearHistory() }
        }
        .alert("New playlist", isPresented: $naming) {
            TextField("Name", text: $newName)
            Button("Create") {
                let id = library.createPlaylist(newName)
                newName = ""
                openRoute?(.playlist(id: id))
            }
            Button("Cancel", role: .cancel) { newName = "" }
        }
        .alert("New Folder", isPresented: Binding(get: { foldering != nil }, set: { if !$0 { foldering = nil } })) {
            TextField("Name", text: $folderName)
            Button("Create") {
                if let id = foldering { library.movePlaylist(id, toFolder: folderName) }
                folderName = ""
            }
            Button("Cancel", role: .cancel) { folderName = "" }
        }
        // A finished import is cleared once the sheet is gone, however it was closed.
        .sheet(isPresented: $importing, onDismiss: { PlaylistImporter.shared.dismiss() }) {
            ImportView(library: library) { openRoute?(.playlist(id: $0)) }
        }
    }

    @ViewBuilder private var playlists: some View {
        Button { naming = true } label: { actionRow("New Playlist…", "plus") }
            .buttonStyle(RowButtonStyle())
        Button { importing = true } label: { actionRow("Import from Spotify", "square.and.arrow.down") }
            .buttonStyle(RowButtonStyle())
        Picker("Sort by", selection: $sort) {
            Text("Name").tag("name")
            Text("Date Added").tag("added")
            Text("Date Modified").tag("modified")
        }
        .pickerStyle(.menu)
        ForEach(folders, id: \.self) { folder in
            DisclosureGroup {
                ForEach(sorted.filter { $0.folder == folder }) { playlistRow($0) }
            } label: {
                Label(folder, systemImage: "folder")
            }
        }
        ForEach(sorted.filter { $0.folder == nil }) { playlistRow($0) }
        if library.playlists.isEmpty {
            empty("No Playlists Yet", "Make one here, or add a song to one from its menu.")
        }
    }

    /** Names A to Z; dates newest first. */
    private var sorted: [LocalPlaylist] {
        library.playlists.sorted { a, b in
            switch sort {
            case "name": return a.name.localizedStandardCompare(b.name) == .orderedAscending
            case "modified": return a.modifiedAt ?? a.createdAt > b.modifiedAt ?? b.createdAt
            default: return a.createdAt > b.createdAt
            }
        }
    }

    private var folders: [String] {
        Set(library.playlists.compactMap(\.folder)).sorted { $0.localizedStandardCompare($1) == .orderedAscending }
    }

    private func playlistRow(_ p: LocalPlaylist) -> some View {
        Button { openRoute?(.playlist(id: p.id)) } label: {
            coverRow(title: p.name, subtitle: songCount(p.songs.count)) { PlaylistCover(playlist: p, corner: 6) }
        }
        .buttonStyle(RowButtonStyle())
        .swipeActions { Button(role: .destructive) { library.deletePlaylist(p.id) } label: { Label("Delete", systemImage: "trash") } }
        .contextMenu {
            Menu {
                ForEach(folders.filter { $0 != p.folder }, id: \.self) { folder in
                    Button(folder) { library.movePlaylist(p.id, toFolder: folder) }
                }
                Button { foldering = p.id } label: { Label("New Folder…", systemImage: "folder.badge.plus") }
            } label: { Label("Move to Folder", systemImage: "folder") }
            if p.folder != nil {
                Button { library.movePlaylist(p.id, toFolder: nil) } label: { Label("Remove from Folder", systemImage: "folder.badge.minus") }
            }
        }
    }

    @ViewBuilder private var liked: some View {
        if library.liked.isEmpty {
            empty("No Liked Songs Yet", "Tap the heart in the player to keep a song here.")
        } else {
            playShuffle(library.liked, source: "liked")
            ForEach(Array(library.liked.enumerated()), id: \.element.videoId) { i, song in
                SongRow(song: song) { player.play(library.liked, from: i, source: "liked") }
            }
            footer(songsFooter(library.liked))
        }
    }

    @ViewBuilder private var albums: some View {
        if library.saved.isEmpty {
            empty("No Saved Albums or Playlists", "Tap + at the top of an album or playlist to keep it here.")
        } else {
            ForEach(library.saved) { item in
                Button { openRoute?(.collection(browseId: item.browseId, title: item.title)) } label: {
                    coverRow(title: item.title, subtitle: item.subtitle) { Artwork(url: item.thumbnailUrl, corner: 6) }
                }
                .buttonStyle(RowButtonStyle())
                .swipeActions { Button(role: .destructive) { library.toggleSaved(item) } label: { Label("Remove", systemImage: "minus.circle") } }
            }
        }
    }

    @ViewBuilder private var downloads: some View {
        let songs = library.downloads.map(\.song)
        if songs.isEmpty && library.downloading.isEmpty {
            empty("Nothing Downloaded", "Choose Download in a song's menu, or Download all on an album, to listen without the internet.")
        } else {
            if !songs.isEmpty { playShuffle(songs) }
            if !library.downloading.isEmpty {
                Text("Downloading \(library.downloading.count)…").font(.subheadline.weight(.semibold)).foregroundStyle(Theme.accent)
            }
            ForEach(Array(songs.enumerated()), id: \.element.videoId) { i, song in
                SongRow(song: song) { player.play(songs, from: i) }
                    .swipeActions { Button(role: .destructive) { library.removeDownload(song.videoId) } label: { Label("Remove", systemImage: "trash") } }
            }
            if !songs.isEmpty {
                footer("\(songsFooter(songs)) · \(ByteCountFormatter.string(fromByteCount: library.downloadedBytes, countStyle: .file)) on this phone")
            }
        }
    }

    @ViewBuilder private var history: some View {
        let history = library.history
        if history.isEmpty {
            empty("Nothing Played Yet", "Songs you listen to show up here. They stay on this phone.")
        } else {
            ForEach(Array(history.enumerated()), id: \.offset) { _, record in
                SongRow(song: record.song) { player.play([record.song]) }
            }
            Button("Clear History", role: .destructive) { confirmClear = true }
                .frame(maxWidth: .infinity)
                .listRowSeparator(.hidden)
                .padding(.vertical, 8)
        }
    }

    private func playShuffle(_ songs: [Song], source: String? = nil) -> some View {
        PlayShuffleButtons(play: { player.play(songs, source: source) }, shuffle: { player.playShuffled(songs, source: source) })
            .padding(.vertical, 6)
            .listRowSeparator(.hidden)
    }

    /** "New Playlist…" and the like: the app's colour on a grey square, as the first rows of the list. */
    private func actionRow(_ title: String, _ icon: String) -> some View {
        HStack(spacing: 12) {
            ZStack {
                RoundedRectangle(cornerRadius: 6, style: .continuous).fill(Theme.card)
                Image(systemName: icon).font(.title2).foregroundStyle(Theme.accent)
            }
            .frame(width: 56, height: 56)
            Text(title).font(.body).foregroundStyle(Theme.accent)
            Spacer()
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
    }

    private func coverRow<Cover: View>(title: String, subtitle: String, @ViewBuilder cover: () -> Cover) -> some View {
        HStack(spacing: 12) {
            cover().frame(width: 56, height: 56)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).font(.body).foregroundStyle(Color.primary).lineLimit(1)
                Text(subtitle).font(.subheadline).foregroundStyle(Theme.subtle).lineLimit(1)
            }
            Spacer()
        }
        .padding(.vertical, 2)
        .contentShape(Rectangle())
    }

    private func footer(_ text: String) -> some View {
        Text(text).font(.footnote).foregroundStyle(Theme.subtle).listRowSeparator(.hidden)
    }

    private func empty(_ title: String, _ message: String) -> some View {
        EmptyNote(icon: section.icon, title: title, message: message).listRowSeparator(.hidden)
    }
}

/** A playlist made on the phone: play it, reorder it, rename it, download it. */
struct LocalPlaylistView: View {
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    @Environment(\.dismiss) private var dismiss
    let id: String
    @State private var renaming = false
    @State private var name = ""
    @State private var confirmDelete = false
    @State private var titleShown = false
    @State private var barBottom: CGFloat = 100

    var body: some View {
        Group {
            if let p = library.playlist(id) {
                List {
                    header(p).listRowSeparator(.hidden)
                    ForEach(Array(p.songs.enumerated()), id: \.element.videoId) { i, song in
                        SongRow(song: song, inPlaylist: id) { player.play(p.songs, from: i, source: id) }
                    }
                    .onDelete { offsets in offsets.map { p.songs[$0].videoId }.forEach { library.remove($0, from: id) } }
                    .onMove { from, to in
                        var songs = p.songs
                        songs.move(fromOffsets: from, toOffset: to)
                        library.reorder(id, songs)
                    }
                    if p.songs.isEmpty {
                        Text("Add songs from any song's menu: Add to playlist.")
                            .font(.subheadline).foregroundStyle(Theme.subtle).frame(maxWidth: .infinity).padding(.vertical, 30)
                            .listRowSeparator(.hidden)
                    } else {
                        Text(songsFooter(p.songs)).font(.footnote).foregroundStyle(Theme.subtle).listRowSeparator(.hidden)
                    }
                }
                .listStyle(.plain)
                .onGlobalFrame { f in if f.minY > 0, f.minY != barBottom { barBottom = f.minY } }
                .navigationTitle(titleShown ? p.name : "")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItemGroup(placement: .navigationBarTrailing) {
                        EditButton()
                        Menu {
                            Button { name = p.name; renaming = true } label: { Label("Rename", systemImage: "pencil") }
                            Button { library.downloadAll(p.songs) } label: { Label("Download all", systemImage: "arrow.down.circle") }
                            Button(role: .destructive) { confirmDelete = true } label: { Label("Delete playlist", systemImage: "trash") }
                        } label: { Image(systemName: "ellipsis.circle") }
                        .accessibilityLabel("More")
                    }
                }
            } else {
                Text("This playlist was deleted.").foregroundStyle(Theme.subtle)
            }
        }
        .background(Theme.background)
        .alert("Rename playlist", isPresented: $renaming) {
            TextField("Name", text: $name)
            Button("Save") { library.renamePlaylist(id, to: name) }
            Button("Cancel", role: .cancel) {}
        }
        .confirmationDialog("Delete this playlist?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete", role: .destructive) {
                library.deletePlaylist(id)
                dismiss()
            }
        }
    }

    private func header(_ p: LocalPlaylist) -> some View {
        VStack(spacing: 0) {
            PageHeader(title: p.name, meta: "Playlist", titleMoved: { y in
                let shown = y < barBottom
                if shown != titleShown { titleShown = shown }
            }) {
                PlaylistCover(playlist: p, corner: Metrics.pageCorner)
            }
            PlayShuffleButtons(play: { player.play(p.songs, source: p.id) }, shuffle: { player.playShuffled(p.songs, source: p.id) })
                .padding(.top, 20)
                .padding(.bottom, 6)
                .disabled(p.songs.isEmpty)
                .opacity(p.songs.isEmpty ? 0.5 : 1)
        }
    }
}
