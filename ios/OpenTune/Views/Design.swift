import OpenTuneCore
import SwiftUI
import UIKit

// MARK: Colours from a cover

/**
 * Four colours read from a cover, one per corner, for backgrounds that take on
 * the song's own look. The cover is fetched small (60 px) and drawn into a
 * 2×2 bitmap, so each pixel is the average of a quarter of it. Colours are
 * kept out of the extremes (no pure black or white) so text on them reads.
 */
enum ArtworkPalette {
    private static let cache = NSCache<NSString, PaletteBox>()
    private final class PaletteBox { let colors: [Color]; init(_ c: [Color]) { colors = c } }

    /** The fallback while a cover loads, or when it can't be read: the app's own dark rose. */
    static let fallback: [Color] = [
        Color(red: 0.32, green: 0.10, blue: 0.16), Color(red: 0.18, green: 0.08, blue: 0.20),
        Color(red: 0.12, green: 0.06, blue: 0.12), Color(red: 0.26, green: 0.08, blue: 0.12),
    ]

    static func colors(for url: String?) async -> [Color] {
        guard let source = url.artworkAt(60) else { return fallback }
        let key = source.absoluteString as NSString
        if let hit = cache.object(forKey: key) { return hit.colors }
        guard let (data, _) = try? await URLSession.shared.data(from: source),
              let image = UIImage(data: data)?.cgImage else { return fallback }
        let colors = quadrants(image)
        cache.setObject(PaletteBox(colors), forKey: key)
        return colors
    }

    private static func quadrants(_ image: CGImage) -> [Color] {
        var pixels = [UInt8](repeating: 0, count: 2 * 2 * 4)
        guard let context = CGContext(data: &pixels, width: 2, height: 2, bitsPerComponent: 8, bytesPerRow: 8,
                                      space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return fallback }
        context.interpolationQuality = .medium
        context.draw(image, in: CGRect(x: 0, y: 0, width: 2, height: 2))
        // Bitmap rows run bottom-up: index 0 is bottom-left. Returned as top-left, top-right, bottom-left, bottom-right.
        return [2, 3, 0, 1].map { i in
            let r = CGFloat(pixels[i * 4]) / 255, g = CGFloat(pixels[i * 4 + 1]) / 255, b = CGFloat(pixels[i * 4 + 2]) / 255
            var h: CGFloat = 0, s: CGFloat = 0, v: CGFloat = 0, a: CGFloat = 0
            UIColor(red: r, green: g, blue: b, alpha: 1).getHue(&h, saturation: &s, brightness: &v, alpha: &a)
            return Color(hue: h, saturation: min(1, s * 1.15), brightness: min(0.72, max(0.22, v)))
        }
    }
}

/** A cover's colours, loaded once per cover and kept while it shows. */
struct PaletteReader<Content: View>: View {
    let url: String?
    @ViewBuilder var content: ([Color]) -> Content
    @State private var colors = ArtworkPalette.fallback

    var body: some View {
        content(colors)
            .task(id: url) {
                let next = await ArtworkPalette.colors(for: url)
                withAnimation(.easeInOut(duration: 0.8)) { colors = next }
            }
    }
}

// MARK: Backgrounds

/**
 * The player's background: the cover's colours, slowly moving while music
 * plays (a mesh gradient on iOS 18 and later; a still gradient over the
 * blurred cover before that), darkened toward the bottom so the controls read.
 */
