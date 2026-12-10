import AVKit
import MediaPlayer
import OpenTuneCore
import SwiftUI

/**
 * The full player, always over the cover's own colours: the cover large (it
 * settles back a little when paused), the title with like and "…", the seek
 * bar, the transport, the volume, and lyrics, AirPlay and the queue along the
 * bottom. Lyrics and the queue take the cover's place, the cover shrinking
 * into the corner beside the title.
 */
struct PlayerView: View {
    @EnvironmentObject private var clock: PlaybackClock
    @EnvironmentObject private var player: Player
    @EnvironmentObject private var library: Library
    @Environment(\.dismiss) private var dismiss
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var pane = Pane.cover
    @State private var coverDrag: CGFloat = 0
    @AppStorage("player.background") private var background = "artwork"
    @AppStorage("player.lyricsPreview") private var lyricsPreview = true
    @Namespace private var space

    enum Pane { case cover, lyrics, queue }

    var body: some View {
        PaletteReader(url: player.current?.thumbnailUrl) { colors in
            ZStack {
                backdrop(colors)
                VStack(spacing: 0) {
                    grabber
                    if pane == .cover {
                        cover
                        titleRow.padding(.top, 18)
                        errorBanner
                        lyricLine
                    } else {
                        compactHeader
                        errorBanner
                        Group {
                            if pane == .lyrics { LyricsPane() } else { QueuePane() }
                        }
                        .frame(maxHeight: .infinity)
                        .transition(.opacity)
                    }
                    SeekBar(position: clock.position, duration: player.duration) { player.seek(to: $0) }
                        .padding(.top, 16)
                    transport
                    VolumeRow()
                    bottomRow
                }
                .padding(.horizontal, 26)
                .padding(.bottom, 6)
            }
        }
        .foregroundStyle(.white)
        .environment(\.colorScheme, .dark)
        .preferredColorScheme(.dark)
    }

    private var paneAnimation: Animation? { reduceMotion ? nil : .spring(response: 0.48, dampingFraction: 0.86) }

    private func show(_ p: Pane) {
        withAnimation(paneAnimation) { pane = p }
    }

    @ViewBuilder private func backdrop(_ colors: [Color]) -> some View {
        switch background {
        case "amoled": Color.black.ignoresSafeArea()
        case "gradient":
            ZStack {
                Color.black
                LinearGradient(colors: [colors.first ?? Theme.accent, .black], startPoint: .top, endPoint: .bottom).opacity(0.7)
            }
            .ignoresSafeArea()
        default:
            CoverBackdrop(colors: colors, artworkUrl: player.current?.thumbnailUrl, moving: player.isPlaying)
        }
    }

