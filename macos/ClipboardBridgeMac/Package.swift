// swift-tools-version: 6.2
import PackageDescription

let package = Package(
    name: "ClipboardBridgeProtocol",
    platforms: [.macOS(.v13)],
    products: [.library(name: "ClipboardBridgeProtocol", targets: ["ClipboardBridgeProtocol"])],
    targets: [
        .target(name: "ClipboardBridgeProtocol", path: "ClipboardBridgeMac",
                exclude: ["Assets.xcassets", "App", "ClipboardBridgeMacApp.swift", "ContentView.swift", "HistoryView.swift", "HistoryAlbum.swift",
                          "ClipboardBridgeMac.entitlements"], sources: ["Protocol", "BLE", "Security"]),
        .testTarget(name: "ClipboardBridgeProtocolTests", dependencies: ["ClipboardBridgeProtocol"],
                    path: "ProtocolTests")
    ]
)
