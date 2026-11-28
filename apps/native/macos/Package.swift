// swift-tools-version: 6.0
//
// Native macOS AppKit shell for tldraw-home, sharing WrapperCore with iOS.

import PackageDescription

let package = Package(
    name: "DrawshellMac",
    platforms: [.macOS(.v14)],
    dependencies: [
        .package(path: "../ios/WrapperCore"),
    ],
    targets: [
        .executableTarget(
            name: "DrawshellMac",
            dependencies: [
                .product(name: "WrapperCore", package: "WrapperCore"),
            ],
            path: "Sources/DrawshellMac"
        ),
        .testTarget(name: "DrawshellMacTests", dependencies: ["DrawshellMac"]),
    ]
)