    /** The bar at the top that says the player drags down; a tap closes it too. */
    private var grabber: some View {
        Button { dismiss() } label: {
            Capsule().fill(.white.opacity(0.45)).frame(width: 38, height: 5)
                .frame(width: 88, height: 24)
                .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel("Close player")
        .padding(.top, 4)
    }

    /** The cover: full size while playing, settled back when paused; swipe it sideways to skip, double-tap to like. */
    private var cover: some View {
        GeometryReader { geo in
            let side = min(geo.size.width, geo.size.height)
            Artwork(url: player.current?.thumbnailUrl, size: Art.player, corner: 10)
                .id(player.current?.videoId)
                .transition(.opacity)
                // Before the frame, or the size stays fixed and the cover only slides to the corner.
                .matchedGeometryEffect(id: "cover", in: space)
                .frame(width: side, height: side)
                .scaleEffect(player.isPlaying ? 1 : 0.8)
                .shadow(color: .black.opacity(player.isPlaying ? 0.4 : 0.22), radius: player.isPlaying ? 28 : 14, y: player.isPlaying ? 16 : 8)
                .offset(x: coverDrag)
                .rotation3DEffect(.degrees(Double(coverDrag / 18)), axis: (0, 1, 0), perspective: 0.6)
                .animation(reduceMotion ? nil : .spring(response: 0.5, dampingFraction: 0.68), value: player.isPlaying)
                .animation(.easeInOut(duration: 0.35), value: player.current?.videoId)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                .contentShape(Rectangle())
                .onTapGesture(count: 2) { if let s = player.current { library.toggleLike(s) } }
                .gesture(
                    DragGesture(minimumDistance: 12)
                        .onChanged { v in if abs(v.translation.width) > abs(v.translation.height) { coverDrag = v.translation.width * 0.7 } }
                        .onEnded { v in
                            // This gesture takes the drags the system would close the player with, so a swipe down closes it here.
                            if v.translation.height > 80, v.translation.height > abs(v.translation.width) { dismiss() }
                            else if v.translation.width < -90 { player.next() } else if v.translation.width > 90 { player.previous() }
                            withAnimation(.spring(response: 0.4, dampingFraction: 0.78)) { coverDrag = 0 }
                        }
                )
                .accessibilityLabel(player.current.map { "Cover of \($0.title)" } ?? "Cover")
                .accessibilityAction(named: "Next song") { player.next() }
                .accessibilityAction(named: "Previous song") { player.previous() }
        }
        .padding(.vertical, 6)
    }

    /** Title in bold and artist under it, like and "…" in round buttons beside them. */
    @ViewBuilder private var titleRow: some View {
        if let song = player.current {
            HStack(alignment: .center, spacing: 10) {
                VStack(alignment: .leading, spacing: 2) {
                    Text(song.title).font(.title3.weight(.semibold)).lineLimit(1)
                    SubtitleLine(text: song.artist, explicit: song.isExplicit == true, font: .title3)
                }
                .id(song.videoId)
                .transition(.opacity.combined(with: .offset(y: 6)))
                .animation(.easeOut(duration: 0.3), value: song.videoId)
                Spacer(minLength: 8)
                likeButton(song)
                SongMenu(song: song, inPlayer: true)
            }
        }
    }

    /** With lyrics or the queue open: the cover small in the corner, the title beside it. */
    @ViewBuilder private var compactHeader: some View {
        if let song = player.current {
            HStack(spacing: 12) {
                Button { show(.cover) } label: {
                    Artwork(url: song.thumbnailUrl, size: Art.player, corner: 6)
                        .matchedGeometryEffect(id: "cover", in: space)
                        .frame(width: 64, height: 64)
                        .shadow(color: .black.opacity(0.3), radius: 8, y: 4)
                }
                .buttonStyle(.pressable(0.94))
                .accessibilityLabel("Show cover")
                VStack(alignment: .leading, spacing: 2) {
                    Text(song.title).font(.headline).lineLimit(1)
                    SubtitleLine(text: song.artist, explicit: song.isExplicit == true, font: .subheadline)
                }
                Spacer(minLength: 8)
                likeButton(song)
                SongMenu(song: song, inPlayer: true)
            }
            .padding(.top, 6)
            .padding(.bottom, 12)
        }
    }

    private func likeButton(_ song: Song) -> some View {
        let liked = library.isLiked(song)
        return Button { library.toggleLike(song) } label: {
            Image(systemName: liked ? "heart.fill" : "heart")
                .font(.system(size: 15, weight: .semibold))
                .foregroundStyle(.white)
                .symbolEffectBounce(liked)
                .frame(width: 32, height: 32)
                .background(Circle().fill(.white.opacity(0.15)))
                .contentShape(Circle())
        }
        .buttonStyle(.pressable(0.88))
        .accessibilityLabel(liked ? "Remove from liked" : "Like")
    }

    @ViewBuilder private var errorBanner: some View {
        if let error = player.error {
            HStack(spacing: 10) {
                Image(systemName: "exclamationmark.triangle.fill").foregroundStyle(.orange)
                Text(error).font(.footnote.weight(.medium)).lineLimit(3).fixedSize(horizontal: false, vertical: true)
                Spacer(minLength: 4)
                Button("Retry") { player.retry() }.font(.footnote.weight(.bold)).buttonStyle(.pressable)
            }
            .padding(.horizontal, 14)
            .padding(.vertical, 10)
            .background(.white.opacity(0.12), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            .padding(.top, 12)
            .transition(.opacity.combined(with: .move(edge: .top)))
        }
    }

    /** The line being sung, under the title; a tap opens the lyrics. */
    @ViewBuilder private var lyricLine: some View {
        if lyricsPreview, case let .synced(lines, _)? = player.lyrics {
            let at = lines.activeIndex(Int64(clock.position * 1000))
            if lines.indices.contains(at), !lines[at].text.isEmpty {
                Button { show(.lyrics) } label: {
                    Text(lines[at].text).font(.subheadline.weight(.semibold)).foregroundStyle(.white.opacity(0.75))
                        .lineLimit(1).frame(maxWidth: .infinity, alignment: .leading)
                        .id(at)
                        .transition(.opacity.combined(with: .offset(y: 8)))
                }
                .buttonStyle(.plain)
                .animation(.easeOut(duration: 0.3), value: at)
                .padding(.top, 8)
                .accessibilityLabel("Open lyrics: " + lines[at].text)
            }
        }
    }

    /** Previous, play or pause, next: large symbols with no circles, as in the system's player. */
    private var transport: some View {
        HStack(spacing: 0) {
            Spacer(minLength: 0)
            SkipButton(symbol: "backward.fill", label: "Previous") { player.previous() }
            Spacer(minLength: 0)
            Button { player.toggle() } label: {
                ZStack {
                    if player.isBuffering && !player.isPlaying {
                        ProgressView().controlSize(.large).tint(.white)
                    } else {
                        Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                            .font(.system(size: 46))
                            .contentTransitionSymbol()
                    }
                }
                .frame(width: 84, height: 84)
                .contentShape(Circle())
            }
            .buttonStyle(TransportStyle())
            .accessibilityLabel(player.isPlaying ? "Pause" : "Play")
            Spacer(minLength: 0)
            SkipButton(symbol: "forward.fill", label: "Next") { player.next() }
            Spacer(minLength: 0)
        }
        .padding(.vertical, 10)
    }

    /** Lyrics, AirPlay and the queue; the open pane's button lit. */
    private var bottomRow: some View {
        HStack {
            paneButton(.lyrics, "quote.bubble", "Lyrics")
            Spacer()
            AirPlayButton().frame(width: 44, height: 40).accessibilityLabel("AirPlay")
            Spacer()
            paneButton(.queue, "list.bullet", "Queue")
        }
        .padding(.horizontal, 18)
        .padding(.top, 14)
    }

    private func paneButton(_ p: Pane, _ icon: String, _ label: String) -> some View {
        let on = pane == p
        return Button { show(on ? .cover : p) } label: {
            Image(systemName: on && p == .lyrics ? "quote.bubble.fill" : icon)
                .font(.system(size: 19, weight: .medium))
                .foregroundStyle(on ? Color.black.opacity(0.7) : Color.white.opacity(0.7))
                .frame(width: 44, height: 36)
                .background {
                    if on {
                        RoundedRectangle(cornerRadius: 9, style: .continuous).fill(.white.opacity(0.85))
                            .matchedGeometryEffect(id: "paneLight", in: space)
                    }
                }
                .contentShape(Rectangle())
        }
        .buttonStyle(.pressable(0.9))
        .accessibilityLabel(label)
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}

/** Transport buttons as in the system player: no circle until pressed, then a soft one behind and a small press-in. */
private struct TransportStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(Circle().fill(.white.opacity(configuration.isPressed ? 0.15 : 0)))
            .scaleEffect(configuration.isPressed ? 0.88 : 1)
            .animation(.spring(response: 0.25, dampingFraction: 0.65), value: configuration.isPressed)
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
            Image(systemName: symbol).font(.system(size: 32))
                .offset(x: nudge ? (symbol.hasPrefix("forward") ? 6 : -6) : 0)
                .frame(width: 72, height: 72)
                .contentShape(Circle())
        }
        .buttonStyle(TransportStyle())
        .accessibilityLabel(label)
    }
}

