import AVKit
import OpenTuneCore
import SwiftUI

/**
 * The full player: the cover (or lyrics, or the queue), then the controls, on
 * the cover's own colours moving slowly while the music plays. It grows out
 * of the mini player's cover and, dragged down, shrinks back into it.
 */
struct PlayerView: View {
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    @Environment(\.dismiss) private var dismiss
    @State private var pane = Pane.cover
    @State private var coverDrag: CGFloat = 0
    @AppStorage("player.background") private var background = "artwork"
    @AppStorage("player.lyricsPreview") private var lyricsPreview = true
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    enum Pane { case cover, lyrics, queue }
    @Namespace private var paneLight

    var body: some View {
        PaletteReader(url: player.current?.thumbnailUrl) { colors in
            ZStack {
                backdrop(colors)
                VStack(spacing: 0) {
                    topBar
                    Group {
                        switch pane {
                        case .cover: cover
                        case .lyrics: LyricsPane().padding(.horizontal, 4)
                        case .queue: QueuePane()
                        }
                    }
                    .frame(maxHeight: .infinity)
                    .transition(.asymmetric(insertion: .opacity.combined(with: .scale(scale: 0.97)), removal: .opacity))
                    VStack(spacing: 18) {
                        titleRow
                        lyricLine
                        SeekBar(position: player.position, duration: player.duration) { player.seek(to: $0) }
                        controls(colors)
                        bottomBar
                    }
                    .padding(.top, 14)
                }
                .padding(.horizontal, 26)
                .padding(.bottom, 10)
                .animation(reduceMotion ? nil : .spring(response: 0.42, dampingFraction: 0.9), value: pane)
            }
        }
        .preferredColorScheme(.dark)
        .modifier(LegacyDragToDismiss { dismiss() })
    }

    @ViewBuilder private func backdrop(_ colors: [Color]) -> some View {
        switch background {
        case "amoled": Color.black.ignoresSafeArea()
        case "gradient":
            ZStack {
                Theme.background
                LinearGradient(colors: [colors.first ?? Theme.accent, Theme.background], startPoint: .top, endPoint: .bottom).opacity(0.7)
            }
            .ignoresSafeArea()
        default:
            CoverBackdrop(colors: colors, artworkUrl: player.current?.thumbnailUrl, moving: player.isPlaying)
        }
    }

    private var topBar: some View {
        HStack {
            Button { dismiss() } label: {
                Image(systemName: "chevron.down").font(.system(size: 17, weight: .bold))
                    .frame(width: 40, height: 40).glassSurface(Circle(), interactive: true)
            }
            .buttonStyle(.pressable(0.9))
            .accessibilityLabel("Close player")
            Spacer()
            VStack(spacing: 1) {
                Text("Playing").font(.caption2.weight(.semibold)).foregroundStyle(.white.opacity(0.6)).textCase(.uppercase)
                if let album = player.current?.albumName, !album.isEmpty {
                    Text(album).font(.caption.weight(.semibold)).lineLimit(1)
                }
            }
            .frame(maxWidth: 220)
            Spacer()
            if let song = player.current {
                SongMenu(song: song)
                    .font(.system(size: 17, weight: .bold))
                    .frame(width: 40, height: 40).glassSurface(Circle(), interactive: true)
            } else {
                Color.clear.frame(width: 40, height: 40)
            }
        }
        .padding(.top, 6)
        .padding(.bottom, 8)
    }

    /** The cover: full size while playing, settled back a little when paused; swipe it sideways to skip. */
    private var cover: some View {
        GeometryReader { geo in
            let side = min(geo.size.width, geo.size.height)
            Artwork(url: player.current?.thumbnailUrl, size: Art.player, corner: 16)
                .frame(width: side, height: side)
                .id(player.current?.videoId)
                .transition(.opacity)
                .scaleEffect(player.isPlaying ? 1 : 0.84)
                .shadow(color: .black.opacity(player.isPlaying ? 0.5 : 0.3), radius: player.isPlaying ? 34 : 18, y: player.isPlaying ? 20 : 10)
                .offset(x: coverDrag)
                .rotation3DEffect(.degrees(Double(coverDrag / 18)), axis: (0, 1, 0), perspective: 0.6)
                .animation(.spring(response: 0.55, dampingFraction: 0.72), value: player.isPlaying)
                .animation(.easeInOut(duration: 0.35), value: player.current?.videoId)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .contentShape(Rectangle())
                .onTapGesture(count: 2) { if let s = player.current { library.toggleLike(s) } }
                .gesture(
                    DragGesture(minimumDistance: 12)
                        .onChanged { v in if abs(v.translation.width) > abs(v.translation.height) { coverDrag = v.translation.width * 0.7 } }
                        .onEnded { v in
                            if v.translation.width < -90 { player.next() } else if v.translation.width > 90 { player.previous() }
                            withAnimation(.spring(response: 0.4, dampingFraction: 0.78)) { coverDrag = 0 }
                        }
                )
                .accessibilityLabel(player.current.map { "Cover of \($0.title)" } ?? "Cover")
                .accessibilityAction(named: "Next song") { player.next() }
                .accessibilityAction(named: "Previous song") { player.previous() }
        }
        .padding(.vertical, 8)
    }

