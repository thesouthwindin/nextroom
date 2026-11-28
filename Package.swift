// swift-tools-version: 6.2
import PackageDescription

let package = Package(
    name: "Nextroom",
    platforms: [.macOS(.v26)],
    targets: [
        .executableTarget(name: "Nextroom", path: "Sources/Nextroom",
                          swiftSettings: [.swiftLanguageMode(.v5)]),
        .testTarget(name: "NextroomTests", dependencies: ["Nextroom"], path: "Tests/NextroomTests",
                    swiftSettings: [.swiftLanguageMode(.v5)]),
    ]
)