/**
 * The seek bar: a thin track that thickens under the finger and follows it
 * from where the song is (a touch alone doesn't jump); the song moves only on
 * release. Between the times, the sleep timer and speed when they're set.
 */
struct SeekBar: View {
    let position: Double
    let duration: Double
    let onSeek: (Double) -> Void
    @State private var dragging: Double?
    @State private var dragStart: Double?

    var body: some View {
        let shown = dragging ?? position
        let fraction = duration > 0 ? min(1, max(0, shown / duration)) : 0
        let active = dragging != nil
        VStack(spacing: 7) {
            GeometryReader { geo in
                ZStack(alignment: .leading) {
                    Capsule().fill(.white.opacity(0.2))
                    Capsule().fill(.white.opacity(active ? 0.95 : 0.6))
                        .frame(width: geo.size.width * fraction)
                }
                .frame(height: active ? 11 : 6)
                .frame(maxHeight: .infinity)
                .contentShape(Rectangle())
                .gesture(
                    DragGesture(minimumDistance: 0)
                        .onChanged { v in
                            guard duration > 0, geo.size.width > 0 else { return }
                            let start = dragStart ?? position
                            if dragStart == nil { dragStart = start }
                            dragging = min(duration, max(0, start + Double(v.translation.width / geo.size.width) * duration))
                        }
                        .onEnded { _ in
                            if let d = dragging, d != dragStart { onSeek(d) }
                            dragging = nil
                            dragStart = nil
                        }
                )
            }
            .frame(height: 24)
            .scaleEffect(x: active ? 1.03 : 1, y: 1)
            .animation(.spring(response: 0.3, dampingFraction: 0.75), value: active)
            HStack(spacing: 8) {
                Text(formatTime(shown))
                Spacer(minLength: 0)
                PlaybackBadge()
                Spacer(minLength: 0)
                Text("-" + formatTime(max(0, duration - shown)))
            }
            .font(.caption.weight(.medium).monospacedDigit())
            .foregroundStyle(.white.opacity(active ? 0.9 : 0.5))
            .animation(.easeOut(duration: 0.2), value: active)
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

/** What's changed from plain playback, shown small: the sleep timer counting down, a speed other than 1×. */
private struct PlaybackBadge: View {
    @EnvironmentObject private var player: Player

    var body: some View {
        HStack(spacing: 8) {
            if let at = player.sleepAt {
                TimelineView(.periodic(from: .now, by: 1)) { context in
                    Label(formatTime(max(0, at.timeIntervalSince(context.date))), systemImage: "moon.zzz.fill")
                }
            } else if player.sleepAtSongEnd {
                Label("End of song", systemImage: "moon.zzz.fill")
            }
            if player.speed != 1 {
                Text(SpeedMenu.label(player.speed))
            }
        }
        .font(.caption2.weight(.semibold).monospacedDigit())
        .lineLimit(1)
    }
}

/** The phone's volume: speaker symbols either side of a thin slider. */
private struct VolumeRow: View {
    var body: some View {
        HStack(spacing: 12) {
            Image(systemName: "speaker.fill").font(.caption).accessibilityHidden(true)
            SystemVolumeSlider().frame(height: 30)
            Image(systemName: "speaker.wave.3.fill").font(.caption).accessibilityHidden(true)
        }
        .foregroundStyle(.white.opacity(0.55))
        .padding(.top, 6)
    }
}

/**
 * The system's volume slider (the only one that moves the phone's volume),
 * drawn white on a faint track. The simulator has no volume to show, so a
 * still track stands in there.
 */
private struct SystemVolumeSlider: View {
    var body: some View {
        #if targetEnvironment(simulator)
        GeometryReader { geo in
            ZStack(alignment: .leading) {
                Capsule().fill(.white.opacity(0.2))
                Capsule().fill(.white.opacity(0.6)).frame(width: geo.size.width * 0.6)
            }
            .frame(height: 6)
            .frame(maxHeight: .infinity)
        }
        .accessibilityHidden(true)
        #else
        VolumeSliderRepresentable()
        #endif
    }
}

private struct VolumeSliderRepresentable: UIViewRepresentable {
    func makeUIView(context: Context) -> VolumeSliderView { VolumeSliderView() }
    func updateUIView(_ uiView: VolumeSliderView, context: Context) {}
}

final class VolumeSliderView: UIView {
    private let volume = MPVolumeView(frame: .zero)

    override init(frame: CGRect) {
        super.init(frame: frame)
        volume.tintColor = .white
        // A clear thumb: the bar reads as one line, as in the system's player, and still takes the finger.
        let thumb = UIGraphicsImageRenderer(size: CGSize(width: 28, height: 28)).image { _ in }
        volume.setVolumeThumbImage(thumb, for: .normal)
        addSubview(volume)
    }

    required init?(coder: NSCoder) { fatalError() }

    override func layoutSubviews() {
        super.layoutSubviews()
        volume.frame = bounds
        for view in volume.subviews {
            // The route button: AirPlay has its own place in the row below.
            if view is UIButton { view.isHidden = true }
            if let slider = view as? UISlider {
                slider.minimumTrackTintColor = UIColor.white.withAlphaComponent(0.75)
                slider.maximumTrackTintColor = UIColor.white.withAlphaComponent(0.2)
            }
        }
    }
}

/** Synced lyrics that follow the song, large and bold, the line being sung bright; tap a line to go there. */
struct LyricsPane: View {
    @EnvironmentObject private var clock: PlaybackClock
    @EnvironmentObject private var player: Player
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Group {
            switch player.lyrics {
            case let .synced(lines, source)?:
                let active = lines.activeIndex(Int64(clock.position * 1000))
                ScrollViewReader { proxy in
                    ScrollView(showsIndicators: false) {
                        VStack(alignment: .leading, spacing: 24) {
                            ForEach(Array(lines.enumerated()), id: \.offset) { i, line in
                                Text(line.text)
                                    .font(.title.bold())
                                    .foregroundStyle(.white.opacity(i == active ? 1 : 0.32))
                                    .blur(radius: i == active || reduceMotion ? 0 : (abs(i - active) > 2 ? 1.4 : 0.6))
                                    .scaleEffect(i == active ? 1 : 0.97, anchor: .leading)
                                    .frame(maxWidth: .infinity, alignment: .leading)
                                    .animation(reduceMotion ? nil : .spring(response: 0.45, dampingFraction: 1), value: active)
                                    .id(i)
                                    .contentShape(Rectangle())
                                    .onTapGesture { player.seek(to: Double(line.startMs) / 1000) }
                            }
                            Text("Lyrics from \(source)").font(.footnote).foregroundStyle(.white.opacity(0.5)).padding(.top, 16)
                        }
                        .padding(.vertical, 80)
                    }
                    .onChange(of: active) { i in
                        withAnimation(reduceMotion ? nil : .spring(response: 0.6, dampingFraction: 1)) { proxy.scrollTo(max(i, 0), anchor: .center) }
                    }
                    .onAppear { proxy.scrollTo(max(active, 0), anchor: .center) }
                }
                .mask(LinearGradient(stops: [.init(color: .clear, location: 0), .init(color: .black, location: 0.1), .init(color: .black, location: 0.86), .init(color: .clear, location: 1)], startPoint: .top, endPoint: .bottom))
            case let .plain(text, source)?:
                ScrollView(showsIndicators: false) {
                    VStack(alignment: .leading, spacing: 16) {
                        Text("These lyrics aren't synced to the music.").font(.footnote).foregroundStyle(.white.opacity(0.5))
                        Text(text).font(.title2.bold()).lineSpacing(8)
                        Text("Lyrics from \(source)").font(.footnote).foregroundStyle(.white.opacity(0.5))
                    }
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.vertical, 20)
                }
            case nil:
                if player.lyricsLoading {
                    ProgressView().tint(.white)
                } else {
                    VStack(spacing: 8) {
                        Image(systemName: "quote.bubble").font(.largeTitle)
                        Text("No lyrics for this one")
                    }
                    .foregroundStyle(.white.opacity(0.6))
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

/**
 * What plays next, with shuffle, repeat and autoplay above it, as in the
 * system's player. Drag a song by its handle to move it; its menu takes it out.
 */
struct QueuePane: View {
    @EnvironmentObject private var player: Player

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(alignment: .center, spacing: 8) {
                VStack(alignment: .leading, spacing: 1) {
                    Text("Playing Next").font(.headline)
                    if player.autoplay {
                        Text("Autoplay keeps it going").font(.footnote).foregroundStyle(.white.opacity(0.55))
                    }
                }
                Spacer(minLength: 8)
                modeButton(icon: "shuffle", on: player.shuffled, label: player.shuffled ? "Shuffle on" : "Shuffle off") { player.toggleShuffle() }
                modeButton(icon: player.repeatMode == .one ? "repeat.1" : "repeat", on: player.repeatMode != .off,
                           label: player.repeatMode == .off ? "Repeat off" : player.repeatMode == .all ? "Repeat all" : "Repeat this song") {
                    player.repeatMode = player.repeatMode.next
                }
                modeButton(icon: "infinity", on: player.autoplay, label: player.autoplay ? "Autoplay on" : "Autoplay off") { player.autoplay.toggle() }
            }
            List {
                ForEach(Array(player.upNext.enumerated()), id: \.element.videoId) { offset, song in
                    SongRow(song: song, queueOffset: offset) { player.jump(to: player.index + 1 + offset) }
                        .listRowBackground(Color.clear)
                        .listRowSeparatorTint(Color.white.opacity(0.15))
                        .listRowInsets(EdgeInsets(top: 0, leading: 0, bottom: 0, trailing: 4))
                }
                .onMove { player.move(from: $0, to: $1) }
                if player.upNext.isEmpty {
                    Text(player.autoplay ? "Songs like this one will follow." : "Nothing after this song.")
                        .font(.subheadline).foregroundStyle(.white.opacity(0.6))
                        .listRowBackground(Color.clear)
                        .listRowSeparator(.hidden)
                }
            }
            .listStyle(.plain)
            .scrollContentBackground(.hidden)
            .environment(\.editMode, .constant(.active))
            .mask(LinearGradient(stops: [.init(color: .black, location: 0), .init(color: .black, location: 0.9), .init(color: .clear, location: 1)], startPoint: .top, endPoint: .bottom))
        }
    }

    /** A small rounded button, lit white when its mode is on. */
    private func modeButton(icon: String, on: Bool, label: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: icon)
                .font(.system(size: 14, weight: .semibold))
                .foregroundStyle(on ? Color.black.opacity(0.7) : Color.white)
                .frame(width: 44, height: 30)
                .background(RoundedRectangle(cornerRadius: 8, style: .continuous).fill(on ? Color.white.opacity(0.85) : Color.white.opacity(0.15)))
                .contentShape(Rectangle())
        }
        .buttonStyle(.pressable(0.92))
        .accessibilityLabel(label)
        .animation(.easeOut(duration: 0.2), value: on)
    }
}

/** Speed, and whether a faster song keeps its key; a submenu of the player's "…". */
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
            Label("Speed: " + Self.label(player.speed), systemImage: "speedometer")
        }
    }

    static func label(_ v: Float) -> String {
        let text = v == v.rounded() ? String(format: "%.0f", v) : String(format: "%g", v)
        return text + "×"
    }
}

/** Stops the music after a while, or at the end of the song; a submenu of the player's "…". */
struct SleepTimerMenu: View {
    @EnvironmentObject private var player: Player

    var body: some View {
        let on = player.sleepAt != nil || player.sleepAtSongEnd
        Menu {
            ForEach([5, 15, 30, 45, 60, 90], id: \.self) { m in
                Button("\(m) minutes") { player.sleep(inMinutes: m) }
            }
            Button("End of this song") { player.sleepAtEndOfSong() }
            if on {
                Button("Turn off", role: .destructive) { player.sleep(inMinutes: nil) }
            }
        } label: {
            Label(on ? "Sleep timer: on" : "Sleep timer", systemImage: on ? "moon.zzz.fill" : "moon.zzz")
        }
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
        picker.tintColor = UIColor.white.withAlphaComponent(0.7)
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