struct CoverBackdrop: View {
    let colors: [Color]
    var artworkUrl: String?
    var moving: Bool
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        ZStack {
            Theme.background
            if #available(iOS 18.0, *) {
                TimelineView(.animation(minimumInterval: 1 / 30, paused: !moving || reduceMotion)) { context in
                    let t = context.date.timeIntervalSinceReferenceDate
                    MeshGradient(width: 3, height: 3, points: Self.points(t), colors: Self.grid(colors))
                }
            } else {
                Artwork(url: artworkUrl, size: Art.card, corner: 0)
                    .scaleEffect(1.8).blur(radius: 80).opacity(0.7)
                LinearGradient(colors: colors.isEmpty ? ArtworkPalette.fallback : colors, startPoint: .topLeading, endPoint: .bottomTrailing)
                    .opacity(0.65)
            }
            LinearGradient(stops: [.init(color: .black.opacity(0.05), location: 0), .init(color: .black.opacity(0.25), location: 0.55),
                                   .init(color: .black.opacity(0.6), location: 1)], startPoint: .top, endPoint: .bottom)
        }
        .ignoresSafeArea()
    }

    /** A 3×3 grid of colours from the four corners: edges blend their neighbours, the middle is darker. */
    static func grid(_ c: [Color]) -> [Color] {
        let q = c.count >= 4 ? c : ArtworkPalette.fallback
        let mid = Color(white: 0.06)
        return [q[0], q[0].mix(q[1]), q[1],
                q[0].mix(q[2]), q[0].mix(q[3]).mix(mid), q[1].mix(q[3]),
                q[2], q[2].mix(q[3]), q[3]]
    }

    /** The grid's points, the inner ones drifting on slow circles. */
    @available(iOS 18.0, *)
    static func points(_ t: Double) -> [SIMD2<Float>] {
        func drift(_ x: Float, _ y: Float, _ speed: Double, _ phase: Double, _ r: Float = 0.08) -> SIMD2<Float> {
            SIMD2(x + r * Float(cos(t * speed + phase)), y + r * Float(sin(t * speed * 0.8 + phase)))
        }
        return [SIMD2(0, 0), drift(0.5, 0, 0.21, 0, 0.12).clampedY(0), SIMD2(1, 0),
                drift(0, 0.5, 0.17, 1, 0.1).clampedX(0), drift(0.5, 0.5, 0.25, 2, 0.14), drift(1, 0.5, 0.19, 3, 0.1).clampedX(1),
                SIMD2(0, 1), drift(0.5, 1, 0.23, 4, 0.12).clampedY(1), SIMD2(1, 1)]
    }
}

private extension SIMD2 where Scalar == Float {
    func clampedX(_ x: Float) -> SIMD2<Float> { SIMD2(x, y) }
    func clampedY(_ y: Float) -> SIMD2<Float> { SIMD2(x, y) }
}

extension Color {
    /** Halfway between this colour and [other]. */
    func mix(_ other: Color, _ amount: Double = 0.5) -> Color {
        let a = UIColor(self), b = UIColor(other)
        var r1: CGFloat = 0, g1: CGFloat = 0, b1: CGFloat = 0, a1: CGFloat = 0
        var r2: CGFloat = 0, g2: CGFloat = 0, b2: CGFloat = 0, a2: CGFloat = 0
        a.getRed(&r1, green: &g1, blue: &b1, alpha: &a1)
        b.getRed(&r2, green: &g2, blue: &b2, alpha: &a2)
        let t = CGFloat(amount)
        return Color(red: r1 + (r2 - r1) * t, green: g1 + (g2 - g1) * t, blue: b1 + (b2 - b1) * t)
    }
}

// MARK: Touch

/** Buttons that give under the finger: a small press-in and a dim, sprung back on release. */
struct PressableStyle: ButtonStyle {
    var scale: CGFloat = 0.96

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? scale : 1)
            .opacity(configuration.isPressed ? 0.82 : 1)
            .animation(.spring(response: 0.28, dampingFraction: 0.7), value: configuration.isPressed)
    }
}

extension ButtonStyle where Self == PressableStyle {
    static var pressable: PressableStyle { PressableStyle() }
    static func pressable(_ scale: CGFloat) -> PressableStyle { PressableStyle(scale: scale) }
}

// MARK: Glass

extension View {
    /**
     * A glass surface in [shape]: Liquid Glass on iOS 26 when the app is built
     * with its SDK, the system's thin material before that. [tint] colours the
     * glass (a selected chip, the player's play button); [interactive] makes it
     * answer the finger on iOS 26, as the system's own glass buttons do.
     */
    @ViewBuilder func glassSurface<S: Shape>(_ shape: S, tint: Color? = nil, interactive: Bool = false) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) {
            self.glassEffect(liquidGlass(tint, interactive), in: shape)
        } else {
            materialSurface(shape, tint: tint)
        }
        #else
        materialSurface(shape, tint: tint)
        #endif
    }

    /** Before iOS 26: thin material, the tint laid over it, and a hairline edge. */
    private func materialSurface<S: Shape>(_ shape: S, tint: Color?) -> some View {
        self.background {
            ZStack {
                shape.fill(.ultraThinMaterial)
                if let tint { shape.fill(tint) }
            }
        }
        .overlay(shape.stroke(.white.opacity(0.12), lineWidth: 0.5))
    }

    /** Lets glass shapes that share [id] melt into one another as they change (iOS 26); nothing before. */
    @ViewBuilder func glassID(_ id: String, in namespace: Namespace.ID) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) { self.glassEffectID(id, in: namespace) } else { self }
        #else
        self
        #endif
    }
}

#if compiler(>=6.2)
@available(iOS 26.0, *)
private func liquidGlass(_ tint: Color?, _ interactive: Bool) -> Glass {
    var glass = Glass.regular
    if let tint { glass = glass.tint(tint) }
    if interactive { glass = glass.interactive() }
    return glass
}
#endif