    @ViewBuilder private var titleRow: some View {
        if let song = player.current {
            HStack(alignment: .center, spacing: 14) {
                VStack(alignment: .leading, spacing: 3) {
                    Text(song.title).font(.title2.weight(.bold)).lineLimit(1)
                    SubtitleLine(text: song.artist, explicit: song.isExplicit == true, font: .title3)
                }
                .id(song.videoId)
                .transition(.opacity.combined(with: .offset(y: 6)))
                .animation(.easeOut(duration: 0.3), value: song.videoId)
                Spacer(minLength: 8)
                Button { library.toggleLike(song) } label: {
                    Image(systemName: library.isLiked(song) ? "heart.fill" : "heart")
                        .font(.system(size: 22, weight: .semibold))
                        .foregroundStyle(library.isLiked(song) ? Theme.accent : .white)
                        .symbolEffectBounce(library.isLiked(song))
                        .frame(width: 42, height: 42)
                        .glassSurface(Circle(), tint: library.isLiked(song) ? Theme.accent.opacity(0.25) : nil, interactive: true)
                }
                .buttonStyle(.pressable(0.88))
                .accessibilityLabel(library.isLiked(song) ? "Remove from liked" : "Like")
            }
            if let error = player.error {
                HStack(spacing: 10) {
                    Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.orange)
                    Text(error).font(.footnote.weight(.medium)).lineLimit(3).fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 4)
                    Button("Retry") { player.retry() }.font(.footnote.weight(.bold)).buttonStyle(.pressable)
                }
                .padding(.horizontal, 14)
                .padding(.vertical, 10)
                .glassSurface(RoundedRectangle(cornerRadius: 14, style: .continuous))
                .transition(.opacity.combined(with: .move(edge: .top)))
            }
        }
    }

    @ViewBuilder private var lyricLine: some View {
        if lyricsPreview && pane == .cover, case let .synced(lines, _)? = player.lyrics {
            let at = lines.activeIndex(Int64(player.position * 1000))
            if lines.indices.contains(at), !lines[at].text.isEmpty {
                Button { pane = .lyrics } label: {
                    Text(lines[at].text).font(.subheadline.weight(.semibold)).foregroundStyle(.white.opacity(0.85))
                        .lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                        .id(at)
                        .transition(.opacity.combined(with: .offset(y: 8)))
                }
                .buttonStyle(.plain)
                .animation(.easeOut(duration: 0.3), value: at)
                .accessibilityLabel("Open lyrics: " + lines[at].text)
            }
        }
    }

    /** Shuffle, previous, play, next, repeat; play sits in glass tinted with the cover's colour. */
    private func controls(_ colors: [Color]) -> some View {
        HStack {
            Button { player.toggleShuffle() } label: {
                Image(systemName: "shuffle").font(.system(size: 19, weight: .semibold))
                    .foregroundStyle(player.shuffled ? Theme.accent : .white.opacity(0.65))
                    .frame(width: 44, height: 44)
            }
            .accessibilityLabel(player.shuffled ? "Shuffle on" : "Shuffle off")
            Spacer()
            SkipButton(symbol: "backward.fill", label: "Previous") { player.previous() }
            Spacer()
            Button { player.toggle() } label: {
                ZStack {
                    if player.isBuffering && !player.isPlaying {
                        ProgressView().controlSize(.large).tint(.white)
                    } else {
                        Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                            .font(.system(size: 34, weight: .bold))
                            .contentTransitionSymbol()
                    }
                }
                .frame(width: 80, height: 80)
                .glassSurface(Circle(), tint: (colors.first ?? Theme.accent).mix(.white, 0.15).opacity(0.55), interactive: true)
                .shadow(color: (colors.first ?? .black).opacity(0.45), radius: 18, y: 8)
                .contentShape(Circle())
            }
            .buttonStyle(.pressable(0.86))
            .accessibilityLabel(player.isPlaying ? "Pause" : "Play")
            Spacer()
            SkipButton(symbol: "forward.fill", label: "Next") { player.next() }
            Spacer()
            Button { player.repeatMode = player.repeatMode.next } label: {
                Image(systemName: player.repeatMode == .one ? "repeat.1" : "repeat").font(.system(size: 19, weight: .semibold))
                    .foregroundStyle(player.repeatMode == .off ? .white.opacity(0.65) : Theme.accent)
                    .frame(width: 44, height: 44)
            }
            .accessibilityLabel(player.repeatMode == .off ? "Repeat off" : player.repeatMode == .all ? "Repeat all" : "Repeat this song")
        }
        .buttonStyle(.pressable(0.88))
        .foregroundStyle(.white)
    }

    /** Lyrics, sleep timer, AirPlay, speed and queue on one glass bar; the open pane's button lit. */
    private var bottomBar: some View {
        GlassGroup(spacing: 6) {
            HStack {
                paneButton(.lyrics, "quote.bubble", "Lyrics")
                Spacer(minLength: 0)
                SleepMenu()
                Spacer(minLength: 0)
                AirPlayButton().frame(width: 34, height: 34).accessibilityLabel("AirPlay")
                Spacer(minLength: 0)
                SpeedMenu()
                Spacer(minLength: 0)
                paneButton(.queue, "list.bullet", "Queue")
            }
            .padding(.horizontal, 6)
            .padding(.vertical, 5)
            .glassSurface(Capsule())
        }
        .padding(.top, 2)
    }

    private func paneButton(_ p: Pane, _ icon: String, _ label: String) -> some View {
        Button { pane = pane == p ? .cover : p } label: {
            Image(systemName: icon)
                .font(.system(size: 18, weight: .semibold))
                .foregroundStyle(pane == p ? .black : .white.opacity(0.85))
                .frame(width: 50, height: 38)
                .background {
                    if pane == p {
                        Capsule().fill(.white).matchedGeometryEffect(id: "paneLight", in: paneLight)
                    }
                }
        }
        .buttonStyle(.pressable(0.9))
        .accessibilityLabel(label)
        .accessibilityAddTraits(pane == p ? .isSelected : [])
    }
}

