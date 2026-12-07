// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "MiniTVCore",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [.library(name: "MiniTVCore", targets: ["MiniTVCore"])],
    targets: [
        .systemLibrary(name: "CZlib"),
        .target(name: "MiniTVCore", dependencies: ["CZlib"]),
        .testTarget(name: "MiniTVCoreTests", dependencies: ["MiniTVCore"], resources: [.process("Fixtures")])
    ]
)
