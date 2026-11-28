// swift-tools-version: 6.0
//
// WrapperCore: the platform-free part of Drawshell (SPEC.md sections 5 and 7.2).
// No UIKit, no WebKit. `swift test --package-path ios/WrapperCore` runs on macOS.

import PackageDescription

let package = Package(
    name: "WrapperCore",
    platforms: [.iOS(.v17), .macOS(.v14)],
    products: [
        .library(name: "WrapperCore", targets: ["WrapperCore"]),
    ],
    targets: [
        .target(name: "WrapperCore"),
        .testTarget(name: "WrapperCoreTests", dependencies: ["WrapperCore"]),
    ]
)