/** Dragging down closes the player on iOS 16 and 17, the player following the finger; from iOS 18 the zoom transition does it. */
private struct LegacyDragToDismiss: ViewModifier {
    let dismiss: () -> Void
    @State private var drag: CGFloat = 0

    func body(content: Content) -> some View {
        if #available(iOS 18.0, *) {
            content
        } else {
            content
                .offset(y: drag)
                .simultaneousGesture(
                    DragGesture(minimumDistance: 24)
                        .onChanged { v in
                            guard v.translation.height > 0, abs(v.translation.height) > abs(v.translation.width) * 1.5 else { return }
                            drag = v.translation.height
                        }
                        .onEnded { v in
                            if drag > 160 || (drag > 40 && v.predictedEndTranslation.height > 400) { dismiss() }
                            withAnimation(.spring(response: 0.35, dampingFraction: 0.85)) { drag = 0 }
                        }
                )
        }
    }
}

/** Previous and next: a press, and the arrows nudge the way they point. */
private struct SkipButton: View {
    let symbol: String
    let label: String
    let action: () -> Void
    @State private var nudge = false

    var body: some View {
        Button {
            action()
            withAnimation(.spring(response: 0.22, dampingFraction: 0.5)) { nudge = true }
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.18) { withAnimation(.spring(response: 0.3, dampingFraction: 0.7)) { nudge = false } }
        } label: {
            Image(systemName: symbol).font(.system(size: 32, weight: .semibold))
                .offset(x: nudge ? (symbol.hasPrefix("forward") ? 6 : -6) : 0)
                .frame(width: 60, height: 60)
                .contentShape(Rectangle())
        }
        .accessibilityLabel(label)
    }
}

/**
 * The seek bar: a thin track that thickens under the finger, dragged anywhere
 * along it; the times grow with it, and the song jumps only on release.
 */
struct SeekBar: View {
    let position: Double
    let duration: Double
    let onSeek: (Double) -> Void
    @State private var dragging: Double?

