// swift-tools-version:5.9
import PackageDescription

// The iOS app's logic that doesn't touch the screen or the speaker: the
// YouTube Music client, its page parsers, lyrics and the library on disk.
// Foundation only, so it builds and tests on Linux as well as on a Mac.
let package = Package(
    name: "OpenTuneCore",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [
        .library(name: "OpenTuneCore", targets: ["OpenTuneCore"]),
    ],
    dependencies: [
        // Schnorr signatures, which Connect's relays require and CryptoKit lacks.
        .package(url: "https://github.com/21-DOT-DEV/swift-secp256k1", exact: "0.23.2"),
    ],
    targets: [
        .target(name: "OpenTuneCore", dependencies: [.product(name: "libsecp256k1", package: "swift-secp256k1")]),
        .testTarget(
            name: "OpenTuneCoreTests",
            dependencies: ["OpenTuneCore"],
            resources: [.copy("Fixtures")]
        ),
    ]
)
