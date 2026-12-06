import OpenTuneCore
import SwiftUI

struct RootView: View {
    @EnvironmentObject private var player: Player
    @State private var showPlayer = false
    @Namespace private var zoom

    var body: some View {
        tabs
            .modifier(MiniPlayerPlacement(showing: player.current != nil, zoom: zoom) { showPlayer = true })
            .animation(.spring(response: 0.42, dampingFraction: 0.86), value: player.current != nil)
            .fullScreenCover(isPresented: $showPlayer) {
                PlayerView()
                    .zoomTransition("player", in: zoom)
            }
            .background(Theme.background.ignoresSafeArea())
    }

    private var tabs: some View {
        TabView {
            RoutedStack { HomeView() }
                .safeAreaInset(edge: .bottom) { miniSpace }
                .tabItem { Label("Home", systemImage: "house.fill") }
            RoutedStack { SearchView() }
                .safeAreaInset(edge: .bottom) { miniSpace }
                .tabItem { Label("Search", systemImage: "magnifyingglass") }
            RoutedStack { LibraryView() }
                .safeAreaInset(edge: .bottom) { miniSpace }
                .tabItem { Label("Library", systemImage: "square.stack.fill") }
        }
    }

    /** Room under each page for the floating mini player (none where the tab bar holds it). */
    @ViewBuilder private var miniSpace: some View {
        if player.current != nil, !MiniPlayerPlacement.inTabBar { Color.clear.frame(height: 72) }
    }
}

/**
 * Where the mini player sits: in the tab bar itself on iOS 26 (as the system's
 * own music app has it, on Liquid Glass), floating just above the tab bar before.
 */
struct MiniPlayerPlacement: ViewModifier {
    let showing: Bool
    let zoom: Namespace.ID
    let open: () -> Void

    static var inTabBar: Bool {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) { return true }
        #endif
        return false
    }

    func body(content: Content) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) {
            content
                .tabBarMinimizeBehavior(.onScrollDown)
                // Always there, as in the system's music app: "Not playing" until a song starts.
                // (Adding it only once one plays would rebuild the tabs and lose their pages.)
                .tabViewBottomAccessory {
                    MiniPlayer(zoom: zoom, inTabBar: true, open: open)
                }
        } else {
            floating(content)
        }
        #else
        floating(content)
        #endif
    }

    private func floating(_ content: Content) -> some View {
        content.overlay(alignment: .bottom) {
            if showing {
                MiniPlayer(zoom: zoom, inTabBar: false, open: open)
                    .padding(.horizontal, 10)
                    .padding(.bottom, 54)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }
        }
    }
}

/**
 * The playing song above the tab bar. Tap (or swipe up) for the full player,
 * which grows out of its cover; swipe sideways for the next or previous song,
 * the bar following the finger.
 */
struct MiniPlayer: View {
    @EnvironmentObject private var player: Player
    let zoom: Namespace.ID
    var inTabBar = false
    let open: () -> Void
    @State private var dragX: CGFloat = 0