    var body: some View {
        let shown = dragging ?? position
        let fraction = duration > 0 ? min(1, max(0, shown / duration)) : 0
        VStack(spacing: 6) {
            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule().fill(.white.opacity(0.22))
                    Capsule().fill(.white.opacity(dragging == nil ? 0.9 : 1))
                        .frame(width: max(dragging == nil ? 6 : 12, geo.size.width * fraction))
                }
                .frame(height: dragging == nil ? 6 : 12)
                .frame(maxHeight: .infinity)
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { v in
                            guard duration > 0 else { return }
                            dragging = min(1, max(0, v.location.x / geo.size.width)) * duration
                        }
                        .onEnded { _ in
                            if let d = dragging { onSeek(d) }
                            dragging = nil
                        }
                )
            }
            .frame(height: 22)
            .animation(.spring(response: 0.3, dampingFraction: 0.8), value: dragging == nil)
            HStack {
                Text(formatTime(shown))
                Spacer()
                Text("-" + formatTime(max(0, duration - shown)))
            }
            .font((dragging == nil ? Font.caption : Font.subheadline).weight(.semibold).monospacedDigit())
            .foregroundStyle(.white.opacity(dragging == nil ? 0.6 : 0.95))
            .animation(.easeOut(duration: 0.2), value: dragging == nil)
        }
        .accessibilityElement()
        .accessibilityLabel("Position")
        .accessibilityValue("\(formatTime(shown)) of \(formatTime(duration))")
        .accessibilityAdjustableAction { direction in
            switch direction {
            case .increment: onSeek(min(duration, position + 10))
            case .decrement: onSeek(max(0, position - 10))
            @unknown default: break
            }
        }
    }
}

/** Synced lyrics that follow the song; tap a line to go there. */
struct LyricsPane: View {
    @EnvironmentObject private var player: Player

