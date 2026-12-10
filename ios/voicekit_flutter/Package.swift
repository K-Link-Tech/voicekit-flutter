// swift-tools-version: 5.9
import PackageDescription

// The module is voicekit_flutter, not voicekit: Xcode's build folder does not tell `voicekit`
// and the SDK's `VoiceKit` apart (case-insensitive file system).
let package = Package(
    name: "voicekit_flutter",
    platforms: [.iOS("15.0")],
    products: [
        .library(name: "voicekit-flutter", targets: ["voicekit_flutter"])
    ],
    dependencies: [
        .package(name: "FlutterFramework", path: "../FlutterFramework"),
        // The VoiceKit iOS SDK (MIT).
        .package(url: "https://github.com/K-Link-Tech/voicekit-ios", from: "0.1.1"),
    ],
    targets: [
        .target(
            name: "voicekit_flutter",
            dependencies: [
                .product(name: "FlutterFramework", package: "FlutterFramework"),
                .product(name: "VoiceKit", package: "voicekit-ios"),
            ]
        )
    ]
)