    var body: some View {
        if let song = player.current {
            HStack(spacing: 12) {
                Artwork(url: song.thumbnailUrl, size: Art.row, corner: inTabBar ? 8 : 10)
                    .frame(width: inTabBar ? 34 : 44, height: inTabBar ? 34 : 44)
                    .zoomSource("player", in: zoom)
                    .id(song.videoId)
                    .transition(.opacity)
                VStack(alignment: .leading, spacing: 1) {
                    Text(song.title).font(.subheadline.weight(.semibold)).lineLimit(1)
                    if let error = player.error {
                        Text(error).font(.caption).foregroundStyle(.orange).lineLimit(1)
                    } else {
                        SubtitleLine(text: song.artist, explicit: song.isExplicit == true, font: .caption)
                    }
                }
                .id(song.videoId)
                .transition(.asymmetric(insertion: .move(edge: .trailing).combined(with: .opacity), removal: .opacity))
                Spacer(minLength: 4)
                Button { player.toggle() } label: {
                    ZStack {
                        if player.isBuffering && !player.isPlaying {
                            ProgressView().scaleEffect(0.8)
                        } else {
                            Image(systemName: player.isPlaying ? "pause.fill" : "play.fill")
                                .font(.system(size: 20, weight: .semibold))
                                .contentTransitionSymbol()
                        }
                    }
                    .frame(width: 40, height: 40)
                    .contentShape(Rectangle())
                }
                .buttonStyle(.pressable(0.86))
                .accessibilityLabel(player.isPlaying ? "Pause" : "Play")
                Button { player.next() } label: {
                    Image(systemName: "forward.fill").font(.system(size: 18, weight: .semibold)).frame(width: 36, height: 40).contentShape(Rectangle())
                }
                .buttonStyle(.pressable(0.86))
                .accessibilityLabel("Next")
            }
            .foregroundStyle(.white)
            .padding(.leading, inTabBar ? 6 : 8)
            .padding(.trailing, 8)
            .frame(height: inTabBar ? 48 : 62)
            .background(alignment: .bottom) {
                if !inTabBar { progressLine.padding(.horizontal, 16).padding(.bottom, 1) }
            }
            .modifier(FloatingSurface(on: !inTabBar))
            .offset(x: dragX)
            .contentShape(Rectangle())
            .onTapGesture(perform: open)
            .gesture(
                DragGesture(minimumDistance: 14)
                    .onChanged { v in if abs(v.translation.width) > abs(v.translation.height) { dragX = v.translation.width * 0.6 } }
                    .onEnded { v in
                        if v.translation.height < -30, abs(v.translation.height) > abs(v.translation.width) { open() }
                        else if v.translation.width < -70 { player.next() }
                        else if v.translation.width > 70 { player.previous() }
                        withAnimation(.spring(response: 0.35, dampingFraction: 0.8)) { dragX = 0 }
                    }
            )
            .animation(.spring(response: 0.35, dampingFraction: 0.85), value: song.videoId)
            .accessibilityElement(children: .contain)
            .accessibilityIdentifier("miniPlayer")
            .accessibilityAction(named: "Open player", open)
        } else if inTabBar {
            HStack(spacing: 12) {
                ZStack {
                    RoundedRectangle(cornerRadius: 8, style: .continuous).fill(.white.opacity(0.12))
                    Image(systemName: "music.note").font(.system(size: 15, weight: .semibold)).foregroundStyle(Theme.subtle)
                }
                .frame(width: 34, height: 34)
                Text("Not playing").font(.subheadline.weight(.semibold)).foregroundStyle(Theme.subtle)
                Spacer()
            }
            .padding(.horizontal, 6)
            .frame(height: 48)
        }
    }

    /** How far the song is, as a hairline along the bar's bottom edge. */
    private var progressLine: some View {
        GeometryReader { geo in
            Capsule().fill(.white.opacity(0.85))
                .frame(width: geo.size.width * (player.duration > 0 ? min(1, player.position / player.duration) : 0), height: 2)
                .animation(.linear(duration: 0.25), value: player.position)
        }
        .frame(height: 2)
    }
}

/** The floating bar's own glass and shadow; inside the tab bar the system draws its own. */
private struct FloatingSurface: ViewModifier {
    let on: Bool

    func body(content: Content) -> some View {
        if on {
            content
                .glassSurface(RoundedRectangle(cornerRadius: 20, style: .continuous))
                .shadow(color: .black.opacity(0.35), radius: 18, y: 8)
        } else {
            content
        }
    }
}

extension View {
    /** Play turning into pause (and back) as one symbol morphing, on iOS 17 and later. */
    @ViewBuilder func contentTransitionSymbol() -> some View {
        if #available(iOS 17.0, *) { self.contentTransition(.symbolEffect(.replace)) } else { self }
    }
}