    var body: some View {
        Group {
            switch player.lyrics {
            case let .synced(lines, source)?:
                let active = lines.activeIndex(Int64(player.position * 1000))
                ScrollViewReader { proxy in
                    ScrollView(showsIndicators: false) {
                        VStack(alignment: .leading, spacing: 22) {
                            ForEach(Array(lines.enumerated()), id: \.offset) { i, line in
                                Text(line.text)
                                    .font(.system(size: 28, weight: .bold))
                                    .foregroundStyle(.white.opacity(i == active ? 1 : (i < active ? 0.45 : 0.3)))
                                    .scaleEffect(i == active ? 1 : 0.96, anchor: .leading)
                                    .blur(radius: i == active ? 0 : (abs(i - active) > 2 ? 1.2 : 0.5))
                                    .animation(.spring(response: 0.45, dampingFraction: 1), value: active)
                                    .id(i)
                                    .onTapGesture { player.seek(to: Double(line.startMs) / 1000) }
                            }
                            Text("Lyrics from \(source)").font(.caption).foregroundStyle(Theme.subtle).padding(.top, 20)
                        }
                        .padding(.vertical, 120)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                    .onChange(of: active) { i in
                        withAnimation(.spring(response: 0.6, dampingFraction: 1)) { proxy.scrollTo(max(i, 0), anchor: .center) }
                    }
                    .onAppear { proxy.scrollTo(max(active, 0), anchor: .center) }
                }
                .mask(LinearGradient(stops: [.init(color: .clear, location: 0), .init(color: .black, location: 0.12), .init(color: .black, location: 0.85), .init(color: .clear, location: 1)], startPoint: .top, endPoint: .bottom))
            case let .plain(text, source)?:
                ScrollView(showsIndicators: false) {
                    VStack(alignment: .leading, spacing: 16) {
                        Text("These lyrics aren't synced to the music.").font(.caption).foregroundStyle(Theme.subtle)
                        Text(text).font(.title3.weight(.semibold)).lineSpacing(8)
                        Text("Lyrics from \(source)").font(.caption).foregroundStyle(Theme.subtle)
                    }
                    .padding(.vertical, 20)
                }
            case nil:
                if player.lyricsLoading {
                    ProgressView()
                } else {
                    VStack(spacing: 8) {
                        Image(systemName: "quote.bubble").font(.largeTitle).foregroundStyle(Theme.subtle)
                        Text("No lyrics for this one").foregroundStyle(Theme.subtle)
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

struct QueuePane: View {
    @EnvironmentObject private var player: Player

    var body: some View {
        List {
            if let now = player.current {
                Section("Now playing") {
                    SongRow(song: now) {}.listRowBackground(Color.clear)
                }
            }
            Section {
                ForEach(Array(player.upNext.enumerated()), id: \.element.videoId) { offset, song in
                    SongRow(song: song) { player.jump(to: player.index + 1 + offset) }.listRowBackground(Color.clear)
                }
                .onDelete { player.remove(at: $0) }
                .onMove { player.move(from: $0, to: $1) }
            } header: {
                HStack {
                    Text("Up next")
                    Spacer()
                    Toggle("Autoplay", isOn: Binding(get: { player.autoplay }, set: { player.autoplay = $0 }))
                        .labelsHidden().tint(Theme.accent)
                    Text("Autoplay").font(.caption)
                }
            }
        }
        .listStyle(.plain)
        .scrollContentBackground(.hidden)
        .environment(\.editMode, .constant(.active))
    }
}

/** Speed, and whether a faster song keeps its key. */
struct SpeedMenu: View {
    @EnvironmentObject private var player: Player
    static let speeds: [Float] = [0.5, 0.75, 0.9, 1, 1.1, 1.25, 1.5, 2]

    var body: some View {
        Menu {
            Picker("Speed", selection: Binding(get: { player.speed }, set: { player.speed = $0 })) {
                ForEach(Self.speeds, id: \.self) { v in Text(Self.label(v)).tag(v) }
            }
            Toggle("Keep the pitch", isOn: Binding(get: { player.keepPitch }, set: { player.keepPitch = $0 }))
        } label: {
            Text(Self.label(player.speed))
                .font(.subheadline.weight(.bold).monospacedDigit())
                .foregroundStyle(player.speed == 1 ? .white.opacity(0.8) : .black)
                .frame(minWidth: 40, minHeight: 34)
                .padding(.horizontal, 2)
                .background(player.speed == 1 ? AnyShapeStyle(.clear) : AnyShapeStyle(.white), in: Capsule())
        }
        .accessibilityLabel("Playback speed " + Self.label(player.speed))
    }

    static func label(_ v: Float) -> String {
        let text = v == v.rounded() ? String(format: "%.0f", v) : String(format: "%g", v)
        return text + "×"
    }
}

/** Stops the music after a while, or at the end of the song. */
struct SleepMenu: View {
    @EnvironmentObject private var player: Player

    var body: some View {
        Menu {
            ForEach([5, 15, 30, 45, 60, 90], id: \.self) { m in
                Button("\(m) minutes") { player.sleep(inMinutes: m) }
            }
            Button("End of this song") { player.sleepAtEndOfSong() }
            if player.sleepAt != nil || player.sleepAtSongEnd {
                Button("Turn off", role: .destructive) { player.sleep(inMinutes: nil) }
            }
        } label: {
            let on = player.sleepAt != nil || player.sleepAtSongEnd
            HStack(spacing: 4) {
                Image(systemName: on ? "moon.zzz.fill" : "moon.zzz")
                if let at = player.sleepAt {
                    TimelineView(.periodic(from: .now, by: 1)) { context in
                        Text(formatTime(max(0, at.timeIntervalSince(context.date))))
                            .font(.caption.weight(.semibold).monospacedDigit())
                    }
                }
            }
            .font(.title3)
            .foregroundStyle(on ? Theme.accent : .white.opacity(0.8))
            .frame(minWidth: 40, minHeight: 34)
        }
        .accessibilityLabel(player.sleepAt != nil || player.sleepAtSongEnd ? "Sleep timer on" : "Sleep timer")
    }
}

/** The system's AirPlay picker, for speakers and TVs. */
struct AirPlayButton: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerViewWrapper { AVRoutePickerViewWrapper() }
    func updateUIView(_ uiView: AVRoutePickerViewWrapper, context: Context) {}
}

final class AVRoutePickerViewWrapper: UIView {
    private let picker = AVRoutePickerView()
    override init(frame: CGRect) {
        super.init(frame: frame)
        picker.tintColor = .white
        picker.activeTintColor = UIColor(red: 1, green: 0.353, blue: 0.396, alpha: 1)
        picker.prioritizesVideoDevices = false
        addSubview(picker)
    }
    required init?(coder: NSCoder) { fatalError() }
    override func layoutSubviews() { super.layoutSubviews(); picker.frame = bounds }
}

private extension View {
    /** A bounce on iOS 17's symbol effects; nothing before. */
    @ViewBuilder func symbolEffectBounce(_ value: Bool) -> some View {
        if #available(iOS 17.0, *) { self.symbolEffect(.bounce, value: value) } else { self }
    }
}
