// swift-tools-version: 6.2
import PackageDescription

let package = Package(
    name: "Nextroom",
    platforms: [.macOS(.v26)],
    dependencies: [
        .package(url: "https://github.com/sparkle-project/Sparkle", exact: "2.9.6"),
        .package(url: "https://github.com/livekit/webrtc-xcframework", exact: "150.7871.6"),
    ],
    targets: [
        .executableTarget(name: "Nextroom", dependencies: [.product(name: "Sparkle", package: "Sparkle"),
                                                          .product(name: "LiveKitWebRTC", package: "webrtc-xcframework")],
                          path: "Sources/Nextroom",
                          swiftSettings: [.swiftLanguageMode(.v5)],
                          // Sparkle.framework is copied into Contents/Frameworks by build.sh.
                          linkerSettings: [.unsafeFlags(["-Xlinker", "-rpath", "-Xlinker", "@executable_path/../Frameworks"])]),
        .testTarget(name: "NextroomTests", dependencies: ["Nextroom"], path: "Tests/NextroomTests",
                    swiftSettings: [.swiftLanguageMode(.v5)]),
    ]
)