/**
 * Glass pieces drawn together: on iOS 26 neighbouring shapes blend and
 * morph into each other, as the system's toolbars do; before, just the content.
 */
struct GlassGroup<Content: View>: View {
    var spacing: CGFloat = 10
    @ViewBuilder var content: Content

    var body: some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *) {
            GlassEffectContainer(spacing: spacing) { content }
        } else {
            content
        }
        #else
        content
        #endif
    }
}

/** A glass capsule to pick with: tinted in the app's colour when chosen. */
struct GlassChip: View {
    let title: String
    var icon: String?
    let selected: Bool
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            HStack(spacing: 6) {
                if let icon { Image(systemName: icon).font(.caption.weight(.bold)) }
                Text(title)
            }
            .font(.subheadline.weight(.semibold))
            .foregroundStyle(selected ? .white : .white.opacity(0.82))
            .padding(.horizontal, 15)
            .padding(.vertical, 9)
            .glassSurface(Capsule(), tint: selected ? Theme.accent.opacity(0.8) : nil, interactive: true)
            .animation(.spring(response: 0.3, dampingFraction: 0.8), value: selected)
        }
        .buttonStyle(.pressable(0.94))
        .accessibilityAddTraits(selected ? .isSelected : [])
    }
}

/** Play in the app's colour beside Shuffle in glass, as on album pages. */
struct PlayShuffleButtons: View {
    let play: () -> Void
    let shuffle: () -> Void

    var body: some View {
        GlassGroup(spacing: 12) {
            HStack(spacing: 12) {
                Button(action: play) {
                    Label("Play", systemImage: "play.fill").font(.headline).frame(maxWidth: .infinity).frame(height: 48)
                        .foregroundStyle(.white)
                        .glassSurface(Capsule(), tint: Theme.accent, interactive: true)
                }
                Button(action: shuffle) {
                    Label("Shuffle", systemImage: "shuffle").font(.headline).frame(maxWidth: .infinity).frame(height: 48)
                        .foregroundStyle(.white)
                        .glassSurface(Capsule(), interactive: true)
                }
            }
            .buttonStyle(.pressable(0.96))
        }
    }
}

// MARK: Loading

/** Grey blocks where content will be, with a soft light passing over them. */
struct Shimmer: ViewModifier {
    @State private var phase: CGFloat = -1
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    func body(content: Content) -> some View {
        content
            .overlay {
                GeometryReader { geo in
                    LinearGradient(colors: [.clear, .white.opacity(0.08), .clear], startPoint: .leading, endPoint: .trailing)
                        .frame(width: geo.size.width * 0.6)
                        .offset(x: phase * geo.size.width * 1.3)
                }
                .mask(content)
                .allowsHitTesting(false)
            }
            .onAppear {
                guard !reduceMotion else { return }
                withAnimation(.linear(duration: 1.4).repeatForever(autoreverses: false)) { phase = 1.2 }
            }
    }
}

extension View {
    func shimmering() -> some View { modifier(Shimmer()) }
}

/** Home's shelves before they arrive: a title bar and a row of cards. */
struct ShelfPlaceholder: View {
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            RoundedRectangle(cornerRadius: 6).fill(Theme.card).frame(width: 160, height: 20).padding(.horizontal)
            HStack(spacing: 14) {
                ForEach(0..<3, id: \.self) { _ in
                    VStack(alignment: .leading, spacing: 8) {
                        RoundedRectangle(cornerRadius: 14, style: .continuous).fill(Theme.card).frame(width: 150, height: 150)
                        RoundedRectangle(cornerRadius: 4).fill(Theme.card).frame(width: 120, height: 12)
                        RoundedRectangle(cornerRadius: 4).fill(Theme.card).frame(width: 80, height: 10)
                    }
                }
            }
            .padding(.horizontal)
        }
        .shimmering()
        .accessibilityHidden(true)
    }
}

// MARK: Zoom between the mini player and the full one

extension View {
    /** Where the full player grows from (iOS 18's zoom transition); nothing before. */
    @ViewBuilder func zoomSource(_ id: String, in namespace: Namespace.ID) -> some View {
        if #available(iOS 18.0, *) { self.matchedTransitionSource(id: id, in: namespace) } else { self }
    }

    /** Grows out of, and shrinks back into, [zoomSource] with the same id; dragged down, it follows the finger. */
    @ViewBuilder func zoomTransition(_ id: String, in namespace: Namespace.ID) -> some View {
        if #available(iOS 18.0, *) { self.navigationTransition(.zoom(sourceID: id, in: namespace)) } else { self }
    }
}
